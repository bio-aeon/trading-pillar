package st.btu.trading.pillar.processes

import cats.effect.IO
import cats.effect.testing.specs2.CatsEffect
import org.specs2.mutable.Specification
import st.btu.trading.pillar.alerts.SystemAlerts
import st.btu.trading.pillar.data.ProcessContext
import st.btu.trading.pillar.models.Account
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.domain.OperationRef.value
import st.btu.trading.pillar.testkit.CorrectionFakes.FakeCorrectionEntryStorage
import st.btu.trading.pillar.testkit.MarketDataFakes.delayForIO
import st.btu.trading.pillar.testkit.{AnalyticsFakes, CorrectionFakes, MarketDataFakes}
import tofu.WithLocal
import tofu.generate.GenUUID
import tofu.logging.{Logging, Logs}

import java.time.{Instant, ZonedDateTime}
import scala.concurrent.duration.*

class CorrectionProcessImplSpec extends Specification with CatsEffect {

  private val first = AccountId(1)
  private val second = AccountId(2)

  private def account(id: AccountId): Account =
    Account(id, "account", Broker.Tinkoff, ZonedDateTime.now)

  private def variationMargin(id: Long, accountId: AccountId, cash: BigDecimal): CorrectionEntry =
    CorrectionEntry(
      CorrectionEntryId(id),
      accountId,
      Instant.parse("2022-12-31T00:00:00Z"),
      Currency("RUB"),
      CorrectionChange.Cash(CorrectionKind.VariationMargin, cash)
    )

  private val Patience = 5.seconds

  // Runs the process over `accounts` until its first run has recorded every account. The example
  // fails if no run completes within `Patience`.
  private def runOnce(accounts: List[Account], storage: FakeCorrectionEntryStorage): IO[Unit] =
    MarketDataFakes.withLocal(ProcessContext("init", first)).flatMap { wl =>
      implicit val withLocal: WithLocal[IO, ProcessContext] = wl
      implicit val genUUID: GenUUID[IO] = GenUUID.syncGenUUID[IO]
      implicit val logs: Logs[IO, IO] =
        Logs.const[IO, IO](Logging.Make.plain[IO].forService[CorrectionProcess[IO]])
      for {
        accountStorage <- AnalyticsFakes.accountStorage(accounts)
        process <- CorrectionProcessImpl
          .create[IO, IO](accountStorage, storage, SystemAlerts.noop[IO], 1.millisecond)
        _ <- process.run
          .take(1)
          .compile
          .drain
          .timeoutTo(
            Patience,
            IO.raiseError(new AssertionError(s"no run completed within $Patience"))
          )
      } yield ()
    }

  private def recordedCash(storage: FakeCorrectionEntryStorage) =
    storage.recorded.map(_.view.mapValues(_.map(op => op.ref.value -> op.amount)).toMap)

  "CorrectionProcessImpl" >> {
    "run" >> {
      "records the operations of each account's corrections" >> {
        for {
          storage <- CorrectionFakes.correctionEntryStorage(
            List(variationMargin(1, first, 100), variationMargin(2, second, -40))
          )
          _ <- runOnce(List(account(first), account(second)), storage)
          recorded <- recordedCash(storage)
        } yield recorded must_== Map(
          first -> List("correction:1" -> BigDecimal(100)),
          second -> List("correction:2" -> BigDecimal(-40))
        )
      }

      "records no operation for an account without corrections, so that its stale ones go" >> {
        for {
          storage <- CorrectionFakes.correctionEntryStorage(Nil)
          _ <- runOnce(List(account(first)), storage)
          recorded <- storage.recorded
        } yield recorded must_== Map(first -> Nil)
      }

      "keeps recording the other accounts when one account's corrections cannot be read" >> {
        for {
          storage <- CorrectionFakes
            .correctionEntryStorageUnreadableFor(first, List(variationMargin(2, second, -40)))
          _ <- runOnce(List(account(first), account(second)), storage)
          recorded <- recordedCash(storage)
        } yield recorded must_== Map(second -> List("correction:2" -> BigDecimal(-40)))
      }
    }
  }
}
