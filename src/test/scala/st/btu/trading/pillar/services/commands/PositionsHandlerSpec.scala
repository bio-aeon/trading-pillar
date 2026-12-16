package st.btu.trading.pillar.services.commands

import cats.effect.IO
import cats.effect.testing.specs2.CatsEffect
import org.specs2.mutable.Specification
import st.btu.trading.pillar.analytics.portfolio.*
import st.btu.trading.pillar.models.domain.{AccountId, Currency, InstrumentKey}
import st.btu.trading.pillar.models.market.Ticker
import st.btu.trading.pillar.models.tg.ChatId
import st.btu.trading.pillar.testkit.{AnalyticsFakes, Fakes}
import st.btu.trading.pillar.testkit.MarketDataFakes.instrumentKey

import java.time.LocalDate

class PositionsHandlerSpec extends Specification with CatsEffect {

  private val chatId = ChatId(1L)
  private val accountId = AccountId(1)
  private val rub = Currency("RUB")
  private val today = LocalDate.now

  private def position(
    figi: String,
    ticker: Option[String],
    quantity: BigDecimal,
    price: Option[BigDecimal],
    value: Option[BigDecimal],
    weight: Option[BigDecimal]
  ): PositionValue =
    PositionValue(
      instrumentKey(figi),
      ticker.map(Ticker(_)),
      name = None,
      instrumentType = Some("share"),
      currency = Some(rub),
      exchange = Some("MOEX"),
      source = None,
      quantity = quantity,
      price = price,
      value = value,
      weight = weight,
      dayReturn = None,
      future = None
    )

  // A futures contract, worth zero whatever it controls.
  private def contract(quantity: BigDecimal, exposure: FutureExposure): PositionValue =
    position("FUT1", Some("SFH7"), quantity, Some(BigDecimal(95000)), Some(BigDecimal(0)), None)
      .copy(instrumentType = Some("futures"), future = Some(exposure))

  private def replyFor(positions: PositionValue*): IO[String] = {
    val snapshot = PositionSnapshot(
      today,
      rub,
      positions.toVector,
      cash = BigDecimal(0),
      total = BigDecimal(0),
      dayChange = BigDecimal(0),
      unpriced = 0
    )
    for {
      tgGateway <- Fakes.tgGateway()
      valuations <- AnalyticsFakes.portfolioValuationService(positionSnapshots =
        Map(accountId -> IO.pure(snapshot))
      )
      _ <- new PositionsHandler[IO](tgGateway, valuations, accountId).handle(chatId, Nil)
      messages <- tgGateway.sentMessages
    } yield messages.head.message
  }

  private def replyWithCostBasis(
    snapshot: PositionSnapshot,
    basis: Map[InstrumentKey, BigDecimal]
  ): IO[String] = {
    val valuations = new PortfolioValuationService.CostBasisReporting[IO] {
      def dailySeries(accountId: AccountId, from: LocalDate, to: LocalDate): IO[ValuationSeries] =
        IO.raiseError(new UnsupportedOperationException)
      def positionsAsOf(accountId: AccountId, date: LocalDate): IO[PositionSnapshot] =
        IO.raiseError(new UnsupportedOperationException)
      def report(
        accountId: AccountId,
        from: LocalDate,
        to: LocalDate,
        snapshotDates: Set[LocalDate]
      ): IO[PortfolioValuationReport] =
        IO.raiseError(new UnsupportedOperationException)
      def reportWithCostBasis(
        accountId: AccountId,
        from: LocalDate,
        to: LocalDate,
        snapshotDates: Set[LocalDate]
      ): IO[PortfolioValuationReportWithCostBasis] =
        IO.raiseError(new UnsupportedOperationException)
      def positionsWithCostBasis(
        accountId: AccountId,
        date: LocalDate
      ): IO[PositionSnapshotWithCostBasis] =
        IO.pure(PositionSnapshotWithCostBasis(snapshot, basis))
    }
    for {
      gateway <- Fakes.tgGateway()
      _ <- PositionsHandler.withCostBasis[IO](gateway, valuations, accountId).handle(chatId, Nil)
      messages <- gateway.sentMessages
    } yield messages.head.message
  }

  "PositionsHandler" >> {
    "handle" >> {

      "shows cost basis in the holding currency even without a market price" >> {
        val holding = position("F1", Some("AAA"), 2, None, None, None)
          .copy(currency = Some(Currency("USD")))
        val snapshot = PositionSnapshot(today, rub, Vector(holding), 0, 0, 0, 1)
        replyWithCostBasis(snapshot, Map(holding.instrument -> BigDecimal("0.00000823")))
          .map(_ must contain("Moving weighted-average cost basis\nAAA: 0.00000823 USD per unit"))
      }

      "keeps all position rows, cash and total when cost bases exceed the reply limit" >> {
        val holdings = (1 to 50).map { n =>
          position(
            s"F$n",
            Some(s"LONGHOLDINGTICKER$n"),
            2,
            Some(BigDecimal(50)),
            Some(BigDecimal(100)),
            None
          )
        }.toVector
        val snapshot = PositionSnapshot(today, rub, holdings, 200, 5200, 0, 0)
        val basis = holdings.map(_.instrument -> BigDecimal(40)).toMap
        replyWithCostBasis(snapshot, basis).map { message =>
          (1 to 50).forall(n =>
            message.contains(s"LONGHOLDINGTICKER$n 2 @ 50.00 = 100.00")
          ) must beTrue
          message must contain("Cash: 200.00\nTotal: 5200.00")
          message must contain("Moving weighted-average cost basis")
          message must not(contain("LONGHOLDINGTICKER50: 40.00 RUB per unit"))
          message.length must be_<=(CommandReply.MaxLength)
        }
      }

      "shows the close date beside a holding's price" >> {
        val holding =
          position("F1", Some("AAA"), 2, Some(BigDecimal(50)), Some(BigDecimal(100)), None)
            .copy(priceDate = Some(LocalDate.of(2026, 1, 5)))
        replyFor(holding).map(_ must contain("@ 50.00 (2026-01-05)"))
      }

      "lists positions sorted by value descending, then cash and total" >> {
        val snapshot = PositionSnapshot(
          today,
          rub,
          Vector(
            position(
              "F1",
              Some("AAA"),
              10,
              Some(BigDecimal(50)),
              Some(BigDecimal(500)),
              Some(BigDecimal("0.5"))
            ),
            position(
              "F2",
              Some("BBB"),
              3,
              Some(BigDecimal(100)),
              Some(BigDecimal(300)),
              Some(BigDecimal("0.3"))
            )
          ),
          cash = BigDecimal(200),
          total = BigDecimal(1000),
          dayChange = BigDecimal(0),
          unpriced = 0
        )
        for {
          tgGateway <- Fakes.tgGateway()
          valuations <- AnalyticsFakes.portfolioValuationService(positionSnapshots =
            Map(accountId -> IO.pure(snapshot))
          )
          handler = new PositionsHandler[IO](tgGateway, valuations, accountId)
          _ <- handler.handle(chatId, Nil)
          messages <- tgGateway.sentMessages
        } yield {
          val msg = messages.head.message
          val aaaIdx = msg.indexOf("AAA")
          val bbbIdx = msg.indexOf("BBB")
          aaaIdx must be_>=(0)
          bbbIdx must be_>(aaaIdx)
          msg must contain("10 @ 50.00 = 500.00 (50.00%)")
          msg must contain("3 @ 100.00 = 300.00 (30.00%)")
          msg must contain("Cash: 200.00")
          msg must contain("Total: 1000.00")
        }
      }

      "prints the price of a coin below a cent in its significant digits" >> {
        // 1,000,000 coins at 0.00000823 are worth 8.23, 0.82% of 1000
        val snapshot = PositionSnapshot(
          today,
          rub,
          Vector(
            position(
              "F1",
              Some("SHIB"),
              1000000,
              Some(BigDecimal("0.000008230000000000")),
              Some(BigDecimal("8.23")),
              Some(BigDecimal("0.00823"))
            )
          ),
          cash = BigDecimal(991.77),
          total = BigDecimal(1000),
          dayChange = BigDecimal(0),
          unpriced = 0
        )
        for {
          tgGateway <- Fakes.tgGateway()
          valuations <- AnalyticsFakes.portfolioValuationService(positionSnapshots =
            Map(accountId -> IO.pure(snapshot))
          )
          handler = new PositionsHandler[IO](tgGateway, valuations, accountId)
          _ <- handler.handle(chatId, Nil)
          messages <- tgGateway.sentMessages
        } yield messages.head.message must contain("SHIB 1000000 @ 0.00000823 = 8.23 (0.82%)")
      }

      "marks an unpriced position and falls back to the instrument id when there is no ticker" >> {
        val snapshot = PositionSnapshot(
          today,
          rub,
          Vector(position("UNMAPPED", None, 5, None, None, None)),
          cash = BigDecimal(0),
          total = BigDecimal(0),
          dayChange = BigDecimal(0),
          unpriced = 1
        )
        for {
          tgGateway <- Fakes.tgGateway()
          valuations <- AnalyticsFakes.portfolioValuationService(positionSnapshots =
            Map(accountId -> IO.pure(snapshot))
          )
          handler = new PositionsHandler[IO](tgGateway, valuations, accountId)
          _ <- handler.handle(chatId, Nil)
          messages <- tgGateway.sentMessages
        } yield {
          val msg = messages.head.message
          msg must contain("UNMAPPED 5 (unpriced)")
        }
      }

      "prints a quantity as plain digits, without trailing zeros or an exponent" >> {
        val priced = Some(BigDecimal(100))
        val snapshot = PositionSnapshot(
          today,
          rub,
          Vector(
            // As a numeric column of scale 18 reads back a whole number, a fraction and a speck.
            position("F1", Some("AAA"), BigDecimal("10.000000000000000000"), priced, priced, None),
            position("F2", Some("BBB"), BigDecimal("0.500000000000000000"), priced, priced, None),
            position("F3", Some("CCC"), BigDecimal("0.00000012"), priced, priced, None),
            position("F4", None, BigDecimal("1E+3"), None, None, None)
          ),
          cash = BigDecimal(0),
          total = BigDecimal(0),
          dayChange = BigDecimal(0),
          unpriced = 1
        )
        for {
          tgGateway <- Fakes.tgGateway()
          valuations <- AnalyticsFakes.portfolioValuationService(positionSnapshots =
            Map(accountId -> IO.pure(snapshot))
          )
          handler = new PositionsHandler[IO](tgGateway, valuations, accountId)
          _ <- handler.handle(chatId, Nil)
          messages <- tgGateway.sentMessages
        } yield {
          val msg = messages.head.message
          msg must contain("AAA 10 @ 100.00")
          msg must contain("BBB 0.5 @ 100.00")
          msg must contain("CCC 0.00000012 @ 100.00")
          msg must contain("F4 1000 (unpriced)")
        }
      }

      "reports 'No positions.' when the snapshot is empty" >> {
        val snapshot =
          PositionSnapshot(today, rub, Vector.empty, BigDecimal(0), BigDecimal(0), BigDecimal(0), 0)
        for {
          tgGateway <- Fakes.tgGateway()
          valuations <- AnalyticsFakes.portfolioValuationService(positionSnapshots =
            Map(accountId -> IO.pure(snapshot))
          )
          handler = new PositionsHandler[IO](tgGateway, valuations, accountId)
          _ <- handler.handle(chatId, Nil)
          messages <- tgGateway.sentMessages
        } yield messages.head.message must contain("No positions.")
      }

      "futures" >> {

        "shows the contracts, the last close and the exposure of a priced one" >> {
          replyFor(contract(2, FutureExposure.Known(79, BigDecimal(190000))))
            .map(_ must contain("SFH7 2 contracts @ 95000, exposure 190000.00"))
        }

        "says contract for a single one" >> {
          replyFor(contract(1, FutureExposure.Known(79, BigDecimal(95000))))
            .map(_ must contain("SFH7 1 contract @ 95000, exposure 95000.00"))
        }

        "shows a short position with negative contracts and exposure" >> {
          replyFor(contract(-2, FutureExposure.Known(79, BigDecimal(-190000))))
            .map(_ must contain("SFH7 -2 contracts @ 95000, exposure -190000.00"))
        }

        "says the exposure is unknown when there is no close or rate" >> {
          replyFor(contract(2, FutureExposure.Unpriced(79)))
            .map(_ must contain("SFH7 2 contracts (exposure unknown)"))
        }

        "says the terms are unknown for a contract without them" >> {
          replyFor(contract(2, FutureExposure.TermsUnknown))
            .map(_ must contain("SFH7 2 contracts (terms unknown)"))
        }
      }
    }
  }
}
