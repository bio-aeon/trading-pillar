package st.btu.trading.pillar.processes

import cats.Functor
import cats.effect.{Ref, Temporal}
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import cats.syntax.traverse.*
import fs2.Stream
import st.btu.trading.pillar.alerts.*
import st.btu.trading.pillar.analytics.portfolio.*
import st.btu.trading.pillar.data.{ProcessContext, TraceIds, UtcClock}
import st.btu.trading.pillar.models.domain.AccountId
import st.btu.trading.pillar.storages.{
  AccountStorage,
  AllocationTargetStorage,
  PortfolioSnapshotStorage,
  PortfolioValuationStorage
}
import tofu.WithLocal
import tofu.generate.GenUUID
import tofu.logging.{Logging, Logs}
import tofu.syntax.context.*
import tofu.syntax.logging.*

import java.time.{LocalDate, ZonedDateTime}
import scala.concurrent.duration.*
import scala.math.BigDecimal.RoundingMode

final class AnalyticsProcessImpl[F[_]: Temporal: Logging: GenUUID](
  accounts: AccountStorage[F],
  valuationService: PortfolioValuationService[F],
  valuations: PortfolioValuationStorage[F],
  snapshots: PortfolioSnapshotStorage[F],
  targets: AllocationTargetStorage[F],
  dispatcher: AlertDispatcher[F],
  systemAlerts: SystemAlerts[F],
  config: AnalyticsConfig,
  // Channel names every AllocationDrift alert is dispatched to (the configured alert channels,
  // same list a consumer would pass to any other DeliveryPolicy-driven alert).
  channels: List[String]
)(implicit WL: WithLocal[F, ProcessContext])
    extends AnalyticsProcess[F] {

  private val loop = new AnalyticsProcessImpl.AccountLoop[F](
    accounts,
    targets,
    dispatcher,
    systemAlerts,
    config.interval,
    channels
  )

  def run: Stream[F, Unit] = config.startup match {
    case AnalyticsStartup.TrailingWindow =>
      loop.poll((accountId, today) => recompute(accountId, trailingStart(today), today))
    case AnalyticsStartup.RebuildHistory =>
      Stream.eval(Ref.of[F, Set[AccountId]](Set.empty)).flatMap { rebuilt =>
        loop.poll { (accountId, today) =>
          val trailingFrom = trailingStart(today)
          for {
            completed <- rebuilt.get.map(_(accountId))
            from <-
              if (completed) Temporal[F].pure(trailingFrom)
              else rebuildStart(accountId, trailingFrom, today)
            _ <- recompute(accountId, from, today)
            _ <- rebuilt.update(_ + accountId)
          } yield ()
        }
      }
  }

  private def trailingStart(today: LocalDate): LocalDate =
    today.minusDays(config.recomputeDays.toLong)

  private def rebuildStart(
    accountId: AccountId,
    trailingFrom: LocalDate,
    today: LocalDate
  ): F[LocalDate] =
    valuations.series(accountId, Period.All.from(today), today).map { points =>
      points.headOption.map(_.date).filter(_.isBefore(trailingFrom)).getOrElse(trailingFrom)
    }

  private def recompute(accountId: AccountId, from: LocalDate, today: LocalDate): F[Unit] =
    for {
      series <- valuationService.dailySeries(accountId, from, today)
      _ <- valuations.upsert(accountId, series.currency, series.points)
      holdings <- valuationService.positionsAsOf(accountId, today)
      points <- valuations.series(accountId, Period.All.from(today), today)
      now <- UtcClock.nowUtc[F]
      snapshot = PortfolioSnapshot(holdings, PortfolioMetrics.byPeriod(points, today), now)
      _ <- snapshots.save(accountId, snapshot)
      _ <- loop.checkDrift(accountId, holdings)
    } yield ()
}

object AnalyticsProcessImpl {

  // One AllocationDrift alert per breached target per day at most - drift is re-evaluated every
  // tick, but it rarely needs more than a daily reminder.
  private val DriftAlertPolicy = DeliveryPolicy(cooldown = 1.day)

  private val PercentScale = 2

  /** Refreshes each account's published analytics and checks drift using the returned holdings. A
    * failed account refresh is logged and this pass continues with the other accounts.
    */
  def createWithAccountRefresh[I[_]: Functor, F[_]: Temporal: GenUUID](
    accounts: AccountStorage[F],
    refresh: (AccountId, LocalDate) => F[PositionSnapshot],
    targets: AllocationTargetStorage[F],
    dispatcher: AlertDispatcher[F],
    systemAlerts: SystemAlerts[F],
    interval: FiniteDuration,
    channels: List[String]
  )(implicit logs: Logs[I, F], WL: WithLocal[F, ProcessContext]): I[AnalyticsProcess[F]] =
    logs.forService[AnalyticsProcess[F]].map { implicit log =>
      val loop = new AccountLoop[F](accounts, targets, dispatcher, systemAlerts, interval, channels)
      new AnalyticsProcess[F] {
        def run: Stream[F, Unit] =
          loop.poll((accountId, today) =>
            refresh(accountId, today).flatMap(loop.checkDrift(accountId, _))
          )
      }
    }

  /** Wires the analytics process backed by the given storages, valuation service and dispatcher.
    */
  def create[I[_]: Functor, F[_]: Temporal: GenUUID](
    accounts: AccountStorage[F],
    valuationService: PortfolioValuationService[F],
    valuations: PortfolioValuationStorage[F],
    snapshots: PortfolioSnapshotStorage[F],
    targets: AllocationTargetStorage[F],
    dispatcher: AlertDispatcher[F],
    systemAlerts: SystemAlerts[F],
    config: AnalyticsConfig,
    channels: List[String]
  )(implicit logs: Logs[I, F], WL: WithLocal[F, ProcessContext]): I[AnalyticsProcessImpl[F]] =
    logs
      .forService[AnalyticsProcess[F]]
      .map(implicit log =>
        new AnalyticsProcessImpl[F](
          accounts,
          valuationService,
          valuations,
          snapshots,
          targets,
          dispatcher,
          systemAlerts,
          config,
          channels
        )
      )

  private final class AccountLoop[F[_]: Temporal: Logging: GenUUID](
    accounts: AccountStorage[F],
    targets: AllocationTargetStorage[F],
    dispatcher: AlertDispatcher[F],
    systemAlerts: SystemAlerts[F],
    interval: FiniteDuration,
    channels: List[String]
  )(implicit WL: WithLocal[F, ProcessContext]) {

    def poll(recomputeAccount: (AccountId, LocalDate) => F[Unit]): Stream[F, Unit] =
      ProcessLoop.restarting("analytics", interval, systemAlerts)(runBatch(recomputeAccount))

    private def runBatch(recomputeAccount: (AccountId, LocalDate) => F[Unit]): F[Unit] =
      for {
        accountList <- accounts.allAccounts
        today <- UtcClock.todayUtc[F]
        _ <- Stream
          .emits(accountList.map(_.id))
          .flatMap { accountId =>
            processAccount(accountId, recomputeAccount(accountId, today))
          }
          .compile
          .drain
      } yield ()

    private def processAccount(
      accountId: AccountId,
      recomputeAccount: => F[Unit]
    ): Stream[F, Unit] =
      Stream
        .eval(TraceIds.next[F])
        .flatMap { uuid =>
          Stream.eval(recomputeAccount.local(_.copy(traceId = uuid, accountId = accountId)))
        }
        .handleErrorWith { e =>
          Stream.eval(errorCause"Analytics recompute failed for account ${accountId.value}" (e))
        }

    def checkDrift(accountId: AccountId, holdings: PositionSnapshot): F[Unit] =
      for {
        accountTargets <- targets.byAccount(accountId)
        drifts = Rebalancer.drift(Allocation.of(holdings), holdings, accountTargets)
        now <- UtcClock.nowUtc[F]
        _ <- drifts.filter(_.breached).traverse(dispatchDrift(accountId, _, now))
      } yield ()

    private def dispatchDrift(accountId: AccountId, d: Drift, now: ZonedDateTime): F[Unit] = {
      val ruleKey = s"drift:${accountId.value}:${d.dimension.value}:${d.key}"
      val alert = Alert(
        ruleKey,
        None,
        AlertKind.AllocationDrift,
        s"Allocation drift: ${d.dimension.value}/${d.key}",
        s"Target ${pct(d.targetPct)}, actual ${pct(d.actualPct)}, drift ${pct(d.driftPct)}",
        Some(d.driftPct),
        now
      )
      dispatcher.dispatch(alert, DriftAlertPolicy, channels).void
    }

    private def pct(v: BigDecimal): String =
      s"${v.setScale(PercentScale, RoundingMode.HALF_UP)}%"
  }
}
