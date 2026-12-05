package st.btu.trading.pillar.processes

import cats.effect.*
import cats.syntax.applicativeError.*
import cats.syntax.apply.*
import cats.syntax.flatMap.*
import cats.syntax.foldable.*
import cats.syntax.functor.*
import cats.syntax.traverse.*
import fs2.Stream
import st.btu.trading.pillar.alerts.SystemAlerts
import st.btu.trading.pillar.data.{ProcessContext, TraceIds, UtcClock}
import st.btu.trading.pillar.facades.TcsFacadeImpl
import st.btu.trading.pillar.models.domain.AccountId
import st.btu.trading.pillar.models.{HttpProxy, tcs}
import st.btu.trading.pillar.services.{
  TcsPortfolioService,
  TcsPortfolioServiceImpl,
  TcsPortfolioSyncConfig,
  TcsReconciler
}
import st.btu.trading.pillar.storages.{
  AccountOperationStorage,
  BrokerInstrumentStorage,
  TcsPortfolioOperationStorage
}
import tofu.WithLocal
import tofu.generate.GenUUID
import tofu.lift.Lift
import tofu.logging.{Logging, Logs}
import tofu.syntax.context.*
import tofu.syntax.logging.*

import java.time.{Instant, ZonedDateTime}
import scala.concurrent.duration.*

/** Syncs the operations of every account it is given, each in a loop of its own, so that one
  * account's failure never stops the others. An account that is not given is not synced.
  *
  * A loop first records every operation already stored for its account again, with its translation,
  * and then syncs the account every `interval`. A sync reads one window of operations; while the
  * window it read ends more than a window before now, as when an account's history is first read,
  * it reads the next one after `catchUpPause` instead of waiting for the interval.
  *
  * Once the account has caught up, the loop compares what the account recorded with what Tinkoff
  * reports it holds, every `reconcileInterval`, and `reconciler` raises a system alert while they
  * differ. It reads Tinkoff's figures before the run's sync and compares them after it, and it
  * waits for a later run while Tinkoff is loading the account's limits. A failed read is logged and
  * leaves the comparison to the next interval, so it never stops the sync.
  *
  * All of it runs in a `ProcessContext` that names the account, and a crash raises a system alert
  * named after the account.
  */
final class TcsPortfolioSyncProcessImpl[F[_]: Temporal: Logging: GenUUID](
  accounts: List[TcsPortfolioSyncProcessImpl.AccountSync[F]],
  reconciler: TcsReconciler[F],
  systemAlerts: SystemAlerts[F],
  interval: FiniteDuration,
  catchUpPause: FiniteDuration = TcsPortfolioSyncProcessImpl.CatchUpPause,
  reconcileInterval: FiniteDuration = TcsPortfolioSyncProcessImpl.ReconcileInterval
)(implicit WL: WithLocal[F, ProcessContext])
    extends TcsPortfolioSyncProcess[F] {
  import TcsPortfolioSyncProcessImpl.*

  def run: Stream[F, Unit] =
    Stream.emits(accounts).map(processAccountPortfolioSync).parJoinUnbounded

  private def processAccountPortfolioSync(account: AccountSync[F]): Stream[F, Unit] =
    Stream
      .eval((Ref[F].of(Option.empty[ZonedDateTime]), Ref[F].of(Option.empty[Instant])).tupled)
      .flatMap { case (lastDtRef, comparedAtRef) =>
        AccountSyncLoop.restarting(ProcessName, account.accountId, interval, systemAlerts)(
          account.service.rebuildTranslations,
          syncAndReconcile(account, lastDtRef, comparedAtRef)
        )
      }

  private def syncAndReconcile(
    account: AccountSync[F],
    lastDtRef: Ref[F, Option[ZonedDateTime]],
    comparedAtRef: Ref[F, Option[Instant]]
  ): F[Unit] =
    for {
      now <- UtcClock.nowUtc[F]
      due <- comparisonDue(lastDtRef, comparedAtRef, now)
      reported <-
        if (due) readPositions(account, comparedAtRef, now.toInstant)
        else Temporal[F].pure(Option.empty[tcs.TcsPositions])
      _ <- syncUntilCaughtUp(account.service, lastDtRef)
      _ <- reported.traverse_(compare(account.accountId, comparedAtRef, now.toInstant))
    } yield ()

  private def comparisonDue(
    lastDtRef: Ref[F, Option[ZonedDateTime]],
    comparedAtRef: Ref[F, Option[Instant]],
    now: ZonedDateTime
  ): F[Boolean] =
    (lastDtRef.get, comparedAtRef.get).mapN { (lastDt, comparedAt) =>
      lastDt.exists(!isBehind(_, now)) &&
      comparedAt.forall(at => !at.plusMillis(reconcileInterval.toMillis).isAfter(now.toInstant))
    }

  private def readPositions(
    account: AccountSync[F],
    comparedAtRef: Ref[F, Option[Instant]],
    asOf: Instant
  ): F[Option[tcs.TcsPositions]] =
    account.service.positions
      .map(Option(_))
      .handleErrorWith(error =>
        warnCause"Reading what account ${account.accountId.value} holds at Tinkoff failed; the comparison waits for the next interval" (
          error
        ) >> comparedAtRef.set(Some(asOf)).as(Option.empty[tcs.TcsPositions])
      )

  private def compare(accountId: AccountId, comparedAtRef: Ref[F, Option[Instant]], asOf: Instant)(
    reported: tcs.TcsPositions
  ): F[Unit] =
    if (reported.limitsLoading)
      info"Tinkoff is loading the limits of account ${accountId.value}; the comparison waits for the next run"
    else reconciler.reconcile(accountId, reported, asOf) >> comparedAtRef.set(Some(asOf))

  private def syncUntilCaughtUp(
    service: TcsPortfolioService[F],
    lastDtRef: Ref[F, Option[ZonedDateTime]]
  ): F[Unit] =
    syncWindow(service, lastDtRef).flatMap(behind =>
      Temporal[F].whenA(behind)(catchUp(service, lastDtRef))
    )

  // The first window runs under its run's trace id, so only the later ones take a fresh one.
  private def catchUp(
    service: TcsPortfolioService[F],
    lastDtRef: Ref[F, Option[ZonedDateTime]]
  ): F[Unit] =
    Temporal[F]
      .iterateWhile(
        Temporal[F].sleep(catchUpPause) >>
          TraceIds
            .next[F]
            .flatMap(uuid => syncWindow(service, lastDtRef).local(_.copy(traceId = uuid)))
      )(identity)
      .void

  // Syncs the next window and tells whether the account is still behind.
  private def syncWindow(
    service: TcsPortfolioService[F],
    lastDtRef: Ref[F, Option[ZonedDateTime]]
  ): F[Boolean] =
    for {
      lastDt <- lastDtRef.get
      reached <- service.syncOperations(WindowLength, WindowOverlap, lastDt)
      _ <- lastDtRef.set(Some(reached))
      now <- UtcClock.nowUtc[F]
    } yield isBehind(reached, now)
}

object TcsPortfolioSyncProcessImpl {

  /** How long the process waits after syncing an account's operations before it syncs them again,
    * and after a crash before it restarts.
    */
  val SyncInterval: FiniteDuration = 2.minutes

  /** How long the process waits between the windows it reads while an account's operations are
    * behind, which keeps it well within Tinkoff's limits on requests.
    */
  val CatchUpPause: FiniteDuration = 1.second

  /** How long the process waits after comparing what an account recorded with what Tinkoff reports
    * it holds before it compares them again.
    */
  val ReconcileInterval: FiniteDuration = 1.hour

  // The span of operations one sync asks for, and how far each window reaches back into the one
  // before it.
  private val WindowLength = 1.day
  private val WindowOverlap = 1.hour

  // A window that ends more than a window before now leaves at least one whole window to read.
  private def isBehind(reached: ZonedDateTime, now: ZonedDateTime): Boolean =
    !reached.plusSeconds(WindowLength.toSeconds).isAfter(now)

  private val ProcessName = "tcs-portfolio-sync"

  /** The sync of one account: the account its operations are stored under, and the service that
    * fetches them from the Tinkoff account behind it.
    */
  final case class AccountSync[F[_]](accountId: AccountId, service: TcsPortfolioService[F])

  /** Same as the overload taking `systemAlerts`, with no system alerts raised. */
  def resource[I[_]: Sync, F[_]: Async: GenUUID](
    accounts: List[tcs.TcsAccount],
    tcsToken: tcs.Token,
    proxy: Option[HttpProxy],
    config: TcsPortfolioSyncConfig,
    tcsPortfolioOperationStorage: TcsPortfolioOperationStorage[F],
    operations: AccountOperationStorage[F],
    instruments: BrokerInstrumentStorage[F]
  )(implicit
    logs: Logs[I, F],
    liftFI: Lift[F, I],
    WL: WithLocal[F, ProcessContext]
  ): Resource[I, TcsPortfolioSyncProcessImpl[F]] =
    resource[I, F](
      accounts,
      tcsToken,
      proxy,
      config,
      tcsPortfolioOperationStorage,
      operations,
      instruments,
      SystemAlerts.noop[F]
    )

  /** Wires the Tinkoff portfolio sync process for `accounts`, each reading its own Tinkoff account
    * with `tcsToken` over a gRPC channel of its own, which stays open for the resource's lifetime.
    * Each channel goes through `proxy` when one is given, directly otherwise. `operations` and
    * `instruments` are where the comparison with Tinkoff reads what an account recorded and an
    * instrument's record, and both the comparison and the loops raise their alerts through
    * `systemAlerts`.
    */
  def resource[I[_]: Sync, F[_]: Async: GenUUID](
    accounts: List[tcs.TcsAccount],
    tcsToken: tcs.Token,
    proxy: Option[HttpProxy],
    config: TcsPortfolioSyncConfig,
    tcsPortfolioOperationStorage: TcsPortfolioOperationStorage[F],
    operations: AccountOperationStorage[F],
    instruments: BrokerInstrumentStorage[F],
    systemAlerts: SystemAlerts[F]
  )(implicit
    logs: Logs[I, F],
    liftFI: Lift[F, I],
    WL: WithLocal[F, ProcessContext]
  ): Resource[I, TcsPortfolioSyncProcessImpl[F]] =
    for {
      syncs <- accounts.traverse(
        accountSync[I, F](_, tcsToken, proxy, config, tcsPortfolioOperationStorage)
      )
      tcsPortfolioSyncProcess <- Resource.eval(
        create[I, F](syncs, operations, instruments, systemAlerts)
      )
    } yield tcsPortfolioSyncProcess

  private def accountSync[I[_]: Sync, F[_]: Async: GenUUID](
    account: tcs.TcsAccount,
    tcsToken: tcs.Token,
    proxy: Option[HttpProxy],
    config: TcsPortfolioSyncConfig,
    tcsPortfolioOperationStorage: TcsPortfolioOperationStorage[F]
  )(implicit
    logs: Logs[I, F],
    liftFI: Lift[F, I],
    WL: WithLocal[F, ProcessContext]
  ): Resource[I, AccountSync[F]] =
    for {
      tcsFacade <- TcsFacadeImpl.resource[I, F](account.brokerAccountId, tcsToken, proxy)
      tcsPortfolioService <- Resource.eval(
        TcsPortfolioServiceImpl.create[I, F](config, tcsPortfolioOperationStorage, tcsFacade)
      )
    } yield AccountSync(account.accountId, tcsPortfolioService)

  /** Same as the overload taking `systemAlerts`, with no system alerts raised. */
  def create[I[_]: Sync, F[_]: Async: GenUUID](
    accounts: List[AccountSync[F]],
    operations: AccountOperationStorage[F],
    instruments: BrokerInstrumentStorage[F]
  )(implicit
    logs: Logs[I, F],
    WL: WithLocal[F, ProcessContext]
  ): I[TcsPortfolioSyncProcessImpl[F]] =
    create[I, F](accounts, operations, instruments, SystemAlerts.noop[F])

  /** Wires the Tinkoff portfolio sync process over `accounts`, syncing each every [[SyncInterval]],
    * and window after window, [[CatchUpPause]] apart, while its operations are behind. Once caught
    * up, each is compared with what Tinkoff reports it holds every [[ReconcileInterval]], reading
    * what it recorded from `operations` and an instrument's record from `instruments`.
    */
  def create[I[_]: Sync, F[_]: Async: GenUUID](
    accounts: List[AccountSync[F]],
    operations: AccountOperationStorage[F],
    instruments: BrokerInstrumentStorage[F],
    systemAlerts: SystemAlerts[F]
  )(implicit
    logs: Logs[I, F],
    WL: WithLocal[F, ProcessContext]
  ): I[TcsPortfolioSyncProcessImpl[F]] =
    for {
      reconciler <- TcsReconciler.create[I, F](operations, instruments, systemAlerts)
      process <- logs
        .forService[TcsPortfolioSyncProcess[F]]
        .map(implicit log =>
          new TcsPortfolioSyncProcessImpl[F](accounts, reconciler, systemAlerts, SyncInterval)
        )
    } yield process
}
