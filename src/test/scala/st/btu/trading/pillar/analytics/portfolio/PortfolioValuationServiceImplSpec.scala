package st.btu.trading.pillar.analytics.portfolio

import cats.effect.{IO, Ref}
import cats.effect.testing.specs2.CatsEffect
import cats.syntax.foldable.*
import org.specs2.mutable.Specification
import st.btu.trading.pillar.gateways.{MarketDataSource, TinkoffBoards}
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.domain.BrokerInstrumentId.value
import st.btu.trading.pillar.models.market.*
import st.btu.trading.pillar.models.market.Ticker.value
import st.btu.trading.pillar.testkit.{AnalyticsFakes, MarketDataFakes, TaxFakes}
import st.btu.trading.pillar.storages.TransferCostStorage
import st.btu.trading.pillar.tax.TransferCost
import st.btu.trading.pillar.testkit.AnalyticsFakes.accountOperation
import st.btu.trading.pillar.testkit.MarketDataFakes.{brokerInstrument, instrumentKey}

import java.time.{Instant, LocalDate, ZoneOffset, ZonedDateTime}

class PortfolioValuationServiceImplSpec extends Specification with CatsEffect {

  private val BondInstrumentType = "bond"
  private val accountId = AccountId(1)
  private val rub = Currency("RUB")
  private val usd = Currency("USD")
  private val usdRub = Ticker("USDRUB=X")
  private val usdOnMoex = Ticker("USD000UTSTOM")
  private val sfh7 = Ticker("SFH7")
  private val defaultBoard = ClassCode("TQBR")
  private val boards = new TinkoffBoards[IO] {
    def onBoard(code: Option[ClassCode]): MarketDataSource[IO] =
      MarketDataFakes.OriginView(SourceSetting.Tinkoff(Some(code.getOrElse(defaultBoard))))
  }

  private val sfm7 = Ticker("SFM7")
  private val expirationDay = LocalDate.of(2027, 3, 18)

  // A price step of 0.01 worth 0.79 roubles, so a point is worth 79.
  private val pointOf79 =
    FutureTerms(
      Underlying("SBER"),
      expirationDay,
      expirationDay,
      BigDecimal("0.01"),
      BigDecimal("0.79")
    )

  // A step of 10 worth 16.9, so a point is worth 1.69.
  private val pointOf1p69 =
    FutureTerms(
      Underlying("SBER"),
      expirationDay,
      expirationDay,
      BigDecimal(10),
      BigDecimal("16.9")
    )

  // A futures contract as Tinkoff's directory records it, with the terms it was fetched with.
  private def future(
    id: String,
    ticker: Ticker,
    terms: Option[FutureTerms] = Some(pointOf79),
    currency: String = "RUB"
  ): BrokerInstrument =
    brokerInstrument(
      id,
      ticker,
      currency = currency,
      classCode = "SPBFUT",
      instrumentType = "futures",
      futureTerms = terms
    )

  private val contract = future("FUT1", sfh7)

  private def at(date: LocalDate): Instant = date.atStartOfDay(ZoneOffset.UTC).toInstant

  private def deposit(date: LocalDate, amount: BigDecimal, currency: String = "RUB") =
    accountOperation(accountId, OperationKind.Deposit, amount, at(date), currency = currency)

  private def withdrawal(date: LocalDate, amount: BigDecimal, currency: String = "RUB") =
    accountOperation(accountId, OperationKind.Withdrawal, -amount, at(date), currency = currency)

  // `quantity` units of the instrument bought for `cost` in total.
  private def buy(
    date: LocalDate,
    instrument: String,
    quantity: BigDecimal,
    cost: BigDecimal,
    currency: String = "RUB"
  ) =
    accountOperation(
      accountId,
      OperationKind.Buy,
      -cost,
      at(date),
      Some(instrument),
      quantity,
      currency
    )

  // `quantity` units of the instrument sold for `proceeds` in total.
  private def sell(
    date: LocalDate,
    instrument: String,
    quantity: BigDecimal,
    proceeds: BigDecimal
  ) =
    accountOperation(accountId, OperationKind.Sell, proceeds, at(date), Some(instrument), -quantity)

  // A variation margin of `amount`, credited when positive and debited when negative, on the
  // contract unless told otherwise.
  private def margin(
    date: LocalDate,
    amount: BigDecimal,
    currency: String = "RUB",
    instrument: Option[String] = Some("FUT1")
  ) =
    accountOperation(
      accountId,
      OperationKind.VariationMargin,
      amount,
      at(date),
      instrument,
      currency = currency
    )

  // 1000 deposited, in roubles unless told otherwise, and `cost` of them spent on `quantity` units
  // of the instrument, both on `date`.
  private def depositAndBuy(
    date: LocalDate,
    instrument: String,
    quantity: BigDecimal,
    cost: BigDecimal,
    currency: String = "RUB"
  ): List[AccountOperation] =
    List(deposit(date, 1000, currency), buy(date, instrument, quantity, cost, currency))

  // 1000 deposited and 5 units of F1 bought for 100, both executed, beside a buy of 3 more units
  // still pending and a deposit of 500 that was canceled, all on `date`.
  private def executedPendingAndCanceled(date: LocalDate): List[AccountOperation] =
    List(
      deposit(date, 1000),
      buy(date, "F1", quantity = 5, cost = 100),
      accountOperation(
        accountId,
        OperationKind.Buy,
        -90,
        at(date),
        Some("F1"),
        quantity = 3,
        state = OperationState.Pending
      ),
      accountOperation(
        accountId,
        OperationKind.Deposit,
        500,
        at(date),
        state = OperationState.Canceled
      )
    )

  private def bar(
    ticker: Ticker,
    date: LocalDate,
    close: BigDecimal,
    source: Source = Source.Yahoo
  ): Bar = Bar(ticker, date, close, close, close, close, close, 0L, source)

  // The metadata stored for a ticker by the sync, as a Moscow-listed share unless told otherwise,
  // read from Yahoo, the source tickers use here unless a setting says otherwise.
  private def info(
    ticker: Ticker,
    currency: String = "RUB",
    origin: SourceSetting = SourceSetting.Yahoo(None)
  ): InstrumentInfo =
    InstrumentInfo(
      ticker,
      origin,
      None,
      "share",
      Currency(currency),
      "MOEX",
      "Europe/Moscow",
      None,
      ZonedDateTime.now
    )

  private def verifiedFaceValues(
    terms: Vector[TinkoffBondFaceValue]
  ): TinkoffBondFaceValue.Schedule =
    TinkoffBondFaceValue.validateSchedule(terms).fold(error => throw error, identity)

  // `directory` is what the broker knows by instrument id; `instruments` is the metadata stored
  // per ticker; `settings` set individual tickers to a source, the rest use the default, Yahoo.
  private def buildService(
    ops: List[AccountOperation],
    directory: List[BrokerInstrument] = Nil,
    instruments: Map[Ticker, InstrumentInfo] = Map.empty,
    bars: List[Bar] = Nil,
    settings: List[TickerSource] = Nil,
    config: ValuationConfig = ValuationConfig(),
    tinkoffBondFaceValues: TinkoffBondFaceValue.Schedule = TinkoffBondFaceValue.Schedule.empty
  ): IO[PortfolioValuationService[IO]] =
    for {
      opStorage <- AnalyticsFakes.accountOperationStorage(ops)
      instrumentDirectory <- MarketDataFakes.instrumentDirectory(directory)
      instrumentStorage <- MarketDataFakes.instrumentStorage(instruments)
      priceHistory <- MarketDataFakes.priceHistoryStorage(bars)
      _ <- bars.traverse_ { bar =>
        val origin = bar.source match {
          case Source.Yahoo => SourceSetting.Yahoo(None)
          case Source.Tinkoff => SourceSetting.Tinkoff(Some(defaultBoard))
          case Source.Binance => SourceSetting.Binance
        }
        priceHistory.upsertBarsAtOrigin(origin, List(bar))
      }
      sources <- MarketDataFakes.marketDataSources(
        yahoo = Some(MarketDataFakes.symbolViews),
        tinkoff = Some(boards),
        binance = Some(MarketDataFakes.OriginView(SourceSetting.Binance)),
        settings = settings
      )
    } yield PortfolioValuationServiceImpl
      .createWithPrecedingBar[IO](
        opStorage,
        instrumentDirectory,
        instrumentStorage,
        sources,
        priceHistory,
        config,
        tinkoffBondFaceValues
      )

  "PortfolioValuationServiceImpl" >> {
    "snapshot cost basis" >> {
      "uses acquisition-date FX in each snapshot's bond face currency" >> {
        val first = LocalDate.of(2026, 3, 1)
        val second = first.plusDays(1)
        val ticker = Ticker("BOND")
        val rubUsd = Ticker("RUBUSD=X")
        val figi = BrokerInstrumentId("BOND1")
        val key = instrumentKey(figi.value)
        val origin = SourceSetting.Tinkoff(Some(defaultBoard))
        val terms = Vector(
          TinkoffBondFaceValue(figi, usd, BigDecimal(1000), first, first),
          TinkoffBondFaceValue(figi, rub, BigDecimal(1000), second, second)
        )
        val metadata = info(ticker, origin = origin)
          .copy(instrumentType = BondInstrumentType, figi = Some(figi.value))
        for {
          operations <- AnalyticsFakes.accountOperationStorage(
            List(buy(first, figi.value, quantity = 2, cost = 100, currency = "USD"))
          )
          directory <- MarketDataFakes.instrumentDirectory(
            List(brokerInstrument(figi.value, ticker, instrumentType = BondInstrumentType))
          )
          instruments <- MarketDataFakes.instrumentStorage(Map(ticker -> metadata))
          prices <- MarketDataFakes.priceHistoryStorage(
            List(
              bar(usdRub, first, 80),
              bar(usdRub, second, 100),
              bar(rubUsd, first, BigDecimal("0.0125")),
              bar(rubUsd, second, BigDecimal("0.01"))
            )
          )
          _ <- prices.upsertBarsAtOrigin(
            origin,
            List(bar(ticker, first, 60, Source.Tinkoff), bar(ticker, second, 60, Source.Tinkoff))
          )
          sources <- MarketDataFakes.marketDataSources(
            yahoo = Some(MarketDataFakes.symbolViews),
            settings = List(TickerSource(ticker, origin))
          )
          allocations <- TaxFakes.corporateActionAllocationStorage()
          costs <- TaxFakes.transferCostStorage()
          overrides <- TaxFakes.transferLotOverrideStorage()
          disposals <- TaxFakes.transferDisposalStorage()
          loader = MovingWeightedAverageCostBasisLoader
            .create[IO](allocations, costs, overrides, disposals, sources, prices, Map.empty)
          service = PortfolioValuationServiceImpl.createReporting[IO](
            operations,
            directory,
            instruments,
            sources,
            prices,
            ValuationConfig(),
            verifiedFaceValues(terms),
            Some(loader)
          )
          snapshot <- service.positionsWithCostBasis(accountId, first)
          report <- service.reportWithCostBasis(accountId, first, second, Set(first, second))
        } yield {
          snapshot.snapshot.positions.head.currency must beSome(usd)
          snapshot.snapshot.positions.head.price must beSome(BigDecimal(600))
          snapshot.movingWeightedAverageCostBasis.get(key) must beSome(BigDecimal(50))
          report.movingWeightedAverageCostBasis(first).get(key) must beSome(BigDecimal(50))
          report.report.snapshots
            .find(_.date == second)
            .flatMap(_.positions.head.currency) must beSome(rub)
          report.movingWeightedAverageCostBasis(second).get(key) must beSome(BigDecimal(4000))
        }
      }
      "uses the same eligible Yahoo rate for valuation and acquisition cost" >> {
        val day = LocalDate.of(2023, 3, 16)
        val ticker = Ticker("STOCK")
        val id = "STOCK1"
        val rubUsd = Ticker("RUBUSD=X")
        val eligibleRate = BigDecimal("0.013")
        val invalid = bar(rubUsd, day, BigDecimal("0.2")).copy(
          low = BigDecimal("0.012"),
          high = BigDecimal("0.014"),
          adjClose = eligibleRate
        )
        val funded = BigDecimal(1000)
        for {
          operations <- AnalyticsFakes.accountOperationStorage(
            List(deposit(day, funded), buy(day, id, quantity = 2, cost = funded))
          )
          directory <- MarketDataFakes.instrumentDirectory(
            List(brokerInstrument(id, ticker, currency = "USD"))
          )
          instruments <- MarketDataFakes.instrumentStorage()
          prices <- MarketDataFakes.priceHistoryStorage(
            List(
              bar(rubUsd, day.minusDays(2), eligibleRate),
              invalid.copy(date = day.minusDays(1)),
              invalid,
              bar(ticker, day, 9)
            )
          )
          sources <- MarketDataFakes.marketDataSources()
          allocations <- TaxFakes.corporateActionAllocationStorage()
          costs <- TaxFakes.transferCostStorage()
          overrides <- TaxFakes.transferLotOverrideStorage()
          disposals <- TaxFakes.transferDisposalStorage()
          loader = MovingWeightedAverageCostBasisLoader
            .create[IO](allocations, costs, overrides, disposals, sources, prices, Map.empty)
          service = PortfolioValuationServiceImpl.createReporting[IO](
            operations,
            directory,
            instruments,
            sources,
            prices,
            ValuationConfig(baseCurrency = usd),
            loader
          )
          report <- service.reportWithCostBasis(accountId, day, day, Set(day))
        } yield {
          report.report.series.points.head.invested must_== BigDecimal(13)
          report.movingWeightedAverageCostBasis(day).get(instrumentKey(id)) must
            beSome(BigDecimal("6.5"))
        }
      }
      "uses the preceding historical cross rate in the instrument currency without a market price" >> {
        val acquisition = LocalDate.of(2026, 1, 5)
        val ticker = Ticker("AAA")
        val eurUsd = Ticker("EURUSD=X")
        for {
          operations <- AnalyticsFakes.accountOperationStorage(
            List(buy(acquisition, "F1", 2, 100, "EUR"))
          )
          directory <- MarketDataFakes.instrumentDirectory(
            List(brokerInstrument("F1", ticker, currency = "USD"))
          )
          instruments <- MarketDataFakes.instrumentStorage(Map.empty)
          prices <- MarketDataFakes.priceHistoryStorage(
            List(bar(eurUsd, acquisition.minusDays(1), BigDecimal("1.2")))
          )
          sources <- MarketDataFakes.marketDataSources(yahoo = Some(MarketDataFakes.symbolViews))
          allocations <- TaxFakes.corporateActionAllocationStorage()
          costs <- TaxFakes.transferCostStorage()
          overrides <- TaxFakes.transferLotOverrideStorage()
          disposals <- TaxFakes.transferDisposalStorage()
          loader = MovingWeightedAverageCostBasisLoader
            .create[IO](allocations, costs, overrides, disposals, sources, prices, Map.empty)
          service = PortfolioValuationServiceImpl.createReporting[IO](
            operations,
            directory,
            instruments,
            sources,
            prices,
            ValuationConfig(),
            loader
          )
          snapshot <- service.positionsWithCostBasis(accountId, acquisition)
          report <- service.reportWithCostBasis(
            accountId,
            acquisition,
            acquisition,
            Set(acquisition)
          )
        } yield {
          snapshot.snapshot.positions.head.value must beNone
          snapshot.movingWeightedAverageCostBasis.get(instrumentKey("F1")) must beSome(
            BigDecimal(60)
          )
          report.movingWeightedAverageCostBasis(acquisition).get(instrumentKey("F1")) must beSome(
            BigDecimal(60)
          )
        }
      }
      "preserves valuations and reports a failure in optional acquisition data" >> {
        val day = LocalDate.of(2026, 1, 5)
        val ticker = Ticker("AAA")
        val failure = new RuntimeException("cost storage unavailable")
        val failingCosts = new TransferCostStorage[IO] {
          def byAccount(accountId: AccountId): IO[List[TransferCost]] = IO.raiseError(failure)
        }
        for {
          operations <- AnalyticsFakes.accountOperationStorage(List(buy(day, "F1", 2, 100)))
          directory <- MarketDataFakes.instrumentDirectory(List(brokerInstrument("F1", ticker)))
          instruments <- MarketDataFakes.instrumentStorage(Map.empty)
          prices <- MarketDataFakes.priceHistoryStorage(List(bar(ticker, day, 60)))
          sources <- MarketDataFakes.marketDataSources(yahoo = Some(MarketDataFakes.symbolViews))
          allocations <- TaxFakes.corporateActionAllocationStorage()
          overrides <- TaxFakes.transferLotOverrideStorage()
          disposals <- TaxFakes.transferDisposalStorage()
          errors <- Ref.of[IO, List[Throwable]](Nil)
          loader = MovingWeightedAverageCostBasisLoader.create[IO](
            allocations,
            failingCosts,
            overrides,
            disposals,
            sources,
            prices,
            Map.empty,
            Some((_, error) => errors.update(error :: _))
          )
          service = PortfolioValuationServiceImpl.createReporting[IO](
            operations,
            directory,
            instruments,
            sources,
            prices,
            ValuationConfig(),
            loader
          )
          ordinary <- service.positionsAsOf(accountId, day)
          ordinaryReport <- service.report(accountId, day, day, Set(day))
          before <- errors.get
          enriched <- service.positionsWithCostBasis(accountId, day)
          enrichedReport <- service.reportWithCostBasis(accountId, day, day, Set(day))
          after <- errors.get
        } yield {
          before must beEmpty
          enriched.snapshot must_== ordinary
          enrichedReport.report must_== ordinaryReport
          enriched.snapshot.positions.head.quantity must_== BigDecimal(2)
          enriched.movingWeightedAverageCostBasis must beEmpty
          enrichedReport.movingWeightedAverageCostBasis(day) must beEmpty
          after must_== List(failure, failure)
        }
      }
    }
    "Tinkoff bond percentage quotes" >> {
      "leave a mismatched FIGI unpriced while valuing matching metadata" >> {
        val day = LocalDate.of(2026, 3, 1)
        val ticker = Ticker("BOND")
        val figi = BrokerInstrumentId("BOND1")
        val otherFigi = BrokerInstrumentId("OTHER")
        val origin = SourceSetting.Tinkoff(Some(defaultBoard))
        val terms = Vector(TinkoffBondFaceValue(figi, rub, BigDecimal(1000), day, day))
        def snapshot(metadataFigi: BrokerInstrumentId): IO[PositionSnapshot] =
          for {
            service <- buildService(
              List(buy(day, figi.value, quantity = 2, cost = 0)),
              List(brokerInstrument(figi.value, ticker, instrumentType = BondInstrumentType)),
              instruments = Map(
                ticker -> info(ticker, "RUB", origin)
                  .copy(instrumentType = BondInstrumentType, figi = Some(metadataFigi.value))
              ),
              bars = List(bar(ticker, day, 60, Source.Tinkoff)),
              settings = List(TickerSource(ticker, origin)),
              tinkoffBondFaceValues = verifiedFaceValues(terms)
            )
            result <- service.positionsAsOf(accountId, day)
          } yield result
        for {
          mismatched <- snapshot(otherFigi)
          matching <- snapshot(figi)
        } yield {
          mismatched.positions.head.price must beNone
          mismatched.positions.head.value must beNone
          mismatched.unpriced must_== 1
          matching.positions.head.value must beSome(BigDecimal(1200))
          matching.unpriced must_== 0
        }
      }
      "use the face value of each valuation day and its currency in the series and snapshot" >> {
        val first = LocalDate.of(2026, 3, 1)
        val second = first.plusDays(1)
        val bond = Ticker("BOND")
        val figi = BrokerInstrumentId("BOND1")
        val terms = Vector(
          TinkoffBondFaceValue(figi, usd, BigDecimal(1000), first, first),
          TinkoffBondFaceValue(figi, usd, BigDecimal(500), second, second)
        )
        for {
          service <- buildService(
            List(buy(first, figi.value, quantity = 2, cost = 0)),
            List(brokerInstrument(figi.value, bond, instrumentType = BondInstrumentType)),
            bars = List(
              bar(bond, first, 60, Source.Tinkoff),
              bar(bond, second, 66, Source.Tinkoff),
              bar(usdRub, first, 90),
              bar(usdRub, second, 90)
            ),
            settings = List(TickerSource(bond, SourceSetting.Tinkoff(None))),
            tinkoffBondFaceValues = verifiedFaceValues(terms)
          )
          series <- service.dailySeries(accountId, first, second)
          snapshot <- service.positionsAsOf(accountId, second)
        } yield {
          series.points.map(_.value) must_== Vector(BigDecimal(108000), BigDecimal(59400))
          series.unpricedInstruments must beEmpty
          val position = snapshot.positions.head
          position.currency must beSome(usd)
          position.price must beSome(BigDecimal(330))
          position.value must beSome(BigDecimal(59400))
          position.dayReturn must beSome(BigDecimal("0.1"))
          snapshot.dayChange must_== BigDecimal(5400)
        }
      }

      "leave the bond unpriced outside its face-value dates while other quotes remain monetary" >> {
        val first = LocalDate.of(2026, 3, 1)
        val second = first.plusDays(1)
        val bond = Ticker("BOND")
        val stock = Ticker("STOCK")
        val monetaryBond = Ticker("MONEYBOND")
        val figi = BrokerInstrumentId("BOND1")
        val stockId = "STOCK1"
        val monetaryBondId = "BOND2"
        val terms = Vector(TinkoffBondFaceValue(figi, rub, BigDecimal(1000), first, first))
        for {
          service <- buildService(
            List(
              buy(first, figi.value, quantity = 2, cost = 0),
              buy(first, stockId, quantity = 3, cost = 0),
              buy(first, monetaryBondId, quantity = 4, cost = 0)
            ),
            List(
              brokerInstrument(figi.value, bond, instrumentType = BondInstrumentType),
              brokerInstrument(stockId, stock),
              brokerInstrument(monetaryBondId, monetaryBond, instrumentType = BondInstrumentType)
            ),
            bars = List(
              bar(bond, first, 60, Source.Tinkoff),
              bar(stock, first, 10, Source.Tinkoff),
              bar(monetaryBond, first, 20)
            ),
            settings = List(
              TickerSource(bond, SourceSetting.Tinkoff(None)),
              TickerSource(stock, SourceSetting.Tinkoff(None))
            ),
            tinkoffBondFaceValues = verifiedFaceValues(terms)
          )
          series <- service.dailySeries(accountId, first, second)
          snapshot <- service.positionsAsOf(accountId, second)
        } yield {
          series.points.map(_.value) must_== Vector(BigDecimal(1310), BigDecimal(110))
          series.unpricedInstruments must_== Set("BOND")
          val positions =
            snapshot.positions.map(position => position.instrument.id.value -> position).toMap
          positions(figi.value).price must beNone
          positions(figi.value).value must beNone
          positions(stockId).value must beSome(BigDecimal(30))
          positions(monetaryBondId).value must beSome(BigDecimal(80))
          snapshot.unpriced must_== 1
        }
      }

      "use only recent closes from the verified board in the bounded price window" >> {
        val day = LocalDate.of(2026, 3, 1)
        val ticker = Ticker("BOND")
        val figi = BrokerInstrumentId("BOND1")
        val bond = brokerInstrument(figi.value, ticker, instrumentType = BondInstrumentType)
        val origin = SourceSetting.Tinkoff(Some(defaultBoard))
        val otherOrigin = SourceSetting.Tinkoff(Some(ClassCode("TQCB")))
        val faceValues =
          verifiedFaceValues(Vector(TinkoffBondFaceValue(figi, rub, BigDecimal(1000), day, day)))
        val config = ValuationConfig(priceLookback = 1)
        for {
          operations <- AnalyticsFakes.accountOperationStorage(
            List(buy(day, figi.value, quantity = 2, cost = 0))
          )
          directory <- MarketDataFakes.instrumentDirectory(List(bond))
          instruments <- MarketDataFakes.instrumentStorage(
            Map(ticker -> info(ticker, origin = origin).copy(figi = Some(figi.value)))
          )
          prices <- MarketDataFakes.priceHistoryStorage()
          _ <- prices.upsertBarsAtOrigin(
            origin,
            List(bar(ticker, day.minusDays(2), 50, Source.Tinkoff))
          )
          _ <- prices.upsertBarsAtOrigin(otherOrigin, List(bar(ticker, day, 90, Source.Tinkoff)))
          sources <- MarketDataFakes.marketDataSources(
            tinkoff = Some(boards),
            settings = List(TickerSource(ticker, origin))
          )
          service = PortfolioValuationServiceImpl
            .create[IO](operations, directory, instruments, sources, prices, config, faceValues)
          unpriced <- service.dailySeries(accountId, day, day)
          _ <- prices.upsertBarsAtOrigin(
            origin,
            List(bar(ticker, day.minusDays(1), 60, Source.Tinkoff))
          )
          matched <- service.positionsAsOf(accountId, day)
        } yield {
          unpriced.unpricedInstruments must_== Set(ticker.value)
          matched.positions.head.price must beSome(BigDecimal(600))
          matched.total must_== BigDecimal(1200)
        }
      }
    }

    "dailySeries" >> {

      "uses the preceding Yahoo FX close when the latest lies outside its bar range" >> {
        val day = LocalDate.of(2023, 3, 16)
        val previous = day.minusDays(1)
        val rubUsd = Ticker("RUBUSD=X")
        val invalid = bar(rubUsd, day, BigDecimal("0.2"))
          .copy(low = BigDecimal("0.012"), high = BigDecimal("0.014"))
        for {
          service <- buildService(
            List(deposit(day, 1000)),
            bars = List(bar(rubUsd, previous, BigDecimal("0.013")), invalid),
            config = ValuationConfig(baseCurrency = usd)
          )
          series <- service.dailySeries(accountId, day, day)
        } yield {
          series.points.head.value must_== BigDecimal(13)
          series.points.head.invested must_== BigDecimal(13)
          series.points.head.cashFlow must_== BigDecimal(13)
        }
      }

      "keeps a replayed day's value equal to its rolling-window value" >> {
        val start = LocalDate.of(2026, 1, 1)
        val day = start.plusDays(20)
        val ticker = Ticker("AAA")
        val ops = List(deposit(start, 1000), buy(start, "F1", 2, 0, "USD"))
        val bars = List(bar(ticker, start, 50), bar(usdRub, start, 100))
        for {
          service <- buildService(
            ops,
            List(brokerInstrument("F1", ticker, currency = "USD")),
            bars = bars,
            config = ValuationConfig(recomputeDays = Some(10))
          )
          replay <- service.dailySeries(accountId, start, start.plusDays(40))
          rolling <- service.dailySeries(accountId, day.minusDays(10), day.plusDays(10))
        } yield {
          replay.points.find(_.date == day).map(_.value) must beSome(BigDecimal(1000))
          rolling.points.find(_.date == day) must_== replay.points.find(_.date == day)
        }
      }

      "ignores unknown and different origins even when their closes are newer" >> {
        val date = LocalDate.of(2026, 10, 5)
        val ticker = Ticker("AAA")
        val current = SourceSetting.Tinkoff(Some(ClassCode("TQBR")))
        val old = SourceSetting.Tinkoff(Some(ClassCode("TQTF")))
        for {
          ops <- AnalyticsFakes.accountOperationStorage(depositAndBuy(date, "F1", 2, 100))
          directory <- MarketDataFakes.instrumentDirectory(List(brokerInstrument("F1", ticker)))
          metadata <- MarketDataFakes.instrumentStorage(Map(ticker -> info(ticker, "USD", old)))
          history <- MarketDataFakes.priceHistoryStorage(
            List(bar(ticker, date, 90, Source.Tinkoff))
          )
          _ <- history.upsertBarsAtOrigin(
            current,
            List(bar(ticker, date.minusDays(30), 50, Source.Tinkoff))
          )
          _ <- history.upsertBarsAtOrigin(
            old,
            List(bar(ticker, date.minusDays(1), 80, Source.Tinkoff))
          )
          sources <- MarketDataFakes.marketDataSources(
            tinkoff = Some(MarketDataFakes.boardViews),
            settings = List(TickerSource(ticker, current))
          )
          service = PortfolioValuationServiceImpl.createWithPrecedingBar[IO](
            ops,
            directory,
            metadata,
            sources,
            history,
            ValuationConfig()
          )
          snapshot <- service.positionsAsOf(accountId, date)
        } yield {
          snapshot.positions.head.price must beSome(BigDecimal(50))
          snapshot.positions.head.priceDate must beSome(date.minusDays(30))
          snapshot.positions.head.currency must beSome(rub)
          snapshot.positions.head.value must beSome(BigDecimal(100))
        }
      }

      "carries an older close from the configured source across the series" >> {
        val date = LocalDate.of(2026, 10, 5)
        val ticker = Ticker("AAA")
        val old = date.minusDays(30)
        val bars = List(bar(ticker, old, 50, Source.Tinkoff), bar(ticker, date, 90))
        for {
          service <- buildService(
            depositAndBuy(date, "F1", 2, 100),
            List(brokerInstrument("F1", ticker)),
            bars = bars,
            settings = List(TickerSource(ticker, SourceSetting.Tinkoff(None)))
          )
          series <- service.dailySeries(accountId, date, date.plusDays(1))
          snapshot <- service.positionsAsOf(accountId, date.plusDays(1))
        } yield {
          series.points.map(_.value) must_== Vector(BigDecimal(1000), BigDecimal(1000))
          snapshot.positions.head.price must beSome(BigDecimal(50))
          snapshot.positions.head.priceDate must beSome(old)
        }
      }

      "leaves a holding unpriced until its first close" >> {
        val date = LocalDate.of(2026, 10, 5)
        val ticker = Ticker("AAA")
        for {
          service <- buildService(
            depositAndBuy(date, "F1", 2, 100),
            List(brokerInstrument("F1", ticker)),
            bars = List(bar(ticker, date.plusDays(1), 50))
          )
          series <- service.dailySeries(accountId, date, date.plusDays(1))
        } yield series.points.map(_.value) must_== Vector(BigDecimal(900), BigDecimal(1000))
      }

      "tracks cash, positions, invested and cashFlow across a deposit, a buy, a withdrawal and a sell" >> {
        val d0 = LocalDate.of(2026, 1, 1)
        val d1 = d0.plusDays(1)
        val d2 = d0.plusDays(2)
        val d3 = d0.plusDays(3)
        val aaa = Ticker("AAA")

        val ops = List(
          deposit(d0, 1000),
          buy(d1, "F1", quantity = 10, cost = 500),
          withdrawal(d2, 200),
          sell(d3, "F1", quantity = 4, proceeds = 240)
        )
        val bars = List(bar(aaa, d1, 60), bar(aaa, d2, 60), bar(aaa, d3, 60))

        for {
          service <- buildService(
            ops,
            List(brokerInstrument("F1", aaa)),
            Map(aaa -> info(aaa)),
            bars
          )
          series <- service.dailySeries(accountId, d0, d3)
        } yield {
          series.points.map(p => (p.date, p.value, p.invested, p.cashFlow)) must_== Vector(
            (d0, BigDecimal(1000), BigDecimal(1000), BigDecimal(1000)),
            (d1, BigDecimal(1100), BigDecimal(1000), BigDecimal(0)),
            (d2, BigDecimal(900), BigDecimal(800), BigDecimal(-200)),
            (d3, BigDecimal(900), BigDecimal(800), BigDecimal(0))
          )
          series.unpricedInstruments must beEmpty
          series.unmappedInstruments must beEmpty
        }
      }

      "carries the last known close forward across a day with no bar" >> {
        val d0 = LocalDate.of(2026, 2, 1)
        val d1 = d0.plusDays(1)
        val d2 = d0.plusDays(2)
        val bbb = Ticker("BBB")

        val ops = depositAndBuy(d0, "F2", quantity = 5, cost = 100)
        // No bar on d1: its value must reuse d0's close rather than treating BBB as unpriced.
        val bars = List(bar(bbb, d0, 20), bar(bbb, d2, 25))

        for {
          service <- buildService(
            ops,
            List(brokerInstrument("F2", bbb)),
            Map(bbb -> info(bbb)),
            bars
          )
          series <- service.dailySeries(accountId, d0, d2)
        } yield {
          series.points.map(p => (p.date, p.value)) must_== Vector(
            (d0, BigDecimal(1000)),
            (d1, BigDecimal(1000)),
            (d2, BigDecimal(1025))
          )
          series.unpricedInstruments must beEmpty
        }
      }

      "converts a USD position to the base currency using the latest USDRUB=X close" >> {
        val d0 = LocalDate.of(2026, 3, 1)
        val ccc = Ticker("CCC")

        val ops = depositAndBuy(d0, "F3", quantity = 2, cost = 100)
        val bars = List(bar(ccc, d0, 50), bar(usdRub, d0, 90))

        for {
          service <- buildService(
            ops,
            List(brokerInstrument("F3", ccc, currency = "USD")),
            Map(ccc -> info(ccc, currency = "USD")),
            bars
          )
          series <- service.dailySeries(accountId, d0, d0)
        } yield {
          // cash 900 (1000 - 100) + 2 * 50 USD * 90 RUB/USD = 900 + 9000 = 9900
          series.points.map(_.value) must_== Vector(BigDecimal(9900))
          series.unpricedInstruments must beEmpty
        }
      }

      "counts an unmapped instrument and an unpriced mapped one, excluding both from value" >> {
        val d0 = LocalDate.of(2026, 4, 1)
        val ddd = Ticker("DDD")

        val ops = List(
          deposit(d0, 1000),
          buy(d0, "UNMAPPED", quantity = 3, cost = 50),
          buy(d0, "F4", quantity = 7, cost = 70)
        )
        // DDD (F4) is mapped but has no stored bars in either source.

        for {
          service <- buildService(ops, List(brokerInstrument("F4", ddd)), Map(ddd -> info(ddd)))
          series <- service.dailySeries(accountId, d0, d0)
        } yield {
          series.points.map(_.value) must_== Vector(BigDecimal(880))
          series.unmappedInstruments must_== Set(instrumentKey("UNMAPPED"))
          series.unpricedInstruments must_== Set("DDD")
        }
      }

      "operations that count" >> {

        val d0 = LocalDate.of(2026, 9, 7)
        val aaa = Ticker("AAA")

        "includes executed operations only" >> {
          for {
            service <- buildService(
              executedPendingAndCanceled(d0),
              List(brokerInstrument("F1", aaa)),
              bars = List(bar(aaa, d0, 20))
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield
          // cash 900 + 5 * 20, with neither the pending buy nor the canceled deposit
          series.points.map(p => (p.value, p.invested)) must_==
            Vector((BigDecimal(1000), BigDecimal(1000)))
        }

        "keeps income, fees and taxes in cash without counting them as invested" >> {
          val ops = List(
            deposit(d0, 1000),
            accountOperation(accountId, OperationKind.Dividend, 50, at(d0), Some("F1")),
            accountOperation(accountId, OperationKind.Fee, -4, at(d0), Some("F1")),
            accountOperation(accountId, OperationKind.Tax, -6, at(d0), Some("F1"))
          )
          for {
            service <- buildService(ops)
            series <- service.dailySeries(accountId, d0, d0)
          } yield {
            series.points.map(p => (p.value, p.invested, p.cashFlow)) must_==
              Vector((BigDecimal(1040), BigDecimal(1000), BigDecimal(1000)))
            // F1 only paid and cost money, so no position of it is held to find a ticker for.
            series.unmappedInstruments must beEmpty
          }
        }

        "counts REPO income in value without increasing invested cash" >> {
          val d1 = d0.plusDays(1)
          val ops = List(
            deposit(d0, 1000),
            accountOperation(accountId, OperationKind.RepoIncome, 25, at(d1))
          )
          for {
            service <- buildService(ops)
            series <- service.dailySeries(accountId, d0, d1)
          } yield series.points.map(p => (p.date, p.value, p.invested, p.cashFlow)) must_== Vector(
            (d0, BigDecimal(1000), BigDecimal(1000), BigDecimal(1000)),
            (d1, BigDecimal(1025), BigDecimal(1000), BigDecimal(0))
          )
        }

        "keeps the legs of a currency exchange in the cash of each currency, without counting them as invested" >> {
          val ops = List(
            deposit(d0, 1000),
            // 900 roubles exchanged for 10 dollars, which close the day at 100 roubles: at a close
            // other than the exchange's own rate, the legs no longer cancel out in roubles.
            accountOperation(accountId, OperationKind.Exchange, -900, at(d0)),
            accountOperation(accountId, OperationKind.Exchange, 10, at(d0), currency = "USD")
          )
          for {
            service <- buildService(ops, bars = List(bar(usdRub, d0, 100)))
            series <- service.dailySeries(accountId, d0, d0)
          } yield
          // 100 roubles and 10 dollars at 100; invested and the day's flow are the deposit alone.
          series.points.map(p => (p.value, p.invested, p.cashFlow)) must_==
            Vector((BigDecimal(1100), BigDecimal(1000), BigDecimal(1000)))
        }

        "moves the units of a conversion and keeps its cash in the account, without counting it as invested" >> {
          val d1 = d0.plusDays(1)
          val bbb = Ticker("BBB")
          val ops = List(
            deposit(d0, 1000),
            accountOperation(accountId, OperationKind.Buy, -400, at(d0), Some("F1"), quantity = 10),
            // 10 units of F1 are exchanged for 5 of F2 and 100 in cash.
            accountOperation(
              accountId,
              OperationKind.Conversion,
              100,
              at(d1),
              Some("F1"),
              quantity = -10
            ),
            accountOperation(
              accountId,
              OperationKind.Conversion,
              0,
              at(d1),
              Some("F2"),
              quantity = 5
            )
          )
          for {
            service <- buildService(
              ops,
              List(brokerInstrument("F1", aaa), brokerInstrument("F2", bbb)),
              bars = List(bar(aaa, d0, 40), bar(bbb, d1, 20))
            )
            series <- service.dailySeries(accountId, d0, d1)
          } yield series.points.map(p => (p.date, p.value, p.invested, p.cashFlow)) must_== Vector(
            (d0, BigDecimal(1000), BigDecimal(1000), BigDecimal(1000)), // 600 in cash and 10 * 40
            (d1, BigDecimal(800), BigDecimal(1000), BigDecimal(0)) // 700 in cash and 5 * 20
          )
        }

        "counts the units and the cash of a reward in the value, without counting them as invested" >> {
          val d1 = d0.plusDays(1)
          val ops = List(
            deposit(d0, 1000),
            // 5 units of F1 received as a reward, and 30 in cash as another
            accountOperation(
              accountId,
              OperationKind.Reward,
              0,
              at(d1),
              Some("F1"),
              quantity = 5,
              price = Some(10)
            ),
            accountOperation(accountId, OperationKind.Reward, 30, at(d1))
          )
          for {
            service <- buildService(
              ops,
              List(brokerInstrument("F1", aaa)),
              bars = List(bar(aaa, d1, 12))
            )
            series <- service.dailySeries(accountId, d0, d1)
          } yield series.points.map(p => (p.date, p.value, p.invested, p.cashFlow)) must_== Vector(
            (d0, BigDecimal(1000), BigDecimal(1000), BigDecimal(1000)),
            (d1, BigDecimal(1090), BigDecimal(1000), BigDecimal(0)) // 1030 in cash and 5 * 12
          )
        }
      }

      "instrument mapping" >> {

        "prices a holding known only to the directory, using the ticker it maps to" >> {
          val d0 = LocalDate.of(2026, 9, 1)
          val aapl = Ticker("AAPL")
          val ops = depositAndBuy(d0, "F5", quantity = 2, cost = 100)
          for {
            // No metadata is stored for AAPL, and it is set to Yahoo explicitly.
            service <- buildService(
              ops,
              directory = List(brokerInstrument("F5", aapl)),
              bars = List(bar(aapl, d0, 60)),
              settings = List(TickerSource(aapl, SourceSetting.Yahoo(None)))
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield {
            // cash 900 (1000 - 100) + 2 * 60
            series.points.map(_.value) must_== Vector(BigDecimal(1020))
            series.unmappedInstruments must beEmpty
            series.unpricedInstruments must beEmpty
          }
        }
      }

      "price source" >> {

        val d0 = LocalDate.of(2026, 9, 2)
        val sber = Ticker("SBER")

        "reads a ticker set to Tinkoff from its Tinkoff bars even when Yahoo also has bars" >> {
          val bars = List(bar(sber, d0, 50, Source.Tinkoff), bar(sber, d0, 999, Source.Yahoo))
          for {
            service <- buildService(
              depositAndBuy(d0, "F6", quantity = 3, cost = 150),
              directory = List(brokerInstrument("F6", sber)),
              bars = bars,
              settings = List(TickerSource(sber, SourceSetting.Tinkoff(None)))
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield series.points.map(_.value) must_== Vector(BigDecimal(1000)) // 850 + 3 * 50
        }

        "reads a ticker on the default source from its Yahoo bars even when Tinkoff also has bars" >> {
          val bars = List(bar(sber, d0, 10, Source.Yahoo), bar(sber, d0, 777, Source.Tinkoff))
          for {
            service <- buildService(
              depositAndBuy(d0, "F6", quantity = 4, cost = 40),
              directory = List(brokerInstrument("F6", sber)),
              bars = bars
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield series.points.map(_.value) must_== Vector(BigDecimal(1000)) // 960 + 4 * 10
        }

        "leaves a ticker unpriced instead of using the other source's bars" >> {
          for {
            service <- buildService(
              depositAndBuy(d0, "F6", quantity = 3, cost = 150),
              directory = List(brokerInstrument("F6", sber)),
              bars = List(bar(sber, d0, 999, Source.Yahoo)),
              settings = List(TickerSource(sber, SourceSetting.Tinkoff(None)))
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield {
            series.points.map(_.value) must_== Vector(BigDecimal(850))
            series.unpricedInstruments must_== Set("SBER")
          }
        }
      }

      "price currency" >> {

        val d0 = LocalDate.of(2026, 9, 3)
        val ddd = Ticker("DDD")
        val ops = depositAndBuy(d0, "F7", quantity = 2, cost = 100)
        val bars = List(bar(ddd, d0, 50), bar(usdRub, d0, 90))

        "takes it from the metadata stored for the ticker rather than from the broker" >> {
          for {
            service <- buildService(
              ops,
              directory = List(brokerInstrument("F7", ddd, currency = "RUB")),
              instruments = Map(ddd -> info(ddd, currency = "USD")),
              bars = bars
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield series.points.map(_.value) must_== Vector(BigDecimal(9900)) // 900 + 2 * 50 * 90
        }

        "falls back to the broker's currency when no metadata is stored" >> {
          for {
            service <- buildService(
              ops,
              directory = List(brokerInstrument("F7", ddd, currency = "USD")),
              bars = bars
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield series.points.map(_.value) must_== Vector(BigDecimal(9900)) // 900 + 2 * 50 * 90
        }

        "ignores metadata read from another source than the ticker's, taking the broker's currency" >> {
          // DDD is set to Tinkoff, but the metadata stored for it was read from Yahoo, in roubles;
          // the broker prices it in dollars.
          val bars = List(bar(ddd, d0, 50, Source.Tinkoff), bar(usdRub, d0, 90))
          for {
            service <- buildService(
              ops,
              directory = List(brokerInstrument("F7", ddd, currency = "USD")),
              instruments =
                Map(ddd -> info(ddd, currency = "RUB", origin = SourceSetting.Yahoo(None))),
              bars = bars,
              settings = List(TickerSource(ddd, SourceSetting.Tinkoff(None)))
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield
          // In dollars: 900 + 2 * 50 * 90. The metadata's roubles would give 900 + 2 * 50 = 1000.
          series.points.map(_.value) must_== Vector(BigDecimal(9900))
        }
      }

      "exchange rates" >> {

        val d0 = LocalDate.of(2026, 9, 4)
        val ddd = Ticker("DDD")
        val ops = depositAndBuy(d0, "F7", quantity = 2, cost = 100)
        val directory = List(brokerInstrument("F7", ddd, currency = "USD"))

        "converts through the ticker named for the currency, read from that ticker's own source" >> {
          val bars = List(
            bar(ddd, d0, 50),
            bar(usdOnMoex, d0, 95, Source.Tinkoff),
            // The same ticker on the other source and the conventional pair must both be ignored.
            bar(usdOnMoex, d0, 1, Source.Yahoo),
            bar(usdRub, d0, 90)
          )
          for {
            service <- buildService(
              ops,
              directory,
              bars = bars,
              settings =
                List(TickerSource(usdOnMoex, SourceSetting.Tinkoff(Some(ClassCode("CETS"))))),
              config = ValuationConfig(fxTickers = Map(usd -> usdOnMoex))
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield {
            series.points.map(_.value) must_== Vector(BigDecimal(10400)) // 900 + 2 * 50 * 95
            series.unpricedInstruments must beEmpty
          }
        }

        "converts through the conventional pair, on the default source, when no ticker is named" >> {
          val bars = List(
            bar(ddd, d0, 50),
            bar(usdRub, d0, 90, Source.Yahoo),
            bar(usdRub, d0, 5, Source.Tinkoff)
          )
          for {
            service <- buildService(ops, directory, bars = bars)
            series <- service.dailySeries(accountId, d0, d0)
          } yield series.points.map(_.value) must_== Vector(BigDecimal(9900)) // 900 + 2 * 50 * 90
        }

        "leaves a currency unpriced when its rate ticker has no bars on its own source" >> {
          val bars = List(bar(ddd, d0, 50), bar(usdOnMoex, d0, 95, Source.Yahoo))
          for {
            service <- buildService(
              ops,
              directory,
              bars = bars,
              settings = List(TickerSource(usdOnMoex, SourceSetting.Tinkoff(None))),
              config = ValuationConfig(fxTickers = Map(usd -> usdOnMoex))
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield {
            series.points.map(_.value) must_== Vector(BigDecimal(900))
            series.unpricedInstruments must_== Set("DDD")
          }
        }
      }

      "currencies" >> {

        val d0 = LocalDate.of(2026, 9, 6)
        val ddd = Ticker("DDD")

        "needs no exchange rate for cash in the configured base currency" >> {
          val ops = List(deposit(d0, 1000, currency = "USD"))
          for {
            service <- buildService(ops, config = ValuationConfig(baseCurrency = usd))
            series <- service.dailySeries(accountId, d0, d0)
          } yield {
            series.points.map(_.value) must_== Vector(BigDecimal(1000))
            series.unpricedInstruments must beEmpty
          }
        }

        "reports the configured base currency on the series and the snapshot" >> {
          val ops = List(deposit(d0, 1000, currency = "USD"))
          for {
            service <- buildService(ops, config = ValuationConfig(baseCurrency = usd))
            series <- service.dailySeries(accountId, d0, d0)
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield {
            series.currency must_== usd
            snapshot.currency must_== usd
          }
        }

        "builds the conventional rate ticker from the configured base currency" >> {
          // Two euro shares at 50 euro, cash in dollars: 900 + 2 * 50 * 1.25 = 1025.
          val ops = depositAndBuy(d0, "F7", quantity = 2, cost = 100, currency = "USD")
          val bars = List(bar(ddd, d0, 50), bar(Ticker("EURUSD=X"), d0, BigDecimal("1.25")))
          for {
            service <- buildService(
              ops,
              List(brokerInstrument("F7", ddd, currency = "EUR")),
              bars = bars,
              config = ValuationConfig(baseCurrency = usd)
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield series.points.map(_.value) must_== Vector(BigDecimal(1025))
        }

        "keeps a minor-unit code such as GBp apart from GBP, leaving the position unpriced" >> {
          val vod = Ticker("VOD")
          val ops = depositAndBuy(d0, "F9", quantity = 2, cost = 100)
          // VOD's metadata is in pence; the bars of the rate of pounds must not be used for it.
          val bars = List(bar(vod, d0, 50), bar(Ticker("GBPRUB=X"), d0, 120))
          for {
            service <- buildService(
              ops,
              List(brokerInstrument("F9", vod)),
              Map(vod -> info(vod, currency = "GBp")),
              bars
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield {
            // Only the 900 of cash counts; as pounds the 2 shares would add 2 * 50 * 120 = 12000.
            series.points.map(_.value) must_== Vector(BigDecimal(900))
            series.unpricedInstruments must_== Set("VOD")
          }
        }

        "converts foreign-currency cash, invested amount and cash flow at the rate of a position" >> {
          val ops = List(
            deposit(d0, 100, currency = "USD"),
            buy(d0, "F7", quantity = 2, cost = 20, currency = "USD")
          )
          val bars = List(bar(ddd, d0, 10), bar(usdRub, d0, 90))
          for {
            service <- buildService(
              ops,
              List(brokerInstrument("F7", ddd, currency = "USD")),
              Map(ddd -> info(ddd, currency = "USD")),
              bars
            )
            series <- service.dailySeries(accountId, d0, d0)
          } yield {
            // cash 80 USD + 2 * 10 USD = 100 USD = 9000 RUB, deposited as 100 USD = 9000 RUB
            series.points.map(p => (p.value, p.invested, p.cashFlow)) must_==
              Vector((BigDecimal(9000), BigDecimal(9000), BigDecimal(9000)))
            series.unpricedInstruments must beEmpty
          }
        }
      }

      "futures" >> {

        val d0 = LocalDate.of(2026, 11, 2)
        val d1 = d0.plusDays(1)
        val d2 = d0.plusDays(2)
        // Two contracts bought at no cash for their price, with a fee of 10, and a margin of 1500
        // credited and one of 400 debited on the next days.
        val ops = List(
          deposit(d0, 100000),
          buy(d0, "FUT1", quantity = 2, cost = 0),
          accountOperation(accountId, OperationKind.Fee, -10, at(d0), Some("FUT1")),
          margin(d1, 1500),
          margin(d2, -400)
        )

        "values the account at its cash while contracts are open, whatever their quotation" >> {
          val bars = List(bar(sfh7, d0, 95000), bar(sfh7, d1, 96000), bar(sfh7, d2, 95500))
          for {
            service <- buildService(ops, List(contract), bars = bars)
            series <- service.dailySeries(accountId, d0, d2)
          } yield {
            // 100000 less the fee, then the margin as it is credited and debited
            series.points.map(p => (p.date, p.value)) must_== Vector(
              (d0, BigDecimal(99990)),
              (d1, BigDecimal(101490)),
              (d2, BigDecimal(101090))
            )
            series.unpricedInstruments must beEmpty
            series.unmappedInstruments must beEmpty
          }
        }

        "counts the variation margin as a return, not as invested" >> {
          for {
            service <- buildService(ops, List(contract))
            series <- service.dailySeries(accountId, d0, d2)
          } yield series.points.map(p => (p.invested, p.cashFlow)) must_== Vector(
            (BigDecimal(100000), BigDecimal(100000)),
            (BigDecimal(100000), BigDecimal(0)),
            (BigDecimal(100000), BigDecimal(0))
          )
        }

        "does not report a contract with no bars as unpriced" >> {
          for {
            service <- buildService(ops, List(contract))
            series <- service.dailySeries(accountId, d0, d2)
          } yield {
            series.points.map(_.value) must_==
              Vector(BigDecimal(99990), BigDecimal(101490), BigDecimal(101090))
            series.unpricedInstruments must beEmpty
          }
        }
      }
    }

    "positionsAsOf" >> {

      "prices every position, with cash/position weights summing to 1 of the total" >> {
        val d0 = LocalDate.of(2026, 5, 1)
        val aaa = Ticker("AAA")
        val bbb = Ticker("BBB")

        val ops = List(
          deposit(d0, 1000),
          buy(d0, "F1", quantity = 10, cost = 500),
          buy(d0, "F2", quantity = 3, cost = 300)
        )
        val bars = List(bar(aaa, d0, 50), bar(bbb, d0, 100))
        val directory = List(brokerInstrument("F1", aaa), brokerInstrument("F2", bbb))
        val instruments = Map(aaa -> info(aaa), bbb -> info(bbb))

        for {
          service <- buildService(ops, directory, instruments, bars)
          snapshot <- service.positionsAsOf(accountId, d0)
        } yield {
          snapshot.date must_== d0
          snapshot.currency must_== rub
          snapshot.cash must_== BigDecimal(200)
          snapshot.total must_== BigDecimal(1000)
          snapshot.unpriced must_== 0

          val byTicker = snapshot.positions.map(p => p.ticker.map(_.value).get -> p).toMap
          byTicker("AAA").instrument must_== instrumentKey("F1")
          byTicker("AAA").quantity must_== BigDecimal(10)
          byTicker("AAA").price must beSome(BigDecimal(50))
          byTicker("AAA").value must beSome(BigDecimal(500))
          byTicker("AAA").weight must beSome(BigDecimal(0.5))
          byTicker("AAA").instrumentType must beSome("share")
          byTicker("AAA").currency must beSome(rub)
          byTicker("AAA").exchange must beSome("MOEX")
          byTicker("BBB").value must beSome(BigDecimal(300))
          byTicker("BBB").weight must beSome(BigDecimal(0.3))

          val weightSum = snapshot.positions.flatMap(_.weight).sum + snapshot.cash / snapshot.total
          weightSum must_== BigDecimal(1)
        }
      }

      "counts executed operations only" >> {
        val d0 = LocalDate.of(2026, 5, 4)
        val aaa = Ticker("AAA")
        for {
          service <- buildService(
            executedPendingAndCanceled(d0),
            List(brokerInstrument("F1", aaa)),
            bars = List(bar(aaa, d0, 20))
          )
          snapshot <- service.positionsAsOf(accountId, d0)
        } yield {
          // The 5 units bought, not the 3 still pending, and cash of 1000 - 100 without the
          // canceled deposit.
          snapshot.positions.map(_.quantity) must_== Vector(BigDecimal(5))
          snapshot.cash must_== BigDecimal(900)
        }
      }

      "lists the positions ordered by instrument" >> {
        val d0 = LocalDate.of(2026, 5, 2)
        val aaa = Ticker("AAA")
        val bbb = Ticker("BBB")
        // Bought in the opposite order, and under ids that sort as text, not as numbers.
        val ops = List(
          deposit(d0, 1000),
          buy(d0, "B2", quantity = 1, cost = 100),
          buy(d0, "B10", quantity = 1, cost = 100)
        )
        for {
          service <- buildService(
            ops,
            List(brokerInstrument("B2", aaa), brokerInstrument("B10", bbb)),
            bars = List(bar(aaa, d0, 100), bar(bbb, d0, 100))
          )
          snapshot <- service.positionsAsOf(accountId, d0)
        } yield snapshot.positions.map(_.instrument.id.value) must_== Vector("B10", "B2")
      }

      "values a fractional quantity" >> {
        val d0 = LocalDate.of(2026, 5, 3)
        val aaa = Ticker("AAA")
        // Half a unit bought for 400, so at 800; it closes at 900.
        val ops = List(deposit(d0, 1000), buy(d0, "F1", quantity = BigDecimal("0.5"), cost = 400))
        for {
          service <- buildService(
            ops,
            List(brokerInstrument("F1", aaa)),
            bars = List(bar(aaa, d0, 900))
          )
          snapshot <- service.positionsAsOf(accountId, d0)
        } yield {
          snapshot.positions.map(p => (p.quantity, p.value)) must_==
            Vector((BigDecimal("0.5"), Some(BigDecimal(450))))
          snapshot.cash must_== BigDecimal(600)
          snapshot.total must_== BigDecimal(1050)
        }
      }

      "treats a transfer of securities in as growing the position and a transfer out as shrinking it" >> {
        val d0 = LocalDate.of(2026, 7, 1)
        val aaa = Ticker("AAA")

        val ops = List(
          accountOperation(
            accountId,
            OperationKind.SecurityIn,
            0,
            at(d0),
            Some("F1"),
            quantity = 5
          ),
          accountOperation(
            accountId,
            OperationKind.SecurityOut,
            0,
            at(d0),
            Some("F1"),
            quantity = -2
          )
        )
        val bars = List(bar(aaa, d0, 20))

        for {
          service <- buildService(
            ops,
            List(brokerInstrument("F1", aaa)),
            Map(aaa -> info(aaa)),
            bars
          )
          snapshot <- service.positionsAsOf(accountId, d0)
        } yield {
          snapshot.positions must haveSize(1)
          val position = snapshot.positions.head
          position.quantity must_== BigDecimal(3)
          position.value must beSome(BigDecimal(60)) // 3 * 20
          snapshot.cash must_== BigDecimal(0)
          snapshot.total must_== BigDecimal(60)
        }
      }

      "converts a USD position's value to the base currency while leaving price in its own currency" >> {
        val d0 = LocalDate.of(2026, 6, 1)
        val ccc = Ticker("CCC")

        val ops = depositAndBuy(d0, "F3", quantity = 2, cost = 100)
        val bars = List(bar(ccc, d0, 50), bar(usdRub, d0, 90))

        for {
          service <- buildService(
            ops,
            List(brokerInstrument("F3", ccc, currency = "USD")),
            Map(ccc -> info(ccc, currency = "USD")),
            bars
          )
          snapshot <- service.positionsAsOf(accountId, d0)
        } yield {
          val position = snapshot.positions.head
          position.currency must beSome(usd)
          position.price must beSome(BigDecimal(50)) // native currency, unconverted
          position.value must beSome(BigDecimal(9000)) // 2 * 50 USD * 90 RUB/USD
          snapshot.cash must_== BigDecimal(900)
          snapshot.total must_== BigDecimal(9900)
        }
      }

      "lists an unmapped and a mapped-but-unpriced position with no value, weight or price" >> {
        val d0 = LocalDate.of(2026, 7, 1)
        val ddd = Ticker("DDD")

        val ops = List(
          deposit(d0, 1000),
          buy(d0, "UNMAPPED", quantity = 3, cost = 50),
          buy(d0, "F4", quantity = 7, cost = 70)
        )

        for {
          service <- buildService(ops, List(brokerInstrument("F4", ddd)), Map(ddd -> info(ddd)))
          snapshot <- service.positionsAsOf(accountId, d0)
        } yield {
          snapshot.total must_== BigDecimal(880)
          snapshot.unpriced must_== 2

          val byId = snapshot.positions.map(p => p.instrument.id.value -> p).toMap
          byId.keySet must_== Set("UNMAPPED", "F4")

          val unmapped = byId("UNMAPPED")
          unmapped.instrument must_== instrumentKey("UNMAPPED")
          unmapped.ticker must beNone
          unmapped.instrumentType must beNone
          unmapped.currency must beNone
          unmapped.exchange must beNone
          unmapped.quantity must_== BigDecimal(3)
          unmapped.price must beNone
          unmapped.value must beNone
          unmapped.weight must beNone

          val mapped = byId("F4")
          mapped.ticker must beSome(ddd)
          mapped.quantity must_== BigDecimal(7)
          mapped.price must beNone
          mapped.value must beNone
          mapped.weight must beNone
        }
      }

      "excludes a fully closed position (net quantity 0) from the snapshot" >> {
        val d0 = LocalDate.of(2026, 8, 1)
        val aaa = Ticker("AAA")

        val ops = List(
          deposit(d0, 1000),
          buy(d0, "F1", quantity = 10, cost = 500),
          sell(d0, "F1", quantity = 10, proceeds = 550)
        )
        val bars = List(bar(aaa, d0, 55))

        for {
          service <- buildService(
            ops,
            List(brokerInstrument("F1", aaa)),
            Map(aaa -> info(aaa)),
            bars
          )
          snapshot <- service.positionsAsOf(accountId, d0)
        } yield {
          snapshot.positions must beEmpty
          snapshot.cash must_== BigDecimal(1050)
          snapshot.total must_== BigDecimal(1050)
          snapshot.unpriced must_== 0
        }
      }

      "describes a holding with no stored metadata from the broker's record" >> {
        val d0 = LocalDate.of(2026, 9, 5)
        val aapl = Ticker("AAPL")
        val ops = depositAndBuy(d0, "F8", quantity = 2, cost = 100)
        for {
          service <- buildService(
            ops,
            directory = List(brokerInstrument("F8", aapl)),
            bars = List(bar(aapl, d0, 60))
          )
          snapshot <- service.positionsAsOf(accountId, d0)
        } yield {
          val position = snapshot.positions.head
          position.ticker must beSome(aapl)
          position.name must beSome("AAPL")
          position.instrumentType must beSome("share")
          position.currency must beSome(rub)
          position.exchange must beNone
          position.value must beSome(BigDecimal(120))
        }
      }

      "futures" >> {

        val d0 = LocalDate.of(2026, 11, 3)
        val d1 = d0.minusDays(1)
        val aaa = Ticker("AAA")
        val ccc = Ticker("CCC")
        val directory =
          List(brokerInstrument("F1", aaa), contract, brokerInstrument("F3", ccc, currency = "USD"))
        // Two contracts at no cash for their price; 10 shares for 5000, quoted at 500; and a share
        // quoted in dollars, for which no rate is stored.
        val ops = List(
          deposit(d0, 100000),
          buy(d0, "FUT1", quantity = 2, cost = 0),
          buy(d0, "F1", quantity = 10, cost = 5000),
          accountOperation(
            accountId,
            OperationKind.SecurityIn,
            0,
            at(d0),
            Some("F3"),
            quantity = 1,
            currency = "USD"
          )
        )
        val shareBars = List(bar(aaa, d0, 500), bar(ccc, d0, 20))
        val contractBars = List(bar(sfh7, d1, 90000), bar(sfh7, d0, 99000))

        def snapshotWith(bars: List[Bar]): IO[PositionSnapshot] =
          for {
            service <- buildService(ops, directory, Map(aaa -> info(aaa)), bars)
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield snapshot

        def contractIn(snapshot: PositionSnapshot): PositionValue =
          snapshot.positions.find(_.instrument == instrumentKey("FUT1")).get

        "values contracts at zero with a weight of zero, whatever their quotation" >> {
          snapshotWith(shareBars ++ contractBars).map { snapshot =>
            contractIn(snapshot).value must beSome(BigDecimal(0))
            contractIn(snapshot).weight must beSome(BigDecimal(0))
            // 95000 in cash and the shares at 5000; the contracts add nothing
            snapshot.total must_== BigDecimal(100000)
          }
        }

        "values contracts at zero with a weight of zero when no close is stored for them" >> {
          snapshotWith(shareBars).map { snapshot =>
            contractIn(snapshot).value must beSome(BigDecimal(0))
            contractIn(snapshot).weight must beSome(BigDecimal(0))
          }
        }

        "keeps the contracts, their last close and their day return" >> {
          snapshotWith(shareBars ++ contractBars).map { snapshot =>
            val position = contractIn(snapshot)
            position.quantity must_== BigDecimal(2)
            position.price must beSome(BigDecimal(99000))
            position.dayReturn must beSome(BigDecimal("0.1")) // 99000 / 90000 - 1
          }
        }

        "leaves contracts out of the unpriced count, which a share with no rate is in" >> {
          snapshotWith(shareBars).map { snapshot =>
            snapshot.unpriced must_== 1
            snapshot.positions.filter(_.value.isEmpty).map(_.instrument.id.value) must_==
              Vector("F3")
          }
        }

        "gives the allocation no entry for contracts" >> {
          snapshotWith(shareBars ++ contractBars).map { snapshot =>
            val allocation = Allocation.of(snapshot)

            // 5000 of 100000 is in shares; the contracts have no exchange metadata either, which
            // would otherwise key them under unknown.
            allocation.byInstrumentType must_== Map("share" -> BigDecimal("0.05"))
            allocation.byCurrency must_== Map("RUB" -> BigDecimal("0.05"))
            allocation.byExchange must_== Map("MOEX" -> BigDecimal("0.05"))
          }
        }
      }

      "source" >> {

        val d0 = LocalDate.of(2026, 10, 6)
        val aaa = Ticker("AAA")
        val sber = Ticker("SBER")

        "is the source the ticker is configured to use" >> {
          val ops = depositAndBuy(d0, "F1", quantity = 1, cost = 50) ++
            depositAndBuy(d0, "F2", quantity = 1, cost = 100)
          val bars = List(bar(aaa, d0, 50), bar(sber, d0, 100, Source.Tinkoff))
          for {
            service <- buildService(
              ops,
              directory = List(brokerInstrument("F1", aaa), brokerInstrument("F2", sber)),
              bars = bars,
              settings = List(TickerSource(sber, SourceSetting.Tinkoff(None)))
            )
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield snapshot.positions.map(p => p.instrument.id.value -> p.source) must_== Vector(
            "F1" -> Some(Source.Yahoo),
            "F2" -> Some(Source.Tinkoff)
          )
        }

        "is absent for an unmapped instrument" >> {
          for {
            service <- buildService(depositAndBuy(d0, "UNMAPPED", quantity = 1, cost = 50))
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield snapshot.positions.map(_.source) must_== Vector(None)
        }
      }

      "day return" >> {

        val d0 = LocalDate.of(2026, 10, 5)
        val aaa = Ticker("AAA")
        val ops = depositAndBuy(d0, "F1", quantity = 10, cost = 500)

        "is absent when the previous close is before the price window" >> {
          val bars = List(bar(aaa, d0.minusDays(30), 50), bar(aaa, d0, 55))
          for {
            service <- buildService(ops, List(brokerInstrument("F1", aaa)), bars = bars)
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield {
            snapshot.positions.head.dayReturn must beNone
            snapshot.dayChange must_== BigDecimal(0)
          }
        }

        "is the last close over the close of the bar before it, minus 1" >> {
          // d0 is a Monday, so the bar before it is the one of the Friday, three days earlier.
          val bars = List(bar(aaa, d0.minusDays(3), 50), bar(aaa, d0, 55))
          for {
            service <- buildService(ops, List(brokerInstrument("F1", aaa)), bars = bars)
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield snapshot.positions.map(_.dayReturn) must_==
            Vector(Some(BigDecimal("0.1"))) // 55 / 50 - 1
        }

        "is absent with a single close" >> {
          for {
            service <- buildService(
              ops,
              List(brokerInstrument("F1", aaa)),
              bars = List(bar(aaa, d0, 55))
            )
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield {
            val position = snapshot.positions.head
            position.price must beSome(BigDecimal(55))
            position.dayReturn must beNone
          }
        }

        "is absent when the close before is zero" >> {
          val bars = List(bar(aaa, d0.minusDays(1), 0), bar(aaa, d0, 55))
          for {
            service <- buildService(ops, List(brokerInstrument("F1", aaa)), bars = bars)
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield snapshot.positions.map(_.dayReturn) must_== Vector(None)
        }

        "is absent for an unmapped instrument" >> {
          for {
            service <- buildService(depositAndBuy(d0, "UNMAPPED", quantity = 10, cost = 500))
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield snapshot.positions.map(_.dayReturn) must_== Vector(None)
        }
      }

      "day change" >> {

        val d0 = LocalDate.of(2026, 10, 7)
        val d1 = d0.minusDays(1)
        val aaa = Ticker("AAA")
        val ccc = Ticker("CCC")
        val ddd = Ticker("DDD")

        "sums quantity times the move of the last close, converting dollars at the latest rate" >> {
          val ops = depositAndBuy(d0, "F1", quantity = 10, cost = 500) ++
            depositAndBuy(d0, "F2", quantity = 2, cost = 100) ++
            depositAndBuy(d0, "F3", quantity = 5, cost = 300)
          val directory = List(
            brokerInstrument("F1", aaa),
            brokerInstrument("F2", ccc, currency = "USD"),
            brokerInstrument("F3", ddd)
          )
          val bars = List(
            bar(aaa, d1, 50),
            bar(aaa, d0, 55),
            bar(ccc, d1, 40),
            bar(ccc, d0, 50),
            bar(usdRub, d1, 80),
            bar(usdRub, d0, 90),
            bar(ddd, d0, 60)
          )
          for {
            service <- buildService(ops, directory, bars = bars)
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield
          // AAA: 10 * (55 - 50) = 50. CCC: 2 * (50 - 40) = 20 dollars, at the latest rate of 90
          // roubles: 1800 (the day before's rate of 80 would give 1600). DDD has one close and
          // adds nothing.
          snapshot.dayChange must_== BigDecimal(1850)
        }

        "multiplies by a fractional quantity" >> {
          // Half a unit moving from 800 to 900.
          val ops = List(deposit(d0, 1000), buy(d0, "F1", quantity = BigDecimal("0.5"), cost = 400))
          for {
            service <- buildService(
              ops,
              List(brokerInstrument("F1", aaa)),
              bars = List(bar(aaa, d1, 800), bar(aaa, d0, 900))
            )
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield snapshot.dayChange must_== BigDecimal(50) // 0.5 * (900 - 800)
        }

        "is zero when no position has two closes" >> {
          for {
            service <- buildService(
              depositAndBuy(d0, "F3", quantity = 5, cost = 300),
              List(brokerInstrument("F3", ddd)),
              bars = List(bar(ddd, d0, 60))
            )
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield snapshot.dayChange must_== BigDecimal(0)
        }

        "leaves out a position whose currency has no exchange rate" >> {
          for {
            service <- buildService(
              depositAndBuy(d0, "F2", quantity = 2, cost = 100),
              List(brokerInstrument("F2", ccc, currency = "USD")),
              bars = List(bar(ccc, d1, 40), bar(ccc, d0, 50))
            )
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield {
            // The position has a day return, but without a USDRUB=X bar no value to add it to.
            val position = snapshot.positions.head
            position.dayReturn must beSome(BigDecimal("0.25")) // 50 / 40 - 1
            position.value must beNone
            snapshot.dayChange must_== BigDecimal(0)
          }
        }

        "variation margin" >> {

          "adds nothing, while the contracts' own move counts like a share's" >> {
            val ops = List(
              deposit(d1, 100000),
              buy(d1, "FUT1", quantity = 2, cost = 0),
              buy(d1, "F1", quantity = 10, cost = 500),
              margin(d1, 999),
              margin(d0, 1500),
              margin(d0, -400)
            )
            val bars =
              List(bar(aaa, d1, 50), bar(aaa, d0, 80), bar(sfh7, d1, 640), bar(sfh7, d0, 650))
            for {
              service <- buildService(ops, List(brokerInstrument("F1", aaa), contract), bars = bars)
              snapshot <- service.positionsAsOf(accountId, d0)
            } yield
            // 10 * (80 - 50) = 300 for the share and 2 * (650 - 640) * 79 = 1580 for the contracts
            snapshot.dayChange must_== BigDecimal(1880)
          }

          "adds nothing for a contract sold during the day" >> {
            val ops = List(
              deposit(d1, 100000),
              buy(d1, "FUT1", quantity = 2, cost = 0),
              sell(d0, "FUT1", quantity = 2, proceeds = 0),
              margin(d0, 700)
            )
            for {
              service <- buildService(ops, List(contract))
              snapshot <- service.positionsAsOf(accountId, d0)
            } yield {
              snapshot.positions must beEmpty
              snapshot.dayChange must_== BigDecimal(0)
            }
          }

          "adds nothing when it names no contract" >> {
            val ops = List(deposit(d1, 100000), margin(d0, 250, instrument = None))
            for {
              service <- buildService(ops)
              snapshot <- service.positionsAsOf(accountId, d0)
            } yield snapshot.dayChange must_== BigDecimal(0)
          }

          "adds nothing in another currency either" >> {
            val ops = List(deposit(d1, 100000), margin(d0, 10, currency = "USD"))
            for {
              service <- buildService(ops, bars = List(bar(usdRub, d1, 80), bar(usdRub, d0, 90)))
              snapshot <- service.positionsAsOf(accountId, d0)
            } yield snapshot.dayChange must_== BigDecimal(0)
          }
        }

        "a future" >> {

          // Two contracts bought at no cash for their price, quoted 640 and then 650.
          val held = List(deposit(d1, 100000), buy(d1, "FUT1", quantity = 2, cost = 0))
          val closes = List(bar(sfh7, d1, 640), bar(sfh7, d0, 650))

          def dayChangeOf(
            ops: List[AccountOperation],
            directory: List[BrokerInstrument],
            bars: List[Bar]
          ): IO[BigDecimal] =
            for {
              service <- buildService(ops, directory, bars = bars)
              snapshot <- service.positionsAsOf(accountId, d0)
            } yield snapshot.dayChange

          "is the contracts times the move of the close times the money of a point" >> {
            dayChangeOf(held, List(contract), closes).map(_ must_== BigDecimal(1580)) // 2 * 10 * 79
          }

          "is negative for a short position" >> {
            val short = List(deposit(d1, 100000), sell(d1, "FUT1", quantity = 2, proceeds = 0))
            // A step of 10 worth 16.9 makes a point worth 1.69.
            dayChangeOf(short, List(future("FUT1", sfh7, Some(pointOf1p69))), closes)
              .map(_ must_== BigDecimal("-33.80")) // -2 * 10 * 1.69
          }

          "is converted at the rate of the exposure, for a contract priced in dollars" >> {
            val rates = List(bar(usdRub, d1, 80), bar(usdRub, d0, 90))
            dayChangeOf(
              held,
              List(future("FUT1", sfh7, Some(pointOf1p69), currency = "USD")),
              closes ++ rates
            ).map(_ must_== BigDecimal(3042)) // 2 * 10 * 1.69 dollars at 90
          }

          "is not counted without a previous close, while the exposure is known" >> {
            for {
              service <- buildService(held, List(contract), bars = List(bar(sfh7, d0, 650)))
              snapshot <- service.positionsAsOf(accountId, d0)
            } yield {
              snapshot.dayChange must_== BigDecimal(0)
              snapshot.positions.map(_.future) must_==
                Vector(Some(FutureExposure.Known(79, BigDecimal(102700))))
            }
          }

          "is not counted for a contract without terms" >> {
            dayChangeOf(held, List(future("FUT1", sfh7, terms = None)), closes)
              .map(_ must_== BigDecimal(0))
          }

          "is not counted for a contract in a currency with no rate" >> {
            dayChangeOf(
              held,
              List(future("FUT1", sfh7, Some(pointOf1p69), currency = "USD")),
              closes
            ).map(_ must_== BigDecimal(0))
          }

          "counts only the new contract on the day a contract is rolled" >> {
            val rolled = List(
              deposit(d1, 100000),
              buy(d1, "FUT1", quantity = 2, cost = 0),
              sell(d0, "FUT1", quantity = 2, proceeds = 0),
              buy(d0, "FUT2", quantity = 2, cost = 0)
            )
            val bars = closes ++ List(bar(sfm7, d1, 640), bar(sfm7, d0, 650))
            for {
              service <- buildService(rolled, List(contract, future("FUT2", sfm7)), bars = bars)
              snapshot <- service.positionsAsOf(accountId, d0)
            } yield {
              snapshot.positions.map(_.ticker) must_== Vector(Some(sfm7))
              snapshot.dayChange must_== BigDecimal(1580)
            }
          }
        }
      }

      "future exposure" >> {

        val d0 = LocalDate.of(2026, 11, 4)
        val d1 = d0.minusDays(1)

        def exposureOf(
          ops: List[AccountOperation],
          directory: List[BrokerInstrument],
          bars: List[Bar],
          instruments: Map[Ticker, InstrumentInfo] = Map.empty
        ): IO[PositionValue] =
          for {
            service <- buildService(ops, directory, instruments, bars)
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield snapshot.positions.head

        val held = List(deposit(d1, 100000), buy(d1, "FUT1", quantity = 2, cost = 0))
        val closes = List(bar(sfh7, d1, 640), bar(sfh7, d0, 650))

        "is the contracts times the last close times the money of a point" >> {
          exposureOf(held, List(contract), closes).map(
            _.future must beSome[FutureExposure](FutureExposure.Known(79, BigDecimal(102700)))
          ) // 2 * 650 * 79
        }

        "is converted at the latest rate for a contract priced in dollars" >> {
          val usdContract = future("FUT1", sfh7, Some(pointOf1p69), currency = "USD")
          val rates = List(bar(usdRub, d1, 80), bar(usdRub, d0, 90))
          exposureOf(held, List(usdContract), closes ++ rates).map { position =>
            // 2 * 650 * 1.69 dollars, at 90 roubles each; a point stays in dollars
            position.future must beSome[FutureExposure](
              FutureExposure.Known(BigDecimal("1.69"), BigDecimal(197730))
            )
            position.currency must beSome(usd)
          }
        }

        "takes the currency of a contract from the broker's record, not from stored metadata" >> {
          val usdContract = future("FUT1", sfh7, Some(pointOf1p69), currency = "USD")
          val rates = List(bar(usdRub, d1, 80), bar(usdRub, d0, 90))
          exposureOf(held, List(usdContract), closes ++ rates, Map(sfh7 -> info(sfh7, "RUB")))
            .map(_.currency must beSome(usd))
        }

        "is negative for a short position" >> {
          val short = List(deposit(d1, 100000), sell(d1, "FUT1", quantity = 2, proceeds = 0))
          exposureOf(short, List(future("FUT1", sfh7, Some(pointOf1p69))), closes).map(position =>
            position.future must beSome[FutureExposure](
              FutureExposure.Known(BigDecimal("1.69"), BigDecimal(-2197))
            ) // -2 * 650 * 1.69
          )
        }

        "is unpriced without a close, keeping the point value" >> {
          exposureOf(held, List(contract), Nil).map(
            _.future must beSome[FutureExposure](FutureExposure.Unpriced(79))
          )
        }

        "is unpriced without a rate for the currency of the contract" >> {
          exposureOf(held, List(future("FUT1", sfh7, Some(pointOf1p69), currency = "USD")), closes)
            .map(_.future must beSome[FutureExposure](FutureExposure.Unpriced(BigDecimal("1.69"))))
        }

        "is unknown for a contract without terms, which is worth zero and has no day change" >> {
          for {
            service <- buildService(held, List(future("FUT1", sfh7, terms = None)), bars = closes)
            snapshot <- service.positionsAsOf(accountId, d0)
          } yield {
            snapshot.positions.map(_.future) must_== Vector(Some(FutureExposure.TermsUnknown))
            snapshot.positions.map(_.value) must_== Vector(Some(BigDecimal(0)))
            snapshot.dayChange must_== BigDecimal(0)
          }
        }

        "is absent for a share" >> {
          val aaa = Ticker("AAA")
          exposureOf(
            List(deposit(d1, 1000), buy(d1, "F1", quantity = 1, cost = 50)),
            List(brokerInstrument("F1", aaa)),
            List(bar(aaa, d0, 50))
          ).map(_.future must beNone)
        }
      }

      "future expiry" >> {

        val held = List(
          deposit(expirationDay.minusDays(5), 1000),
          buy(expirationDay.minusDays(5), "FUT1", quantity = 2, cost = 0)
        )

        "keeps a contract on its expiration date" >> {
          for {
            service <- buildService(held, List(contract))
            snapshot <- service.positionsAsOf(accountId, expirationDay)
          } yield snapshot.positions.map(_.instrument) must_== Vector(instrumentKey("FUT1"))
        }

        "leaves out a contract the day after its expiration date, whatever was reported" >> {
          for {
            service <- buildService(held, List(contract))
            snapshot <- service.positionsAsOf(accountId, expirationDay.plusDays(1))
          } yield snapshot.positions must beEmpty
        }

        "keeps a contract without terms, which cannot be known to have expired" >> {
          for {
            service <- buildService(held, List(future("FUT1", sfh7, terms = None)))
            snapshot <- service.positionsAsOf(accountId, expirationDay.plusDays(1))
          } yield snapshot.positions.map(_.future) must_== Vector(Some(FutureExposure.TermsUnknown))
        }
      }
    }
  }
}
