package st.btu.trading.pillar.analytics.portfolio

import cats.effect.IO
import cats.effect.testing.specs2.CatsEffect
import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.domain.Currency.value
import st.btu.trading.pillar.models.market.*
import st.btu.trading.pillar.testkit.{AnalyticsFakes, MarketDataFakes}

import java.time.{LocalDate, ZoneOffset}

class PortfolioValuationReportSpec extends Specification with CatsEffect {
  private val account = AccountId(1)
  private val eur = Currency("EUR")
  private val usd = Currency("USD")
  private val pair = Ticker("EURUSD=X")
  private val figi = "F1"
  private val first = LocalDate.of(2026, 1, 1)
  private val second = first.plusDays(1)

  private def point(date: LocalDate, value: BigDecimal): ValuationPoint =
    ValuationPoint(date, value, 0, 0)

  private def deposit(date: LocalDate, amount: BigDecimal): AccountOperation =
    AnalyticsFakes.accountOperation(
      account,
      OperationKind.Deposit,
      amount,
      date.atStartOfDay(ZoneOffset.UTC).toInstant,
      currency = eur.value
    )

  private def buy(currency: Currency, quantity: BigDecimal): AccountOperation =
    AnalyticsFakes.accountOperation(
      account,
      OperationKind.Buy,
      0,
      first.atStartOfDay(ZoneOffset.UTC).toInstant,
      Some(figi),
      quantity,
      currency.value
    )

  private def bar(ticker: Ticker, date: LocalDate, close: BigDecimal): Bar =
    Bar(ticker, date, close, close, close, close, close, 0L, Source.Yahoo)

  private def service(
    operations: List[AccountOperation],
    bars: List[Bar],
    records: List[BrokerInstrument] = Nil
  ): IO[PortfolioValuationService.Reporting[IO]] =
    for {
      ledger <- AnalyticsFakes.accountOperationStorage(operations)
      directory <- MarketDataFakes.instrumentDirectory(records)
      instruments <- MarketDataFakes.instrumentStorage()
      prices <- MarketDataFakes.priceHistoryStorage(bars)
      sources <- MarketDataFakes.marketDataSources(yahoo = Some(MarketDataFakes.symbolViews))
    } yield PortfolioValuationServiceImpl.createReporting[IO](
      ledger,
      directory,
      instruments,
      sources,
      prices,
      ValuationConfig(baseCurrency = usd)
    )

  "PortfolioValuationReport" >> {
    "retained history" >> {
      "converts opening cash and later flows at each day's rate in the requested snapshots" >> {
        val opening = LocalDate.of(2000, 1, 1)
        for {
          valuation <- service(
            List(deposit(opening, 100), deposit(second, 50)),
            List(bar(pair, first, BigDecimal("1.2")), bar(pair, second, BigDecimal("1.3")))
          )
          report <- valuation.report(account, first, second, Set(first, second))
        } yield {
          report.series.points must_== Vector(
            ValuationPoint(first, 120, 120, 0),
            ValuationPoint(second, 195, 195, 65)
          )
          report.snapshots.map(snapshot => (snapshot.date, snapshot.cash, snapshot.total)) must_==
            Vector(
              (first, BigDecimal(120), BigDecimal(120)),
              (second, BigDecimal(195), BigDecimal(195))
            )
          report.missingRates must beEmpty
          report.rateSamples.map(sample => (sample.ticker, sample.barDate)) must_==
            Vector((pair, second))
        }
      }

    }

    "FX requirements" >> {
      "reports the first missing rate without using a future close, separately from an unpriced holding" >> {
        val ticker = Ticker("AAA")
        for {
          valuation <- service(
            List(deposit(first, 100), buy(usd, 1)),
            List(bar(pair, second, BigDecimal("1.3"))),
            List(MarketDataFakes.brokerInstrument(figi, ticker, currency = usd.value))
          )
          report <- valuation.report(account, first, second, Set(first, second))
        } yield {
          report.missingRates must_== Vector(MissingValuationRate(eur, pair, first))
          report.snapshots.map(_.unpriced) must_== Vector(1, 1)
          report.series.points.map(_.value) must_== Vector(BigDecimal(0), BigDecimal(130))
        }
      }

      "requires a positive rate to value a priced foreign holding" >> {
        val ticker = Ticker("SHARE")
        for {
          valuation <- service(
            List(buy(eur, 2)),
            List(bar(ticker, first, 10), bar(pair, first, 0), bar(pair, second, BigDecimal("1.5"))),
            List(MarketDataFakes.brokerInstrument(figi, ticker, currency = eur.value))
          )
          report <- valuation.report(account, first, second, Set(first, second))
        } yield {
          report.missingRates must_== Vector(MissingValuationRate(eur, pair, first))
          report.series.points must_== Vector(point(first, 0), point(second, 30))
          report.snapshots.map(_.total) must_== Vector(BigDecimal(0), BigDecimal(30))
          report.snapshots.map(_.unpriced) must_== Vector(1, 0)
          report.snapshots.map(_.positions.head.value) must_== Vector(None, Some(BigDecimal(30)))
        }
      }

      "requires FX for a foreign future only when a snapshot needs its exposure" >> {
        val ticker = Ticker("FUTURE")
        val expiry = LocalDate.of(2027, 1, 1)
        val terms = FutureTerms(Underlying("SHARE"), expiry, expiry, 1, 2)
        val contract = MarketDataFakes.brokerInstrument(
          figi,
          ticker,
          currency = eur.value,
          instrumentType = "futures",
          futureTerms = Some(terms)
        )
        for {
          valuation <- service(
            List(buy(eur, 2)),
            List(bar(ticker, first, 10), bar(pair, second, BigDecimal("1.5"))),
            List(contract)
          )
          daily <- valuation.report(account, first, second, Set.empty)
          later <- valuation.report(account, first, second, Set(second))
          report <- valuation.report(account, first, second, Set(first, second))
        } yield {
          daily.missingRates must beEmpty
          later.missingRates must beEmpty
          report.missingRates must_== Vector(MissingValuationRate(eur, pair, first))
          report.series.points must_== Vector(point(first, 0), point(second, 0))
          report.snapshots.map(_.total) must_== Vector(BigDecimal(0), BigDecimal(0))
          report.snapshots.map(_.positions.head.future) must_== Vector(
            Some(FutureExposure.Unpriced(2)),
            Some(FutureExposure.Known(2, 60))
          )
        }
      }
    }
  }
}
