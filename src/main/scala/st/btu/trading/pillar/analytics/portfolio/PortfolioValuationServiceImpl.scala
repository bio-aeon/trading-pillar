package st.btu.trading.pillar.analytics.portfolio

import cats.{Monad, MonadThrow}
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import cats.syntax.traverse.*
import st.btu.trading.pillar.analytics.{ConfiguredBars, FxRates, OperationHistoryYears}
import st.btu.trading.pillar.gateways.{InstrumentDirectory, MarketDataSources}
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.market.*
import st.btu.trading.pillar.models.tcs.BondInstrumentType
import st.btu.trading.pillar.storages.{
  AccountOperationStorage,
  InstrumentStorage,
  PriceHistoryStorage
}
import st.btu.trading.pillar.strategy.indicators.Indicators.divide
import st.btu.trading.pillar.tax.MovingWeightedAverageCostBasis

import java.time.{LocalDate, ZoneOffset}
import scala.collection.mutable

// Rules:
//  - Only executed operations are considered.
//  - Earlier operations establish the opening holdings, cash and invested amounts. The bounded
//    service reads back `OperationHistoryYears` from `from`. The reporting service reads all
//    retained operations.
//  - Positions per instrument: Holdings of the executed operations, the sum of their signed
//    `quantity`, which is already in executed units, so a partly filled buy adds only what was
//    filled.
//  - cash = running sum of `amount` over *every* executed operation, kept per operation currency.
//  - external flows = the `amount` of deposits (+) and withdrawals (-), on their own date;
//    `invested` is their running sum, `cashFlow` is just that date's own sum. A variation margin
//    is cash like a dividend, and no flow.
//  - value(date) = cash + Sum(quantity * monetary price on or before date), both converted to
//    `config.baseCurrency` where needed. A future adds nothing to the sum: its gain or loss
//    reaches cash as variation margin, so it is valued at zero and is never unpriced.
//  - An instrument is mapped to its ticker by the InstrumentDirectory. The ticker's bars come only
//    from the source the ticker is configured to use, never from another source as a fallback, and
//    so do the bars of an FX rate ticker.
//  - A position's price currency comes from an applicable bond face value, the stored metadata
//    for its price series, or the broker's instrument record.
//  - A position's day return compares its last close on or before the date with the close of the
//    bar before it. A snapshot's day change sums quantity * (last close - previous close) over the
//    positions with both a value and a day return, converted at the rate their value used. A
//    future counts like a share, with its contracts and the money one point is worth in place of
//    the quantity and 1, at the rate its exposure used; the variation margin is not in it, since
//    it reaches the total at the clearings while the close moves all day. A future without terms
//    adds nothing.
//  - A future's exposure is its contracts * last close * the money of a point, converted to the
//    base currency; its position currency is the one of the broker's record. A future that has
//    expired by the snapshot's date is not one of its positions.
//  - A non-base cash currency or position with no FX rate is excluded from `value` and the
//    currency/ticker is recorded in `unpricedInstruments`; an instrument the directory does not
//    know is excluded and recorded in `unmappedInstruments`.
final class PortfolioValuationServiceImpl[F[_]] private (
  loadOperations: PortfolioValuationServiceImpl.OperationLoad[F],
  directory: InstrumentDirectory[F],
  instruments: InstrumentStorage[F],
  sources: MarketDataSources[F],
  priceHistory: PriceHistoryStorage[F],
  resolvePrices: (
    BrokerInstrument,
    SourceSetting
  ) => F[Option[PortfolioValuationServiceImpl.PriceSeries]],
  readBars: (PortfolioValuationServiceImpl.PriceSeries, LocalDate, LocalDate) => F[Vector[Bar]],
  acceptsClose: (LocalDate, LocalDate) => Boolean,
  config: ValuationConfig,
  bondFaceValues: TinkoffBondFaceValue.Schedule,
  costBasis: Option[MovingWeightedAverageCostBasisLoader[F]]
)(implicit F: Monad[F])
    extends PortfolioValuationService[F] {

  import PortfolioValuationServiceImpl.*

  def dailySeries(accountId: AccountId, from: LocalDate, to: LocalDate): F[ValuationSeries] =
    report(accountId, from, to, Set.empty).map(_.series)

  private def report(
    accountId: AccountId,
    from: LocalDate,
    to: LocalDate,
    dates: Set[LocalDate]
  ): F[PortfolioValuationReport] =
    reportInternal(accountId, from, to, dates, None).map(_.report)

  private def reportWithCostBasis(
    accountId: AccountId,
    from: LocalDate,
    to: LocalDate,
    dates: Set[LocalDate]
  ): F[PortfolioValuationReportWithCostBasis] =
    reportInternal(accountId, from, to, dates, costBasis)

  private def reportInternal(
    accountId: AccountId,
    from: LocalDate,
    to: LocalDate,
    snapshotDates: Set[LocalDate],
    loader: Option[MovingWeightedAverageCostBasisLoader[F]]
  ): F[PortfolioValuationReportWithCostBasis] =
    if (to.isBefore(from))
      F.pure(
        PortfolioValuationReportWithCostBasis(
          PortfolioValuationReport(
            ValuationSeries(accountId, config.baseCurrency, Vector.empty, Set.empty, Set.empty),
            Vector.empty,
            Vector.empty,
            Vector.empty
          ),
          Map.empty
        )
      )
    else
      for {
        ops <- loadExecutedOperations(accountId, from, to)
        keys = positionInstruments(ops)
        held <- resolveInstruments(keys)
        windowFor = priceWindowFor(from, to)
        lookbackFrom = windowFor(from)
        tickerBars <- loadTickerBars(held.values, lookbackFrom, to)
        fxBars <- loadFxBars(neededCurrencies(ops, held), lookbackFrom, to)
        ctx = PricingContext(held, tickerBars, fxBars, config.baseCurrency, windowFor)
        report = buildReport(accountId, from, to, ops, ctx, keys -- held.keySet, snapshotDates)
        basis <- loadCostBasis(loader, accountId, ops, held, to, report.snapshots.map(_.date).toSet)
      } yield PortfolioValuationReportWithCostBasis(
        report,
        report.snapshots.map(s => s.date -> matchingBasis(s, basis)).toMap
      )

  def positionsAsOf(accountId: AccountId, date: LocalDate): F[PositionSnapshot] =
    positionsInternal(accountId, date, None).map(_.snapshot)

  private def positionsWithCostBasis(
    accountId: AccountId,
    date: LocalDate
  ): F[PositionSnapshotWithCostBasis] =
    positionsInternal(accountId, date, costBasis)

  private def positionsInternal(
    accountId: AccountId,
    date: LocalDate,
    loader: Option[MovingWeightedAverageCostBasisLoader[F]]
  ): F[PositionSnapshotWithCostBasis] =
    for {
      ops <- loadExecutedOperations(accountId, date, date)
      held <- resolveInstruments(positionInstruments(ops))
      lookbackFrom = date.minusDays(config.priceLookback.toLong)
      tickerBars <- loadTickerBars(held.values, lookbackFrom, date)
      fxBars <- loadFxBars(neededCurrencies(ops, held), lookbackFrom, date)
      ctx = PricingContext(held, tickerBars, fxBars, config.baseCurrency, _ => lookbackFrom)
      state = applyOps(CashState.empty, ops.map(_._2))
      result = snapshot(state, date, ctx, conversionOn(date, ctx))
      basis <- loadCostBasis(loader, accountId, ops, held, date, Set(date))
    } yield PositionSnapshotWithCostBasis(result, matchingBasis(result, basis))

  private def loadCostBasis(
    loader: Option[MovingWeightedAverageCostBasisLoader[F]],
    accountId: AccountId,
    ops: Vector[(LocalDate, AccountOperation)],
    held: Map[InstrumentKey, HeldInstrument],
    through: LocalDate,
    dates: Set[LocalDate]
  ): F[Map[LocalDate, Map[InstrumentKey, MovingWeightedAverageCostBasis.Position]]] =
    loader match {
      case None => F.pure(Map.empty)
      case Some(value) =>
        value.load(
          accountId,
          ops.map(_._2).toList,
          dates
            .map(date =>
              date -> held.map { case (key, instrument) =>
                key -> instrument.priceCurrencyOn(date)
              }
            )
            .toMap,
          through,
          held.collect { case (key, instrument) if instrument.isFuture => key }.toSet
        )
    }

  private def matchingBasis(
    snapshot: PositionSnapshot,
    basis: Map[LocalDate, Map[InstrumentKey, MovingWeightedAverageCostBasis.Position]]
  ): Map[InstrumentKey, BigDecimal] =
    snapshot.positions.flatMap { position =>
      basis
        .get(snapshot.date)
        .flatMap(_.get(position.instrument))
        .filter(value =>
          value.quantity == position.quantity && position.currency.contains(value.currency)
        )
        .flatMap(_.perUnit)
        .map(position.instrument -> _)
    }.toMap

  private def loadExecutedOperations(
    accountId: AccountId,
    from: LocalDate,
    to: LocalDate
  ): F[Vector[(LocalDate, AccountOperation)]] =
    loadOperations(accountId, from, to)
      .map(
        _.iterator
          .filter(_.state == OperationState.Executed)
          .map(op => op.occurredOn -> op)
          .toVector
      )

  private def priceWindowFor(from: LocalDate, to: LocalDate): LocalDate => LocalDate = {
    val rollingStart = config.recomputeDays.map(days => to.minusDays(days.toLong))
    date =>
      rollingStart
        .fold(from)(start => if (date.isBefore(start)) date else start)
        .minusDays(config.priceLookback.toLong)
  }

  // The instruments an executed operation changed the position of at some point; every other
  // operation carries a zero quantity.
  private def positionInstruments(ops: Vector[(LocalDate, AccountOperation)]): Set[InstrumentKey] =
    ops.iterator.map(_._2).filter(_.quantity.signum != 0).flatMap(_.instrument).toSet

  private def resolveInstruments(keys: Set[InstrumentKey]): F[Map[InstrumentKey, HeldInstrument]] =
    keys.toVector
      .traverse(key => resolveInstrument(key).map(key -> _))
      .map(_.collect { case (key, Some(held)) => key -> held }.toMap)

  private def resolveInstrument(key: InstrumentKey): F[Option[HeldInstrument]] =
    directory.byKey(key).flatMap {
      case None => F.pure(None)
      case Some(broker) =>
        for {
          stored <- instruments.find(broker.ticker)
          setting <- sources.settingFor(broker.ticker)
          prices <- resolvePrices(broker, setting)
        } yield Some(HeldInstrument.of(broker, setting.source, stored, prices, bondFaceValues))
    }

  private def neededCurrencies(
    ops: Vector[(LocalDate, AccountOperation)],
    held: Map[InstrumentKey, HeldInstrument]
  ): Set[Currency] = {
    val cashCurrencies = ops.iterator.map(_._2.currency).toSet
    val positionCurrencies = held.values.iterator.flatMap(_.priceCurrencies).toSet
    (cashCurrencies ++ positionCurrencies) - config.baseCurrency
  }

  private def loadTickerBars(
    held: Iterable[HeldInstrument],
    lookbackFrom: LocalDate,
    to: LocalDate
  ): F[Map[PriceSeries, Vector[Bar]]] =
    held.iterator
      .flatMap(_.prices)
      .toVector
      .distinct
      .traverse(series => readBars(series, lookbackFrom, to).map(series -> _))
      .map(_.toMap)

  private def loadFxBars(
    currencies: Set[Currency],
    lookbackFrom: LocalDate,
    to: LocalDate
  ): F[Map[Currency, RateSeries]] =
    currencies.toVector
      .traverse { ccy =>
        val ticker = FxRates.rateTicker(ccy, config.baseCurrency, config.fxTickers)
        for {
          source <- MarketDataSources.sourceOf(sources, ticker)
          bars <- ConfiguredBars.loadFrom(priceHistory, source, ticker, lookbackFrom, to)
        } yield ccy -> RateSeries(ticker, source, bars.filter(FxRates.isEligibleBar))
      }
      .map(_.toMap)

  // Single pass over [from, to]: operations dated before `from` are folded into the initial
  // running state (so positions/cash/invested are complete at `from`); operations within the
  // window are grouped by their own date and applied as that date is reached.
  private def buildReport(
    accountId: AccountId,
    from: LocalDate,
    to: LocalDate,
    ops: Vector[(LocalDate, AccountOperation)],
    ctx: PricingContext,
    unmapped: Set[InstrumentKey],
    snapshotDates: Set[LocalDate]
  ): PortfolioValuationReport = {
    val (before, within) = ops.partition { case (date, _) => date.isBefore(from) }
    val withinByDate = within.groupBy(_._1)
    var state = applyOps(CashState.empty, before.map(_._2))
    val points = Vector.newBuilder[ValuationPoint]
    val snapshots = Vector.newBuilder[PositionSnapshot]
    val unpriced = mutable.Set.empty[String]
    val missing = mutable.Map.empty[Currency, MissingValuationRate]
    val samples = mutable.Map.empty[Currency, ValuationRateSample]

    def watchingFx(date: LocalDate, pricing: PricingContext): Conversion = (amount, currency) =>
      if (currency == pricing.baseCurrency) Some(amount)
      else {
        val rate = rateSample(amount, currency, date, pricing)
        if (amount.signum != 0) {
          rate match {
            case Some(sample) =>
              if (samples.get(currency).forall(_.valuedOn.isBefore(date))) {
                samples.update(currency, sample)
              }
            case None =>
              val ticker = FxRates.rateTicker(currency, pricing.baseCurrency, config.fxTickers)
              if (!missing.contains(currency)) {
                missing.update(currency, MissingValuationRate(currency, ticker, date))
              }
          }
        }
        rate.map(_.converted)
      }

    Iterator.iterate(from)(_.plusDays(1)).takeWhile(!_.isAfter(to)).foreach { date =>
      val todaysOps = withinByDate.getOrElse(date, Vector.empty).map(_._2)
      state = applyOps(state, todaysOps)
      val todaysFlow =
        todaysOps.filter(isExternalFlow).groupMapReduce(_.currency)(_.amount)(_ + _)
      val convert = watchingFx(date, ctx)
      val (cash, cashUnpriced) = convertBucket(state.cashByCurrency, ctx.baseCurrency, convert)
      val (invested, investedUnpriced) =
        convertBucket(state.investedByCurrency, ctx.baseCurrency, convert)
      val (flow, flowUnpriced) = convertBucket(todaysFlow, ctx.baseCurrency, convert)
      val (positions, positionUnpriced) = valuePositions(state.positions, date, ctx, convert)
      points += ValuationPoint(date, cash + positions, invested, flow)
      unpriced ++= cashUnpriced ++ investedUnpriced ++ flowUnpriced ++ positionUnpriced
      if (snapshotDates.contains(date)) {
        val pricing = ctx.copy(lookbackFrom = _ => date.minusDays(config.priceLookback.toLong))
        snapshots += snapshot(state, date, pricing, watchingFx(date, pricing))
      }
    }

    PortfolioValuationReport(
      ValuationSeries(accountId, ctx.baseCurrency, points.result(), unpriced.toSet, unmapped),
      snapshots.result(),
      missing.values.toVector.sortBy(_.currency.value),
      samples.values.toVector.sortBy(_.currency.value)
    )
  }

  private def applyOps(state: CashState, ops: Vector[AccountOperation]): CashState = {
    val withCash = ops.foldLeft(state) { (s, op) =>
      val currency = op.currency
      val cash2 =
        s.cashByCurrency.updated(currency, s.cashByCurrency.getOrElse(currency, Zero) + op.amount)
      val invested2 =
        if (isExternalFlow(op))
          s.investedByCurrency
            .updated(currency, s.investedByCurrency.getOrElse(currency, Zero) + op.amount)
        else s.investedByCurrency
      s.copy(cashByCurrency = cash2, investedByCurrency = invested2)
    }
    withCash.copy(positions = Holdings.after(state.positions, ops))
  }

  // Sums a per-currency bucket into the base currency; a currency other than the base with a
  // nonzero balance and no FX rate is dropped from the sum and reported in the unpriced set. A
  // zero balance is never reported (nothing was actually excluded).
  private def convertBucket(
    byCurrency: Map[Currency, BigDecimal],
    baseCurrency: Currency,
    convert: Conversion
  ): (BigDecimal, Set[String]) =
    byCurrency.foldLeft((Zero, Set.empty[String])) { case ((sum, unpriced), (currency, amount)) =>
      if (currency == baseCurrency || amount == Zero) (sum + amount, unpriced)
      else
        convert(amount, currency) match {
          case Some(value) => (sum + value, unpriced)
          case None => (sum, unpriced + currency.value)
        }
    }

  // Futures contribute to the daily total through settled cash. Their exposure and day change
  // require FX only on snapshot dates. Unmapped positions have their own diagnostic.
  private def valuePositions(
    positions: Map[InstrumentKey, BigDecimal],
    date: LocalDate,
    ctx: PricingContext,
    convert: Conversion
  ): (BigDecimal, Set[String]) =
    openPositions(positions, date, ctx).foldLeft((Zero, Set.empty[String])) {
      case (totals @ (sum, unpriced), (instrument, qty)) =>
        ctx.held.get(instrument).filterNot(_.isFuture) match {
          case Some(held) =>
            val (currency, closes) = positionCloses(held, date, ctx)
            val value = shareValue(qty, closes, amount => convert(amount, currency))
            value match {
              case Some(value) => (sum + value, unpriced)
              case None => (sum, unpriced + held.ticker.value)
            }
          case None => totals
        }
    }

  private def openPositions(
    positions: Map[InstrumentKey, BigDecimal],
    date: LocalDate,
    ctx: PricingContext
  ): Iterator[(InstrumentKey, BigDecimal)] =
    positions.iterator
      .filterNot { case (instrument, _) => ctx.held.get(instrument).exists(_.expiredOn(date)) }

  private def snapshot(
    state: CashState,
    date: LocalDate,
    ctx: PricingContext,
    convert: Conversion
  ): PositionSnapshot = {
    val (cash, _) = convertBucket(state.cashByCurrency, ctx.baseCurrency, convert)
    val priced = openPositions(state.positions, date, ctx).map { case (instrument, qty) =>
      valueOnePosition(instrument, qty, date, ctx, convert)
    }.toVector
    val total = cash + priced.iterator.flatMap(_.position.value).sum
    val positions =
      priced.map(_.position).map(p => p.copy(weight = p.value.flatMap(weightOf(_, total))))
    PositionSnapshot(
      date,
      ctx.baseCurrency,
      positions.sortBy(_.instrument),
      cash,
      total,
      priced.iterator.flatMap(_.dayChange).sum,
      positions.count(_.value.isEmpty)
    )
  }

  private def valueOnePosition(
    instrument: InstrumentKey,
    qty: BigDecimal,
    date: LocalDate,
    ctx: PricingContext,
    convert: Conversion
  ): PricedPosition =
    ctx.held.get(instrument) match {
      case None =>
        PricedPosition(
          PositionValue(
            instrument,
            None,
            None,
            None,
            None,
            None,
            None,
            qty,
            None,
            None,
            None,
            None,
            None
          ),
          None
        )
      case Some(held) =>
        val (currency, closes) = positionCloses(held, date, ctx)
        def inBase(amount: BigDecimal): Option[BigDecimal] =
          convert(amount, currency)
        val figures =
          if (held.isFuture) futureFigures(held.futureTerms, qty, closes, inBase)
          else shareFigures(qty, closes, inBase)
        PricedPosition(
          PositionValue(
            instrument,
            Some(held.ticker),
            Some(held.name),
            Some(held.instrumentType),
            Some(currency),
            held.exchange,
            Some(held.source),
            qty,
            closes.map(_.last),
            figures.value,
            None,
            closes.flatMap(_.dayReturn),
            figures.future,
            closes.map(_.date)
          ),
          figures.dayChange
        )
    }

  private def positionCloses(
    held: HeldInstrument,
    date: LocalDate,
    ctx: PricingContext
  ): (Currency, Option[LatestCloses]) = {
    val closes = closesFor(held, date, ctx)
    val monetaryCloses = if (held.usesBondPoints) {
      for {
        nominal <- held.bondFaceValueOn(date)
        quoted <- closes.filter(_.last.signum > 0)
      } yield quoted.scaledBy(BigDecimal(nominal.faceValue.bigDecimal.movePointLeft(PercentScale)))
    } else closes
    (held.priceCurrencyOn(date), monetaryCloses)
  }

  private def closesFor(
    held: HeldInstrument,
    date: LocalDate,
    ctx: PricingContext
  ): Option[LatestCloses] =
    held.prices.flatMap(ctx.tickerBars.get).flatMap { bars =>
      val from = ctx.lookbackFrom(date)
      latestCloses(bars, date, from).filter(c => acceptsClose(c.date, from))
    }

  private def shareValue(
    qty: BigDecimal,
    closes: Option[LatestCloses],
    inBase: BigDecimal => Option[BigDecimal]
  ): Option[BigDecimal] =
    closes.flatMap(c => inBase(c.last * qty))

  private def shareFigures(
    qty: BigDecimal,
    closes: Option[LatestCloses],
    inBase: BigDecimal => Option[BigDecimal]
  ): Figures =
    Figures(
      shareValue(qty, closes, inBase),
      closes.flatMap(_.priceChange).flatMap(change => inBase(change * qty)),
      None
    )

  // A future is worth zero, its exposure and its day change going through the money of a point.
  private def futureFigures(
    terms: Option[FutureTerms],
    qty: BigDecimal,
    closes: Option[LatestCloses],
    inBase: BigDecimal => Option[BigDecimal]
  ): Figures =
    terms match {
      case None => Figures(Some(Zero), None, Some(FutureExposure.TermsUnknown))
      case Some(known) =>
        val pointValue = known.pointValue
        val amount = closes.flatMap(c => inBase(c.last * qty * pointValue))
        Figures(
          Some(Zero),
          closes.flatMap(_.priceChange).flatMap(change => inBase(change * qty * pointValue)),
          Some(
            amount.fold[FutureExposure](FutureExposure.Unpriced(pointValue))(
              FutureExposure.Known(pointValue, _)
            )
          )
        )
    }

  private def weightOf(value: BigDecimal, total: BigDecimal): Option[BigDecimal] =
    if (total == Zero) None else Some(value / total)

  private def conversionOn(date: LocalDate, ctx: PricingContext): Conversion = (amount, currency) =>
    if (currency == ctx.baseCurrency) Some(amount)
    else rateSample(amount, currency, date, ctx).map(_.converted)

  private def rateSample(
    amount: BigDecimal,
    currency: Currency,
    date: LocalDate,
    ctx: PricingContext
  ): Option[ValuationRateSample] =
    ctx.fxBars
      .get(currency)
      .flatMap { series =>
        FxRates
          .barOnOrBefore(series.bars, date)
          .filter(bar => !bar.date.isBefore(ctx.lookbackFrom(date)) && bar.close.signum > 0)
          .map(bar =>
            ValuationRateSample(
              currency,
              series.ticker,
              series.source,
              date,
              bar.date,
              bar.close,
              amount
            )
          )
      }

  // Money paid into the account from outside, or taken out of it: what `invested` sums.
  private def isExternalFlow(op: AccountOperation): Boolean =
    op.kind match {
      case OperationKind.Deposit | OperationKind.Withdrawal => true
      case OperationKind.Buy | OperationKind.Sell | OperationKind.SecurityIn |
          OperationKind.SecurityOut | OperationKind.Dividend | OperationKind.Coupon |
          OperationKind.Interest | OperationKind.Fee | OperationKind.Tax | OperationKind.Exchange |
          OperationKind.Split | OperationKind.Conversion | OperationKind.Spinoff |
          OperationKind.StockDividend | OperationKind.Reward | OperationKind.VariationMargin |
          OperationKind.RepoIncome | OperationKind.Other =>
        false
    }
}

object PortfolioValuationServiceImpl {

  private val Zero = BigDecimal(0)
  private val PercentScale = 2
  private type OperationLoad[F[_]] =
    (AccountId, LocalDate, LocalDate) => F[Vector[AccountOperation]]
  private type Conversion = (BigDecimal, Currency) => Option[BigDecimal]

  private enum PriceSeries {
    case BySource(ticker: Ticker, source: Source)
    case AtOrigin(ticker: Ticker, origin: SourceSetting)

    def matchesMetadata(info: InstrumentInfo): Boolean =
      this match {
        case BySource(_, source) => info.origin.source == source
        case AtOrigin(_, origin) => info.origin == origin
      }
  }

  private enum PriceWindow {
    case Bounded, RetainedCloses
  }

  private def bounded[F[_]](operations: AccountOperationStorage[F]): OperationLoad[F] =
    (accountId, from, to) =>
      operations.operations(
        accountId,
        from.minusYears(OperationHistoryYears.toLong).atStartOfDay(ZoneOffset.UTC).toInstant,
        to.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant
      )

  private def retained[F[_]](
    operations: AccountOperationStorage.RetainedHistory[F]
  ): OperationLoad[F] =
    (accountId, _, to) =>
      operations.operationsBefore(accountId, to.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant)

  private def reporting[F[_]](
    valuation: PortfolioValuationServiceImpl[F]
  ): PortfolioValuationService.Reporting[F] =
    new PortfolioValuationService.Reporting[F] {
      def dailySeries(accountId: AccountId, from: LocalDate, to: LocalDate): F[ValuationSeries] =
        valuation.dailySeries(accountId, from, to)

      def positionsAsOf(accountId: AccountId, date: LocalDate): F[PositionSnapshot] =
        valuation.positionsAsOf(accountId, date)

      def report(
        accountId: AccountId,
        from: LocalDate,
        to: LocalDate,
        snapshotDates: Set[LocalDate]
      ): F[PortfolioValuationReport] =
        valuation.report(accountId, from, to, snapshotDates)
    }

  private def costBasisReporting[F[_]](
    valuation: PortfolioValuationServiceImpl[F]
  ): PortfolioValuationService.CostBasisReporting[F] =
    new PortfolioValuationService.CostBasisReporting[F] {
      def dailySeries(accountId: AccountId, from: LocalDate, to: LocalDate): F[ValuationSeries] =
        valuation.dailySeries(accountId, from, to)
      def positionsAsOf(accountId: AccountId, date: LocalDate): F[PositionSnapshot] =
        valuation.positionsAsOf(accountId, date)
      def report(
        accountId: AccountId,
        from: LocalDate,
        to: LocalDate,
        dates: Set[LocalDate]
      ): F[PortfolioValuationReport] = valuation.report(accountId, from, to, dates)
      def positionsWithCostBasis(
        accountId: AccountId,
        date: LocalDate
      ): F[PositionSnapshotWithCostBasis] = valuation.positionsWithCostBasis(accountId, date)
      def reportWithCostBasis(
        accountId: AccountId,
        from: LocalDate,
        to: LocalDate,
        dates: Set[LocalDate]
      ): F[PortfolioValuationReportWithCostBasis] =
        valuation.reportWithCostBasis(accountId, from, to, dates)
    }

  // Running, not-yet-base-converted state as of some date: cash and cumulative external flow, per
  // operation currency, plus the open position per instrument, as Holdings gives them.
  private final case class CashState(
    cashByCurrency: Map[Currency, BigDecimal],
    investedByCurrency: Map[Currency, BigDecimal],
    positions: Map[InstrumentKey, BigDecimal]
  )

  private object CashState {
    val empty: CashState = CashState(Map.empty, Map.empty, Map.empty)
  }

  private final class HeldInstrument private (
    broker: BrokerInstrument,
    val source: Source,
    info: Option[InstrumentInfo],
    val prices: Option[PriceSeries],
    bondFaceValues: Vector[TinkoffBondFaceValue]
  ) {
    def ticker: Ticker = broker.ticker
    def currency: Currency =
      if (broker.isFuture) broker.currency else info.fold(broker.currency)(_.currency)
    def usesBondPoints: Boolean = isBondPoints(broker, source)
    def priceCurrencies: Iterator[Currency] =
      Iterator.single(currency) ++ bondFaceValues.iterator.map(_.currency)
    def bondFaceValueOn(date: LocalDate): Option[TinkoffBondFaceValue] =
      bondFaceValues.find(_.covers(date))
    def priceCurrencyOn(date: LocalDate): Currency =
      bondFaceValueOn(date).fold(currency)(_.currency)
    def name: String = info.flatMap(_.name).getOrElse(broker.name)
    def instrumentType: String = info.fold(broker.instrumentType)(_.instrumentType)
    def exchange: Option[String] = info.map(_.exchange)
    def isFuture: Boolean = broker.isFuture
    def futureTerms: Option[FutureTerms] = broker.futureTerms
    def expiredOn(date: LocalDate): Boolean = broker.expiredOn(date)
  }

  private object HeldInstrument {

    def of(
      broker: BrokerInstrument,
      source: Source,
      stored: Option[InstrumentInfo],
      prices: Option[PriceSeries],
      bondFaceValues: TinkoffBondFaceValue.Schedule
    ): HeldInstrument = {
      val terms =
        if (isBondPoints(broker, source) && broker.instrument.broker == Broker.Tinkoff)
          bondFaceValues.forFigi(broker.instrument.id)
        else Vector.empty
      val verified =
        if (isBondPoints(broker, source))
          prices.filter {
            case PriceSeries.AtOrigin(_, origin @ SourceSetting.Tinkoff(Some(board))) =>
              matchesBond(broker, board, stored.filter(_.origin == origin))
            case PriceSeries.AtOrigin(_, _) | PriceSeries.BySource(_, _) => false
          }
        else prices
      val info = stored.filter(item => verified.exists(_.matchesMetadata(item)))
      new HeldInstrument(broker, source, info, verified, terms)
    }

    private def matchesBond(
      broker: BrokerInstrument,
      board: ClassCode,
      metadata: Option[InstrumentInfo]
    ): Boolean =
      metadata match {
        case Some(info) if info.ticker != broker.ticker => false
        case Some(info) if info.figi.isDefined => info.figi.contains(broker.instrument.id.value)
        case _ => broker.classCode.contains(board)
      }
  }

  private def isBondPoints(broker: BrokerInstrument, source: Source): Boolean =
    source == Source.Tinkoff && broker.instrumentType.equalsIgnoreCase(BondInstrumentType)

  private final case class PricingContext(
    held: Map[InstrumentKey, HeldInstrument],
    tickerBars: Map[PriceSeries, Vector[Bar]],
    fxBars: Map[Currency, RateSeries],
    baseCurrency: Currency,
    lookbackFrom: LocalDate => LocalDate
  )

  private final case class RateSeries(ticker: Ticker, source: Source, bars: Vector[Bar])

  // What a position's closes make of its value, its day change and, for a future, its exposure.
  private final case class Figures(
    value: Option[BigDecimal],
    dayChange: Option[BigDecimal],
    future: Option[FutureExposure]
  )

  // A position priced as of a date, with what its latest price move added to its value in the base
  // currency; None when the position has no value or no day return.
  private final case class PricedPosition(position: PositionValue, dayChange: Option[BigDecimal])

  // The last close on or before a date and, when there is one and it is positive, the close of the
  // bar before it: a return from a zero close is undefined.
  private final case class LatestCloses(
    last: BigDecimal,
    date: LocalDate,
    previous: Option[BigDecimal]
  ) {
    def dayReturn: Option[BigDecimal] = previous.map(divide(last, _) - 1)
    def priceChange: Option[BigDecimal] = previous.map(last - _)

    // Both closes use the face value on the valuation date so principal repayments do not enter
    // the daily price move as well as cash.
    def scaledBy(factor: BigDecimal): LatestCloses =
      copy(
        last = BigDecimal(last.bigDecimal.multiply(factor.bigDecimal)),
        previous = previous.map(value => BigDecimal(value.bigDecimal.multiply(factor.bigDecimal)))
      )
  }

  // `bars` must be chronological, as ConfiguredBars returns them.
  private def latestCloses(
    bars: Vector[Bar],
    date: LocalDate,
    lookbackFrom: LocalDate
  ): Option[LatestCloses] =
    bars.reverseIterator.filterNot(_.date.isAfter(date)).take(2).toList match {
      case last :: rest =>
        Some(
          LatestCloses(
            last.close,
            last.date,
            rest.headOption.filter(b => !b.date.isBefore(lookbackFrom) && b.close > 0).map(_.close)
          )
        )
      case Nil => None
    }

  /** Wires a `PortfolioValuationService` over the executed operations in `operations`, that maps
    * instruments through `directory`, takes prices from `priceHistory` as `sources` configures
    * them, and reads price currencies from `instruments`.
    */
  def create[F[_]: Monad](
    operations: AccountOperationStorage[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage[F],
    config: ValuationConfig
  ): PortfolioValuationService[F] =
    withPriceWindow(bounded(operations), directory, instruments, sources, priceHistory, config)

  /** Values Tinkoff bond percentage quotes inside the price window using verified price origins. */
  def create[F[_]: MonadThrow](
    operations: AccountOperationStorage[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithOrigin[F],
    config: ValuationConfig,
    tinkoffBondFaceValues: TinkoffBondFaceValue.Schedule
  ): PortfolioValuationService[F] =
    withOriginPrices(
      bounded(operations),
      directory,
      instruments,
      sources,
      priceHistory,
      config,
      PriceWindow.Bounded,
      tinkoffBondFaceValues,
      None
    )

  /** Values the complete retained ledger and builds snapshots using the normal price window. */
  def createReporting[F[_]: Monad](
    operations: AccountOperationStorage.RetainedHistory[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage[F],
    config: ValuationConfig
  ): PortfolioValuationService.Reporting[F] =
    reporting(
      withPriceWindow(retained(operations), directory, instruments, sources, priceHistory, config)
    )

  /** Values the retained ledger with acquisition cost basis on its snapshots. */
  def createReporting[F[_]: MonadThrow](
    operations: AccountOperationStorage.RetainedHistory[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage[F],
    config: ValuationConfig,
    costBasis: MovingWeightedAverageCostBasisLoader[F]
  ): PortfolioValuationService.CostBasisReporting[F] =
    costBasisReporting(
      withPriceWindow(
        retained(operations),
        directory,
        instruments,
        sources,
        priceHistory,
        config,
        Some(costBasis)
      )
    )

  /** Values the retained ledger with verified Tinkoff bond quotes inside the price window. Supply a
    * cost-basis loader to include acquisition costs in snapshots.
    */
  def createReporting[F[_]: MonadThrow](
    operations: AccountOperationStorage.RetainedHistory[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithOrigin[F],
    config: ValuationConfig,
    tinkoffBondFaceValues: TinkoffBondFaceValue.Schedule,
    costBasis: Option[MovingWeightedAverageCostBasisLoader[F]] = None
  ): PortfolioValuationService.CostBasisReporting[F] =
    costBasisReporting(
      withOriginPrices(
        retained(operations),
        directory,
        instruments,
        sources,
        priceHistory,
        config,
        PriceWindow.Bounded,
        tinkoffBondFaceValues,
        costBasis
      )
    )

  private def withPriceWindow[F[_]: Monad](
    operations: OperationLoad[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage[F],
    config: ValuationConfig,
    costBasis: Option[MovingWeightedAverageCostBasisLoader[F]] = None
  ): PortfolioValuationServiceImpl[F] =
    new PortfolioValuationServiceImpl[F](
      operations,
      directory,
      instruments,
      sources,
      priceHistory,
      (broker, setting) => Monad[F].pure(Some(PriceSeries.BySource(broker.ticker, setting.source))),
      (series, from, to) =>
        series match {
          case PriceSeries.BySource(ticker, source) =>
            ConfiguredBars.loadFrom(priceHistory, source, ticker, from, to)
          case PriceSeries.AtOrigin(_, _) => Monad[F].pure(Vector.empty)
        },
      (date, from) => !date.isBefore(from),
      config,
      TinkoffBondFaceValue.Schedule.empty,
      costBasis
    )

  /** Creates a valuation service that also uses the last retained close before the price window. */
  def createWithPrecedingBar[F[_]: MonadThrow](
    operations: AccountOperationStorage[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithOrigin[F],
    config: ValuationConfig
  ): PortfolioValuationService[F] =
    withRetainedCloses(bounded(operations), directory, instruments, sources, priceHistory, config)

  /** Values Tinkoff bond percentage quotes using verified closes, including earlier ones. */
  def createWithPrecedingBar[F[_]: MonadThrow](
    operations: AccountOperationStorage[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithOrigin[F],
    config: ValuationConfig,
    tinkoffBondFaceValues: TinkoffBondFaceValue.Schedule
  ): PortfolioValuationService[F] =
    withRetainedCloses(
      bounded(operations),
      directory,
      instruments,
      sources,
      priceHistory,
      config,
      tinkoffBondFaceValues = tinkoffBondFaceValues
    )

  /** Values the complete retained ledger and uses the preceding retained bar at the exact origin.
    */
  def createReportingWithPrecedingBar[F[_]: MonadThrow](
    operations: AccountOperationStorage.RetainedHistory[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithOrigin[F],
    config: ValuationConfig
  ): PortfolioValuationService.Reporting[F] =
    reporting(
      withRetainedCloses(
        retained(operations),
        directory,
        instruments,
        sources,
        priceHistory,
        config
      )
    )

  /** Values the retained ledger with preceding closes and acquisition cost basis. */
  def createReportingWithPrecedingBar[F[_]: MonadThrow](
    operations: AccountOperationStorage.RetainedHistory[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithOrigin[F],
    config: ValuationConfig,
    costBasis: MovingWeightedAverageCostBasisLoader[F]
  ): PortfolioValuationService.CostBasisReporting[F] =
    costBasisReporting(
      withRetainedCloses(
        retained(operations),
        directory,
        instruments,
        sources,
        priceHistory,
        config,
        Some(costBasis)
      )
    )

  /** Values the retained ledger with verified Tinkoff bond quotes and retained closes. Supply a
    * cost-basis loader to include acquisition costs in snapshots.
    */
  def createReportingWithPrecedingBar[F[_]: MonadThrow](
    operations: AccountOperationStorage.RetainedHistory[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithOrigin[F],
    config: ValuationConfig,
    tinkoffBondFaceValues: TinkoffBondFaceValue.Schedule,
    costBasis: Option[MovingWeightedAverageCostBasisLoader[F]] = None
  ): PortfolioValuationService.CostBasisReporting[F] =
    costBasisReporting(
      withRetainedCloses(
        retained(operations),
        directory,
        instruments,
        sources,
        priceHistory,
        config,
        costBasis,
        tinkoffBondFaceValues
      )
    )

  private def withRetainedCloses[F[_]: MonadThrow](
    operations: OperationLoad[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithOrigin[F],
    config: ValuationConfig,
    costBasis: Option[MovingWeightedAverageCostBasisLoader[F]] = None,
    tinkoffBondFaceValues: TinkoffBondFaceValue.Schedule = TinkoffBondFaceValue.Schedule.empty
  ): PortfolioValuationServiceImpl[F] =
    withOriginPrices(
      operations,
      directory,
      instruments,
      sources,
      priceHistory,
      config,
      PriceWindow.RetainedCloses,
      tinkoffBondFaceValues,
      costBasis
    )

  private def withOriginPrices[F[_]: MonadThrow](
    operations: OperationLoad[F],
    directory: InstrumentDirectory[F],
    instruments: InstrumentStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithOrigin[F],
    config: ValuationConfig,
    window: PriceWindow,
    tinkoffBondFaceValues: TinkoffBondFaceValue.Schedule,
    costBasis: Option[MovingWeightedAverageCostBasisLoader[F]]
  ): PortfolioValuationServiceImpl[F] = {
    val F = MonadThrow[F]
    def atAdapterOrigin(ticker: Ticker, source: Source): F[Option[PriceSeries]] =
      if (!sources.serves(source)) F.pure(None)
      else
        F.handleErrorWith(sources.forTicker(ticker).map { adapter =>
          val origin = adapter.origin
          Option.when(origin.source == source)(PriceSeries.AtOrigin(ticker, origin))
        }) {
          case MarketDataError.SourceNotConfigured(_) => F.pure(None)
          case error => F.raiseError(error)
        }

    def resolve(broker: BrokerInstrument, setting: SourceSetting): F[Option[PriceSeries]] =
      window match {
        case PriceWindow.RetainedCloses => atAdapterOrigin(broker.ticker, setting.source)
        case PriceWindow.Bounded if isBondPoints(broker, setting.source) =>
          setting match {
            case explicit @ SourceSetting.Tinkoff(Some(_)) =>
              F.pure(Some(PriceSeries.AtOrigin(broker.ticker, explicit)))
            case _ => atAdapterOrigin(broker.ticker, setting.source)
          }
        case PriceWindow.Bounded =>
          F.pure(Some(PriceSeries.BySource(broker.ticker, setting.source)))
      }

    new PortfolioValuationServiceImpl[F](
      operations,
      directory,
      instruments,
      sources,
      priceHistory,
      resolve,
      (series, from, to) =>
        series match {
          case PriceSeries.AtOrigin(ticker, origin) =>
            priceHistory.barsWithPrecedingBarAtOrigin(ticker, origin, from, to).map(_.toVector)
          case PriceSeries.BySource(ticker, source) =>
            ConfiguredBars.loadFrom(priceHistory, source, ticker, from, to)
        },
      (date, from) => window == PriceWindow.RetainedCloses || !date.isBefore(from),
      config,
      tinkoffBondFaceValues,
      costBasis
    )
  }
}
