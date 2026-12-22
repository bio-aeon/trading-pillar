package st.btu.trading.pillar.analytics.portfolio

import cats.MonadThrow
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import cats.syntax.traverse.*
import st.btu.trading.pillar.analytics.FxRates
import st.btu.trading.pillar.gateways.MarketDataSources
import st.btu.trading.pillar.models.domain.{AccountId, AccountOperation, Currency, InstrumentKey}
import st.btu.trading.pillar.models.market.{Bar, Source, Ticker}
import st.btu.trading.pillar.storages.*
import st.btu.trading.pillar.tax.MovingWeightedAverageCostBasis
import st.btu.trading.pillar.strategy.indicators.Indicators.divide

import java.time.LocalDate

/** Loads the retained inputs and historical exchange rates for snapshot cost basis. */
final class MovingWeightedAverageCostBasisLoader[F[_]] private (
  allocations: CorporateActionAllocationStorage[F],
  transferCosts: TransferCostStorage[F],
  transferLotOverrides: TransferLotOverrideStorage[F],
  transferDisposals: TransferDisposalStorage[F],
  sources: MarketDataSources[F],
  priceHistory: PriceHistoryStorage.WithPrecedingBar[F],
  fxTickers: Map[Currency, Ticker],
  onUnavailable: Option[(AccountId, Throwable) => F[Unit]]
)(implicit F: MonadThrow[F]) {

  private[portfolio] def load(
    accountId: AccountId,
    operations: List[AccountOperation],
    currenciesByDate: Map[LocalDate, Map[InstrumentKey, Currency]],
    through: LocalDate,
    futures: Set[InstrumentKey]
  ): F[Map[LocalDate, Map[InstrumentKey, MovingWeightedAverageCostBasis.Position]]] =
    if (currenciesByDate.isEmpty || operations.isEmpty) F.pure(Map.empty)
    else
      F.handleErrorWith(loadInputs(accountId, operations, currenciesByDate, through, futures)) {
        error =>
          val diagnostic = onUnavailable.fold(F.unit)(callback =>
            F.handleErrorWith(callback(accountId, error))(_ => F.unit)
          )
          diagnostic.as(Map.empty)
      }

  private def loadInputs(
    accountId: AccountId,
    operations: List[AccountOperation],
    currenciesByDate: Map[LocalDate, Map[InstrumentKey, Currency]],
    through: LocalDate,
    futures: Set[InstrumentKey]
  ): F[Map[LocalDate, Map[InstrumentKey, MovingWeightedAverageCostBasis.Position]]] =
    for {
      allocation <- allocations.byAccount(accountId)
      costs <- transferCosts.byAccount(accountId)
      overrides <- transferLotOverrides.byAccount(accountId)
      disposals <- transferDisposals.byAccount(accountId)
      acquisitionDates = costs.flatMap(_.acquiredOn) ++ overrides.flatMap(
        _.lots.toList.map(_.acquiredOn)
      )
      from = (operations.map(_.occurredOn) ++ acquisitionDates).min
      currencies = (operations.map(_.currency) ++ costs.map(_.currency) ++
        overrides.flatMap(_.lots.toList.map(_.currency)) ++ disposals.map(
          _.currency
        ) ++ currenciesByDate.valuesIterator.flatMap(_.values)).toSet -
        MovingWeightedAverageCostBasisLoader.FxPivotCurrency
      bars <- currencies.toVector
        .traverse { ccy =>
          val ticker =
            FxRates.rateTicker(ccy, MovingWeightedAverageCostBasisLoader.FxPivotCurrency, fxTickers)
          for {
            source <- MarketDataSources.sourceOf(sources, ticker)
            values <- loadEligibleBars(ticker, source, from, through)
          } yield ccy -> values
        }
        .map(_.toMap)
      quote = (ccy: Currency, date: LocalDate) =>
        if (ccy == MovingWeightedAverageCostBasisLoader.FxPivotCurrency) Some(BigDecimal(1))
        else bars.get(ccy).flatMap(FxRates.closeOnOrBefore(_, date)).filter(_.signum > 0)
      rate = (source: Currency, target: Currency, date: LocalDate) =>
        if (source == target) Some(BigDecimal(1))
        else
          for {
            from <- quote(source, date)
            to <- quote(target, date)
          } yield divide(from, to)
      groups = currenciesByDate.toVector.groupMap(_._2)(_._1).toVector.sortBy(_._2.min.toEpochDay)
      results <- groups.traverse { case (currenciesOf, dates) =>
        F.fromEither(
          MovingWeightedAverageCostBasis.replay(
            operations,
            currenciesOf.get,
            rate,
            through,
            dates.toSet,
            allocation,
            costs,
            overrides,
            disposals,
            futures
          )
        ).map(_.positions)
      }
    } yield results.foldLeft(
      Map.empty[LocalDate, Map[InstrumentKey, MovingWeightedAverageCostBasis.Position]]
    )(_ ++ _)

  private def loadEligibleBars(
    ticker: Ticker,
    source: Source,
    from: LocalDate,
    through: LocalDate
  ): F[Vector[Bar]] =
    for {
      values <- priceHistory.barsWithPrecedingBar(ticker, source, from, through)
      preceding = values.find(_.date.isBefore(from))
      older <- preceding match {
        case Some(bar) if !FxRates.isEligibleBar(bar) =>
          precedingEligible(ticker, source, bar.date)
        case _ => F.pure(Option.empty[Bar])
      }
    } yield (values.filter(FxRates.isEligibleBar) ++ older).toVector.sortBy(_.date.toEpochDay)

  private def precedingEligible(ticker: Ticker, source: Source, before: LocalDate): F[Option[Bar]] =
    F.tailRecM(before) { date =>
      priceHistory.barsWithPrecedingBar(ticker, source, date, date).map { bars =>
        bars.filter(_.date.isBefore(date)).maxByOption(_.date.toEpochDay) match {
          case Some(bar) if FxRates.isEligibleBar(bar) => Right(Some(bar))
          case Some(bar) => Left(bar.date)
          case None => Right(None)
        }
      }
    }
}

object MovingWeightedAverageCostBasisLoader {

  /** The pivot currency used to derive historical cross rates. */
  val FxPivotCurrency: Currency = Currency("USD")

  /** Creates a loader from the operator's cost inputs and configured historical prices.
    *
    * `fxTickers` maps a currency to its rate ticker against [[FxPivotCurrency]], overriding the
    * conventional currency pair. Cross rates use the latest retained USD quotes if positive.
    */
  def create[F[_]: MonadThrow](
    allocations: CorporateActionAllocationStorage[F],
    transferCosts: TransferCostStorage[F],
    transferLotOverrides: TransferLotOverrideStorage[F],
    transferDisposals: TransferDisposalStorage[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithPrecedingBar[F],
    fxTickers: Map[Currency, Ticker],
    onUnavailable: Option[(AccountId, Throwable) => F[Unit]] = None
  ): MovingWeightedAverageCostBasisLoader[F] =
    new MovingWeightedAverageCostBasisLoader(
      allocations,
      transferCosts,
      transferLotOverrides,
      transferDisposals,
      sources,
      priceHistory,
      fxTickers,
      onUnavailable
    )
}
