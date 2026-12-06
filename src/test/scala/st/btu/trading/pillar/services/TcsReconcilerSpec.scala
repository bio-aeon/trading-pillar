package st.btu.trading.pillar.services

import cats.effect.IO
import cats.effect.testing.specs2.CatsEffect
import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.market.{BrokerInstrument, FutureTerms, Ticker, Underlying}
import st.btu.trading.pillar.models.tcs.{TcsPosition, TcsPositions}
import st.btu.trading.pillar.testkit.AlertFakes.{FakeSystemAlerts, RaisedSystemAlert}
import st.btu.trading.pillar.testkit.AnalyticsFakes.accountOperation
import st.btu.trading.pillar.testkit.MarketDataFakes.delayForIO
import st.btu.trading.pillar.testkit.{AlertFakes, AnalyticsFakes, MarketDataFakes}
import tofu.logging.{Logging, Logs}

import java.time.{Instant, LocalDate}

class TcsReconcilerSpec extends Specification with CatsEffect {

  private implicit val logs: Logs[IO, IO] =
    Logs.const[IO, IO](Logging.Make.plain[IO].forService[TcsReconciler[IO]])

  private val accountId = AccountId(1)
  private val asOf = Instant.parse("2026-12-05T09:00:00Z")
  private val earlier = Instant.parse("2026-12-04T10:00:00Z")

  private val sberFigi = "BBG004730N88"
  private val gazpFigi = "BBG004730RP0"
  private val futureFigi = "FUTSI0326000"
  private val optionFigi = "TCSOPT000001"

  private def bought(figi: String, units: BigDecimal, at: Instant = earlier): AccountOperation =
    accountOperation(accountId, OperationKind.Buy, 0, at, instrument = Some(figi), quantity = units)

  private def deposited(amount: BigDecimal): AccountOperation =
    accountOperation(accountId, OperationKind.Deposit, amount, earlier)

  private def reported(
    instruments: List[(String, BigDecimal)] = Nil,
    money: List[(String, BigDecimal)] = Nil
  ): TcsPositions =
    TcsPositions(
      instruments.map { case (figi, units) =>
        TcsPosition(Figi(figi), Option.when(figi == sberFigi)(Ticker("SBER")), units)
      },
      money.map { case (code, amount) => Currency(code) -> amount }.toMap,
      limitsLoading = false
    )

  private final case class Fixture(reconciler: TcsReconciler[IO], alerts: FakeSystemAlerts) {
    def reconcile(positions: TcsPositions, at: Instant = asOf): IO[Unit] =
      reconciler.reconcile(accountId, positions, at)

    def raised: IO[List[RaisedSystemAlert]] = alerts.raised

    def resolved: IO[List[String]] = alerts.resolved
  }

  private def fixture(
    operations: List[AccountOperation] = Nil,
    records: List[BrokerInstrument] = Nil
  ): IO[Fixture] =
    for {
      alerts <- AlertFakes.systemAlerts()
      recorded <- AnalyticsFakes.accountOperationStorage(operations)
      instruments <- MarketDataFakes.brokerInstrumentStorage(records)
      reconciler <- TcsReconciler.create[IO, IO](recorded, instruments, alerts)
    } yield Fixture(reconciler, alerts)

  private val tenSber = List(bought(sberFigi, 10))
  private val twelveSber = reported(List(sberFigi -> 12))
  private val tenSberReported = reported(List(sberFigi -> 10))

  "TcsReconciler" >> {
    "reconcile" >> {
      "raises nothing when a comparison first finds a difference" >> {
        for {
          f <- fixture(tenSber)
          _ <- f.reconcile(twelveSber)
          raised <- f.raised
        } yield raised must beEmpty
      }

      "raises a difference two consecutive comparisons find, naming the position and both amounts" >> {
        for {
          f <- fixture(tenSber)
          _ <- f.reconcile(twelveSber)
          _ <- f.reconcile(twelveSber)
          raised <- f.raised
        } yield raised.map(alert =>
          (alert.name, alert.body.linesIterator.toList.last)
        ) must_== List("tcs-reconciliation:1" -> s"SBER (FIGI $sberFigi): recorded 10, Tinkoff 12")
      }

      "raises again only when the differences change" >> {
        for {
          f <- fixture(tenSber)
          _ <- f.reconcile(twelveSber)
          _ <- f.reconcile(twelveSber)
          _ <- f.reconcile(twelveSber)
          _ <- f.reconcile(reported(List(sberFigi -> 15)))
          _ <- f.reconcile(reported(List(sberFigi -> 15)))
          raised <- f.raised
        } yield raised.map(_.body.linesIterator.toList.last) must_== List(
          s"SBER (FIGI $sberFigi): recorded 10, Tinkoff 12",
          s"SBER (FIGI $sberFigi): recorded 10, Tinkoff 15"
        )
      }

      "resolves the difference alert at every comparison that finds no difference" >> {
        for {
          f <- fixture(tenSber)
          _ <- f.reconcile(twelveSber)
          _ <- f.reconcile(twelveSber)
          _ <- f.reconcile(tenSberReported)
          _ <- f.reconcile(tenSberReported)
          resolved <- f.resolved
        } yield resolved must_== List("tcs-reconciliation:1", "tcs-reconciliation:1")
      }

      "never announces a difference the next comparison no longer finds" >> {
        for {
          f <- fixture(tenSber)
          _ <- f.reconcile(twelveSber)
          _ <- f.reconcile(tenSberReported)
          raised <- f.raised
        } yield raised must beEmpty
      }

      "names money by its currency" >> {
        for {
          f <- fixture(deposited(1000) :: tenSber)
          positions = reported(List(sberFigi -> 10), List("RUB" -> 900))
          _ <- f.reconcile(positions)
          _ <- f.reconcile(positions)
          raised <- f.raised
        } yield raised.map(_.body.linesIterator.toList.last) must_== List(
          "money in RUB: recorded 1000, Tinkoff 900"
        )
      }

      "names an instrument Tinkoff does not report by the ticker of its record" >> {
        val gazpRecord = MarketDataFakes.brokerInstrument(gazpFigi, Ticker("GAZP"))
        for {
          f <- fixture(List(bought(gazpFigi, 5)), List(gazpRecord))
          _ <- f.reconcile(reported())
          _ <- f.reconcile(reported())
          raised <- f.raised
        } yield raised.map(_.body.linesIterator.toList.last) must_== List(
          s"GAZP (FIGI $gazpFigi): recorded 5, Tinkoff 0"
        )
      }

      "leaves out a futures contract that expired before the day of the comparison" >> {
        val expiredDay = LocalDate.of(2026, 12, 1)
        val terms =
          FutureTerms(Underlying("Si"), expiredDay, expiredDay, BigDecimal(1), BigDecimal(1))
        val record = MarketDataFakes.brokerInstrument(
          futureFigi,
          Ticker("SiZ6"),
          instrumentType = "futures",
          futureTerms = Some(terms)
        )
        for {
          f <- fixture(List(bought(futureFigi, 2)), List(record))
          _ <- f.reconcile(reported())
          _ <- f.reconcile(reported())
          raised <- f.raised
        } yield raised must beEmpty
      }

      "leaves out an option, which Tinkoff reports without a FIGI" >> {
        val record =
          MarketDataFakes.brokerInstrument(
            optionFigi,
            Ticker("SBER-OPT"),
            instrumentType = "option"
          )
        for {
          f <- fixture(List(bought(optionFigi, 3)), List(record))
          _ <- f.reconcile(reported())
          _ <- f.reconcile(reported())
          raised <- f.raised
        } yield raised must beEmpty
      }

      "counts only the operations that occurred before Tinkoff's figures were read" >> {
        for {
          f <- fixture(bought(sberFigi, 5, at = asOf) :: tenSber)
          _ <- f.reconcile(tenSberReported)
          _ <- f.reconcile(tenSberReported)
          raised <- f.raised
        } yield raised must beEmpty
      }
    }
  }
}
