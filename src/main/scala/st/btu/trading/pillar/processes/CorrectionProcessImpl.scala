package st.btu.trading.pillar.processes

import cats.Functor
import cats.effect.Temporal
import cats.syntax.applicativeError.*
import cats.syntax.flatMap.*
import cats.syntax.foldable.*
import cats.syntax.functor.*
import fs2.Stream
import st.btu.trading.pillar.alerts.SystemAlerts
import st.btu.trading.pillar.data.{ProcessContext, TraceIds}
import st.btu.trading.pillar.models.domain.AccountId
import st.btu.trading.pillar.services.CorrectionTranslation
import st.btu.trading.pillar.storages.{AccountStorage, CorrectionEntryStorage}
import tofu.WithLocal
import tofu.generate.GenUUID
import tofu.logging.{Logging, Logs}
import tofu.syntax.context.*
import tofu.syntax.logging.*

import scala.concurrent.duration.*

/** Every `interval`, records the operations of the corrections entered for each stored account, so
  * that an entry added, changed or removed reaches the account's operations within one interval.
  * Each account is recorded in a `ProcessContext` that names it, with a trace id of its own, and a
  * failure for one account is logged without stopping the others. A crash of the whole run raises
  * the system alert `process-crashed:corrections`.
  */
final class CorrectionProcessImpl[F[_]: Temporal: Logging: GenUUID] private (
  accounts: AccountStorage[F],
  corrections: CorrectionEntryStorage[F],
  systemAlerts: SystemAlerts[F],
  interval: FiniteDuration
)(implicit WL: WithLocal[F, ProcessContext])
    extends CorrectionProcess[F] {

  def run: Stream[F, Unit] =
    ProcessLoop.restarting("corrections", interval, systemAlerts)(recordAll)

  private def recordAll: F[Unit] =
    accounts.allAccounts.flatMap(_.traverse_(account => recordTraced(account.id)))

  private def recordTraced(accountId: AccountId): F[Unit] =
    TraceIds
      .next[F]
      .flatMap(uuid => record(accountId).local(_.copy(traceId = uuid, accountId = accountId)))
      .handleErrorWith(e =>
        errorCause"Recording the corrections of account ${accountId.value} failed" (e)
      )

  private def record(accountId: AccountId): F[Unit] =
    corrections
      .entries(accountId)
      .flatMap(entries =>
        corrections.recordTranslations(accountId, entries.flatMap(CorrectionTranslation.translate))
      )
}

object CorrectionProcessImpl {

  /** How long the process waits between two runs. */
  val Interval: FiniteDuration = 1.minute

  /** Wires the process over the accounts of `accounts` and the corrections of `corrections`,
    * raising its crash alert through `systemAlerts`.
    */
  def create[I[_]: Functor, F[_]: Temporal: GenUUID](
    accounts: AccountStorage[F],
    corrections: CorrectionEntryStorage[F],
    systemAlerts: SystemAlerts[F],
    interval: FiniteDuration = Interval
  )(implicit logs: Logs[I, F], WL: WithLocal[F, ProcessContext]): I[CorrectionProcessImpl[F]] =
    logs
      .forService[CorrectionProcess[F]]
      .map(implicit log =>
        new CorrectionProcessImpl[F](accounts, corrections, systemAlerts, interval)
      )
}
