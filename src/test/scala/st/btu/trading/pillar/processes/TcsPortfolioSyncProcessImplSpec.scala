package st.btu.trading.pillar.processes

import cats.effect.testing.specs2.CatsEffect
import cats.effect.{IO, Ref}
import cats.syntax.apply.*
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import org.specs2.mutable.Specification
import st.btu.trading.pillar.data.ProcessContext
import st.btu.trading.pillar.models.domain.{AccountId, Currency}
import st.btu.trading.pillar.models.tcs.TcsPositions
import st.btu.trading.pillar.processes.TcsPortfolioSyncProcessImpl.AccountSync
import st.btu.trading.pillar.services.{TcsPortfolioService, TcsReconciler}
import st.btu.trading.pillar.testkit.AlertFakes.FakeSystemAlerts
import st.btu.trading.pillar.testkit.MarketDataFakes.delayForIO
import st.btu.trading.pillar.testkit.{AlertFakes, AnalyticsFakes, MarketDataFakes}
import tofu.WithLocal
import tofu.generate.GenUUID
import tofu.logging.{Logging, Logs}

import java.time.{ZoneOffset, ZonedDateTime}
import scala.concurrent.duration.*

class TcsPortfolioSyncProcessImplSpec extends Specification with CatsEffect {

  private val first = AccountId(1)
  private val second = AccountId(2)

  private val FastInterval = 10.millis
  private val SlowInterval = 1.hour
  private val FastPause = 1.milli
  private val PollEvery = 5.millis
  private val QuietPeriod = 300.millis
  // Below the example's own timeout. A run without enough by then fails with an assertion error,
  // since the CatsEffect integration reports any TimeoutException as a skipped example.
  private val Patience = 5.seconds

  private val startOfSync = ZonedDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)

  private val nothingHeld = TcsPositions(Nil, Map.empty, limitsLoading = false)

  private val reachNow =
    (_: Option[ZonedDateTime]) => IO.realTimeInstant.map(_.atZone(ZoneOffset.UTC))

  // What a service was asked to do: by which account's service, in the context of which account
  // and trace id, and what.
  private enum Request {
    case Rebuild
    case Sync(from: Option[ZonedDateTime])
    case Positions
  }

  private final case class Call(
    owner: AccountId,
    contextAccount: AccountId,
    contextTraceId: String,
    request: Request
  )

  private final case class Harness(
    local: WithLocal[IO, ProcessContext],
    calls: Ref[IO, List[Call]],
    alerts: FakeSystemAlerts
  ) {

    // A service that records its calls, then does `rebuild` or `sync`, or answers with `reported`.
    // A sync reaches the point `reach` gives for the one it began from: by default a day after it,
    // long before now.
    def service(
      owner: AccountId,
      rebuild: IO[Unit] = IO.unit,
      sync: IO[Unit] = IO.unit,
      reach: Option[ZonedDateTime] => IO[ZonedDateTime] = from =>
        IO.pure(from.fold(startOfSync)(_.plusDays(1))),
      reported: IO[TcsPositions] = IO.pure(nothingHeld)
    ): AccountSync[IO] =
      AccountSync(
        owner,
        new TcsPortfolioService[IO] {
          def syncOperations(
            interval: FiniteDuration,
            overlap: FiniteDuration,
            lastDt: Option[ZonedDateTime]
          ): IO[ZonedDateTime] =
            record(owner, Request.Sync(lastDt)) >> sync >> reach(lastDt)

          def rebuildTranslations: IO[Unit] = record(owner, Request.Rebuild) >> rebuild

          def positions: IO[TcsPositions] = record(owner, Request.Positions) >> reported
        }
      )

    private def record(owner: AccountId, request: Request): IO[Unit] =
      local.context.flatMap(context =>
        calls.update(_ :+ Call(owner, context.accountId, context.traceId, request))
      )

    def callsOf(owner: AccountId): IO[List[Request]] =
      calls.get.map(_.filter(_.owner == owner).map(_.request))

    def syncsOf(owner: AccountId): IO[Int] =
      callsOf(owner).map(_.count(_.isInstanceOf[Request.Sync]))

    def syncTraceIdsOf(owner: AccountId): IO[List[String]] =
      calls.get.map(_.collect { case Call(`owner`, _, traceId, Request.Sync(_)) => traceId })

    def positionReadsOf(owner: AccountId): IO[Int] =
      callsOf(owner).map(_.count(_ == Request.Positions))

    // Runs the process over `accounts`, syncing every `interval` once caught up and comparing with
    // Tinkoff every `reconcileInterval`, until `enough` holds, or until it ends by itself. The spec
    // fails if neither happens within `Patience`. Nothing is recorded for the comparison to read.
    def run(
      accounts: List[AccountSync[IO]],
      enough: IO[Boolean] = IO.pure(false),
      interval: FiniteDuration = FastInterval,
      reconcileInterval: FiniteDuration = SlowInterval
    ): IO[Unit] = {
      implicit val withLocal: WithLocal[IO, ProcessContext] = local
      implicit val genUUID: GenUUID[IO] = GenUUID.syncGenUUID[IO]
      implicit val logging: Logging[IO] =
        Logging.Make.plain[IO].forService[TcsPortfolioSyncProcess[IO]]
      implicit val logs: Logs[IO, IO] = Logs.const[IO, IO](logging)
      def untilEnough: IO[Unit] = enough.ifM(IO.unit, IO.sleep(PollEvery) >> untilEnough)
      val running = for {
        operations <- AnalyticsFakes.accountOperationStorage(Nil)
        instruments <- MarketDataFakes.brokerInstrumentStorage()
        reconciler <- TcsReconciler.create[IO, IO](operations, instruments, alerts)
        process = new TcsPortfolioSyncProcessImpl[IO](
          accounts,
          reconciler,
          alerts,
          interval,
          FastPause,
          reconcileInterval
        )
        _ <- IO.race(process.run.compile.drain, untilEnough)
      } yield ()
      running.timeoutTo(
        Patience,
        IO.raiseError(new AssertionError(s"the process did not have enough within $Patience"))
      )
    }
  }

  private def harness: IO[Harness] =
    for {
      local <- MarketDataFakes.withFiberLocal(ProcessContext("init", AccountId(0)))
      calls <- Ref.of[IO, List[Call]](List.empty)
      alerts <- AlertFakes.systemAlerts()
    } yield Harness(local, calls, alerts)

  private val boom = new RuntimeException("boom")

  "TcsPortfolioSyncProcessImpl" >> {
    "run" >> {
      "syncs each account it is given in a context naming that account" >> {
        for {
          h <- harness
          _ <- h.run(
            List(h.service(first), h.service(second)),
            enough = (h.syncsOf(first), h.syncsOf(second)).mapN(_ >= 1 && _ >= 1)
          )
          calls <- h.calls.get
        } yield {
          calls.map(_.owner).toSet must_== Set(first, second)
          calls.filter(call => call.owner != call.contextAccount) must beEmpty
        }
      }

      "syncs nothing when it is given no account" >> {
        for {
          h <- harness
          _ <- h.run(Nil)
          calls <- h.calls.get
        } yield calls must beEmpty
      }

      "records the operations stored for an account again, once, before its first sync" >> {
        for {
          h <- harness
          _ <- h.run(List(h.service(first)), enough = h.syncsOf(first).map(_ >= 2))
          requests <- h.callsOf(first)
        } yield {
          requests.headOption must beSome[Request](Request.Rebuild)
          requests.count(_ == Request.Rebuild) must_== 1
        }
      }

      "continues each sync from the point the previous one reached" >> {
        for {
          h <- harness
          _ <- h.run(List(h.service(first)), enough = h.syncsOf(first).map(_ >= 3))
          requests <- h.callsOf(first)
        } yield requests.collect { case Request.Sync(from) => from }.take(3) must_== List(
          None,
          Some(startOfSync),
          Some(startOfSync.plusDays(1))
        )
      }

      "while the window a sync read ends more than a window before now" >> {
        "reads the next window after the catch-up pause rather than the interval" >> {
          for {
            h <- harness
            _ <- h.run(
              List(h.service(first)),
              enough = h.syncsOf(first).map(_ >= 3),
              interval = SlowInterval
            )
            requests <- h.callsOf(first)
          } yield requests.collect { case Request.Sync(from) => from }.take(3) must_== List(
            None,
            Some(startOfSync),
            Some(startOfSync.plusDays(1))
          )
        }

        "reads each window under a trace id of its own" >> {
          for {
            h <- harness
            _ <- h.run(
              List(h.service(first)),
              enough = h.syncsOf(first).map(_ >= 3),
              interval = SlowInterval
            )
            traceIds <- h.syncTraceIdsOf(first)
          } yield traceIds.take(3).distinct must haveSize(3)
        }
      }

      "once a sync reaches the present" >> {
        "waits the interval before syncing again" >> {
          for {
            h <- harness
            _ <- h.run(
              List(h.service(first, reach = reachNow)),
              enough = h
                .syncsOf(first)
                .flatMap(syncs =>
                  if (syncs >= 1) IO.sleep(QuietPeriod).as(true) else IO.pure(false)
                ),
              interval = SlowInterval
            )
            syncs <- h.syncsOf(first)
          } yield syncs must_== 1
        }
      }

      "comparing what an account recorded with what Tinkoff reports" >> {
        "reads Tinkoff's figures before the run's sync, once the account has caught up" >> {
          for {
            h <- harness
            _ <- h.run(
              List(h.service(first, reach = reachNow)),
              enough = h.syncsOf(first).map(_ >= 3)
            )
            requests <- h.callsOf(first)
          } yield requests.take(4) must beLike {
            case List(
                  Request.Rebuild,
                  Request.Sync(None),
                  Request.Positions,
                  Request.Sync(Some(_))
                ) =>
              ok
          }
        }

        "reads Tinkoff's figures at most once per reconcile interval" >> {
          for {
            h <- harness
            _ <- h.run(
              List(h.service(first, reach = reachNow)),
              enough = h.syncsOf(first).map(_ >= 4)
            )
            reads <- h.positionReadsOf(first)
          } yield reads must_== 1
        }

        "reads Tinkoff's figures again at the next run while Tinkoff is loading the account's limits" >> {
          for {
            h <- harness
            answers <- Ref.of[IO, List[Boolean]](List(true))
            loadingFirst = answers
              .modify(pending => (pending.drop(1), pending.headOption.getOrElse(false)))
              .map(loading => nothingHeld.copy(limitsLoading = loading))
            _ <- h.run(
              List(h.service(first, reach = reachNow, reported = loadingFirst)),
              enough = h.syncsOf(first).map(_ >= 4)
            )
            reads <- h.positionReadsOf(first)
          } yield reads must_== 2
        }

        "reads none while the account is behind" >> {
          for {
            h <- harness
            _ <- h.run(List(h.service(first)), enough = h.syncsOf(first).map(_ >= 4))
            reads <- h.positionReadsOf(first)
          } yield reads must_== 0
        }

        "keeps syncing when reading Tinkoff's figures fails, and reads them again only after the interval" >> {
          for {
            h <- harness
            _ <- h.run(
              List(h.service(first, reach = reachNow, reported = IO.raiseError(boom))),
              enough = h.syncsOf(first).map(_ >= 4)
            )
            reads <- h.positionReadsOf(first)
            raised <- h.alerts.raised
          } yield {
            reads must_== 1
            raised must beEmpty
          }
        }

        "raises the reconciliation alert once two comparisons find the same difference" >> {
          val rubles = nothingHeld.copy(money = Map(Currency("RUB") -> BigDecimal(100)))
          for {
            h <- harness
            _ <- h.run(
              List(h.service(first, reach = reachNow, reported = IO.pure(rubles))),
              enough = h.alerts.raised.map(_.nonEmpty),
              reconcileInterval = FastInterval
            )
            raised <- h.alerts.raised
          } yield raised.map(_.name) must_== List("tcs-reconciliation:1")
        }
      }

      "when an account's sync fails" >> {
        "raises a system alert named after that account only, and keeps syncing the others" >> {
          for {
            h <- harness
            _ <- h.run(
              List(h.service(first, sync = IO.raiseError(boom)), h.service(second)),
              enough = (h.alerts.raised.map(_.nonEmpty), h.syncsOf(second)).mapN(_ && _ >= 2)
            )
            raised <- h.alerts.raised
          } yield raised.map(_.name).distinct must_== List("process-crashed:tcs-portfolio-sync:1")
        }

        "starts that account's sync again after the interval" >> {
          for {
            h <- harness
            _ <- h.run(
              List(h.service(first, sync = IO.raiseError(boom))),
              enough = h.syncsOf(first).map(_ >= 2)
            )
            syncs <- h.syncsOf(first)
          } yield syncs must be_>=(2)
        }
      }

      "when recording an account's stored operations again fails" >> {
        "tries again, and syncs the account only once it has succeeded" >> {
          for {
            h <- harness
            attempts <- Ref.of[IO, Int](0)
            failFirst = attempts
              .getAndUpdate(_ + 1)
              .flatMap(n => if (n == 0) IO.raiseError(boom) else IO.unit)
            _ <- h.run(
              List(h.service(first, rebuild = failFirst)),
              enough = h.syncsOf(first).map(_ >= 1)
            )
            requests <- h.callsOf(first)
            raised <- h.alerts.raised
          } yield {
            requests.take(3) must_== List(Request.Rebuild, Request.Rebuild, Request.Sync(None))
            raised.map(_.name) must_== List("process-crashed:tcs-portfolio-sync:1")
          }
        }
      }
    }
  }
}
