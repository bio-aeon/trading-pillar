package st.btu.trading.pillar.tax

import cats.effect.IO
import cats.effect.testing.specs2.CatsEffect
import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.market.*
import st.btu.trading.pillar.testkit.{AnalyticsFakes, MarketDataFakes, TaxFakes}
import st.btu.trading.pillar.testkit.MarketDataFakes.brokerInstrument

import java.time.{Instant, LocalDate, ZoneOffset}

class AccountTaxServiceSpec extends Specification with CatsEffect {
  private val Instrument = "FIGI"
  private val ReportYear = 2025
  private val First = AccountId(1)
  private val Second = AccountId(2)
  private val Rub = Currency("RUB")
  private val Usd = Currency("USD")
  private val Eur = Currency("EUR")
  private val Usdt = Currency("USDT")
  private val Origin = SourceSetting.Yahoo(None)
  private val Day = LocalDate.of(2025, 6, 9)
  private val Cutoff = Instant.parse("2026-01-01T00:00:00Z")
  private val EuroDollar = TaxFxSeries(Eur, Usd, Ticker("EURUSD=X"), Origin)
  private val TetherDollar = TaxFxSeries(Usdt, Usd, Ticker("USDT-USD"), Origin)
  private val DollarRouble = TaxFxSeries(Usd, Rub, Ticker("USDRUB=X"), Origin)
  private val AllSeries = List(EuroDollar, TetherDollar, DollarRouble)
  private def fxPlan(target: Currency, pivot: Option[Currency]) =
    TaxFxPlan(
      target,
      pivot,
      5,
      (base, quote) => AllSeries.find(s => s.base == base && s.quote == quote)
    )
  private val EuroSummary =
    AccountTaxSettings(TaxReportProfile.Summary(Eur), fxPlan(Eur, Some(Usd)))
  private val Config = TaxConfig()
  private val RoubleEstimate =
    AccountTaxSettings(TaxReportProfile.ConfiguredEstimate(Config), fxPlan(Rub, None))

  private def op(
    account: AccountId,
    kind: OperationKind,
    amount: BigDecimal,
    date: LocalDate,
    instrument: Option[String] = None,
    quantity: BigDecimal = 0,
    currency: String = "USD",
    price: Option[BigDecimal] = None
  ): AccountOperation = AnalyticsFakes.accountOperation(
    account,
    kind,
    amount,
    date.atStartOfDay(ZoneOffset.UTC).toInstant,
    instrument,
    quantity,
    currency,
    price = price
  )

  private def bar(series: TaxFxSeries, date: LocalDate, close: BigDecimal): Bar =
    Bar(series.ticker, date, close, close, close, close, close, 0, Source.Yahoo)

  private def build(
    ops: List[AccountOperation],
    bars: List[Bar] = Nil,
    settings: Map[AccountId, AccountTaxSettings] = Map(First -> EuroSummary),
    marks: Map[AccountId, List[TransferDisposal]] = Map.empty,
    instruments: List[BrokerInstrument] = List(brokerInstrument(Instrument, Ticker("AAA")))
  ): IO[(AccountTaxService[IO], TaxService[IO])] =
    for {
      operations <- AnalyticsFakes.accountOperationStorage(ops)
      allocations <- TaxFakes.corporateActionAllocationStorage(Map.empty)
      costs <- TaxFakes.transferCostStorage(Map.empty)
      disposals <- TaxFakes.transferDisposalStorage(marks)
      overrides <- TaxFakes.transferLotOverrideStorage(Map.empty)
      stored <- MarketDataFakes.brokerInstrumentStorage(instruments)
      directory <- MarketDataFakes.instrumentDirectory(instruments)
      prices <- MarketDataFakes.priceHistoryStorage()
      _ <- prices.upsertBarsAtOrigin(Origin, bars)
      sources <- MarketDataFakes.marketDataSources()
    } yield (
      AccountTaxService.create[IO](
        operations,
        allocations,
        costs,
        stored,
        sources,
        prices,
        disposals,
        overrides,
        settings
      ),
      TaxServiceImpl.create[IO](
        operations,
        allocations,
        costs,
        directory,
        sources,
        prices,
        Config,
        disposals,
        overrides
      )
    )

  "AccountTaxService" >> {
    "annualReport" >> {
      "matches the legacy estimate with the same eligible closes" >> {
        val ops = List(
          op(First, OperationKind.Buy, -100, Day.minusYears(1), Some(Instrument), 1),
          op(First, OperationKind.Sell, 150, Day, Some(Instrument), -1),
          op(First, OperationKind.Dividend, 10, Day),
          op(First, OperationKind.Tax, -2, Day)
        )
        for {
          services <- build(ops, List(bar(DollarRouble, Day, 90)), Map(First -> RoubleEstimate))
          strict <- services._1.annualReport(First, ReportYear, Cutoff)
          legacy <- services._2.annualReport(First, ReportYear)
        } yield {
          strict.figures(TaxFigure.RealizedGains).amount must_== legacy.realizedGains
          strict.figures(TaxFigure.DividendIncome).amount must_== legacy.dividendIncome
          strict.figures(TaxFigure.TaxesWithheld).amount must_== legacy.taxesWithheld
          strict.estimate must_== TaxEstimate.Available(
            legacy.exemptGains,
            legacy.taxableGains,
            legacy.estimatedTax
          )
        }
      }

      "converts every cost on the effective disposal date" >> {
        val transfer =
          op(First, OperationKind.SecurityOut, 0, LocalDate.of(2024, 12, 31), Some(Instrument), -2)
        val ops = List(
          op(First, OperationKind.Buy, -10, Day.minusYears(2), Some(Instrument), 1),
          op(First, OperationKind.Buy, -10, Day.minusYears(1), Some(Instrument), 1, "USDT"),
          transfer
        )
        val mark = TransferDisposal(transfer.ref, 125, Usd, Some(Day))
        val bars =
          List(bar(EuroDollar, Day, BigDecimal("1.25")), bar(TetherDollar, Day, BigDecimal("0.99")))
        for {
          services <- build(ops, bars, marks = Map(First -> List(mark)))
          report <- services._1.annualReport(First, ReportYear, Cutoff)
        } yield {
          report.figures(TaxFigure.RealizedGains) must_== TaxFigureTotal(BigDecimal("84.08"), 1, 0)
          report.hasActivity must beTrue
          report.fx.map(_.request).toSet must_== Set(
            TaxFxRequest(Usd, Day),
            TaxFxRequest(Usdt, Day)
          )
          report.estimate must_== TaxEstimate.NoPolicy
        }
      }

      "excludes a whole gain when one cost currency has no close" >> {
        val ops = List(
          op(First, OperationKind.Buy, -10, Day.minusYears(2), Some(Instrument), 1),
          op(First, OperationKind.Buy, -10, Day.minusYears(1), Some(Instrument), 1, "USDT"),
          op(First, OperationKind.Sell, 125, Day, Some(Instrument), -2)
        )
        for {
          services <- build(ops, List(bar(EuroDollar, Day, BigDecimal("1.25"))))
          report <- services._1.annualReport(First, ReportYear, Cutoff)
        } yield {
          report.figures(TaxFigure.RealizedGains) must_== TaxFigureTotal(0, 0, 1)
          report.fx.find(_.request.source == Usdt).map(_.rate) must beSome(
            Left(TaxFxFailure.Missing)
          )
          report.estimate must_== TaxEstimate.NoPolicy
        }
      }

      "withholds a configured estimate on missing FX" >> {
        val dividend = op(First, OperationKind.Dividend, 10, Day)
        for {
          services <- build(List(dividend), settings = Map(First -> RoubleEstimate))
          report <- services._1.annualReport(First, ReportYear, Cutoff)
        } yield {
          report.estimate must_== TaxEstimate.Withheld
          report.figures(TaxFigure.DividendIncome).excluded must_== 1
        }
      }

      "withholds a configured estimate for an unpriced reward" >> {
        val reward = op(First, OperationKind.Reward, 0, Day, Some(Instrument), 1, "RUB")
        for {
          services <- build(List(reward), settings = Map(First -> RoubleEstimate))
          report <- services._1.annualReport(First, ReportYear, Cutoff)
        } yield {
          report.estimate must_== TaxEstimate.Withheld
          report.ledgerIssues must contain(TaxLedgerIssue.UnpricedIncome(reward.ref, Day))
          report.fx.forall(_.rate.isRight) must beTrue
        }
      }

      "withholds the estimate when the year has no retained activity" >> {
        for {
          services <- build(Nil, settings = Map(First -> RoubleEstimate))
          report <- services._1.annualReport(First, ReportYear, Cutoff)
        } yield {
          report.hasActivity must beFalse
          report.estimate must_== TaxEstimate.Withheld
        }
      }

      "rejects a ledger whose instrument has no stored classification" >> {
        val buy = op(First, OperationKind.Buy, -10, Day, Some("UNKNOWN"), 1)
        for {
          services <- build(List(buy))
          result <- services._1.annualReport(First, ReportYear, Cutoff).attempt
        } yield result must beLeft(MissingTaxInstrument(buy.instrument.get))
      }

      "rejects a sale changing units without an instrument" >> {
        val sale = op(First, OperationKind.Sell, 100, Day, quantity = -1)
        for {
          services <- build(List(sale))
          result <- services._1.annualReport(First, ReportYear, Cutoff).attempt
        } yield result must beLeft(MissingTaxOperationInstrument(sale.ref))
      }

      "rejects a material sale or fee whose stored instrument type is blank" >> {
        val sale = op(First, OperationKind.Sell, 100, Day, Some(Instrument), -1)
        val fee = op(First, OperationKind.Fee, -2, Day, Some(Instrument))
        val unknown = List(brokerInstrument(Instrument, Ticker("AAA"), instrumentType = " "))
        for {
          saleServices <- build(List(sale), instruments = unknown)
          saleResult <- saleServices._1.annualReport(First, ReportYear, Cutoff).attempt
          feeServices <- build(List(fee), instruments = unknown)
          feeResult <- feeServices._1.annualReport(First, ReportYear, Cutoff).attempt
        } yield {
          saleResult must beLeft(MissingTaxInstrument(sale.instrument.get))
          feeResult must beLeft(MissingTaxInstrument(fee.instrument.get))
        }
      }

      "accepts zero-value keyed operations and unkeyed cash income and fees" >> {
        val ops = List(
          op(First, OperationKind.Fee, 0, Day, Some(Instrument)),
          op(First, OperationKind.Sell, 0, Day, Some(Instrument)),
          op(First, OperationKind.Reward, 10, Day, currency = "EUR"),
          op(First, OperationKind.Fee, -1, Day, currency = "EUR")
        )
        val unknown = List(brokerInstrument(Instrument, Ticker("AAA"), instrumentType = ""))
        for {
          services <- build(ops, instruments = unknown)
          report <- services._1.annualReport(First, ReportYear, Cutoff)
        } yield report.figures(TaxFigure.RewardIncome) must_== TaxFigureTotal(10, 1, 0)
      }

      "withholds the estimate when sold units remain unmatched" >> {
        val sale = op(First, OperationKind.Sell, 100, Day, Some(Instrument), -1, "RUB")
        for {
          services <- build(List(sale), settings = Map(First -> RoubleEstimate))
          report <- services._1.annualReport(First, ReportYear, Cutoff)
        } yield {
          report.estimate must_== TaxEstimate.Withheld
          report.ledgerIssues must contain(TaxLedgerIssue.Unmatched(sale.instrument.get, 1))
          report.fx.forall(_.rate.isRight) must beTrue
        }
      }

      "keeps profiles, history and cut-offs separate across accounts" >> {
        val reportCutoff = Instant.parse("2025-07-01T00:00:00Z")
        val ops = List(
          op(First, OperationKind.Dividend, 10, Day),
          op(Second, OperationKind.Dividend, 20, Day, currency = "RUB"),
          op(First, OperationKind.Dividend, 999, LocalDate.of(2025, 7, 1))
        )
        for {
          services <- build(
            ops,
            List(bar(EuroDollar, Day, BigDecimal("1.25"))),
            Map(First -> EuroSummary, Second -> RoubleEstimate)
          )
          a <- services._1.annualReport(First, ReportYear, reportCutoff)
          b <- services._1.annualReport(Second, ReportYear, reportCutoff)
          again <- services._1.annualReport(First, ReportYear, reportCutoff)
        } yield {
          a.figures(TaxFigure.DividendIncome).amount must_== BigDecimal(8)
          b.figures(TaxFigure.DividendIncome).amount must_== BigDecimal(20)
          a.estimate must_== TaxEstimate.NoPolicy
          b.estimate must beAnInstanceOf[TaxEstimate.Available]
          again must_== a
        }
      }
    }
  }
}
