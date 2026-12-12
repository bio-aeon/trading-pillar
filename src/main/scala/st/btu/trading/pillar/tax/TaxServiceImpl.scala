package st.btu.trading.pillar.tax

import cats.{Monad, MonadThrow}
import cats.effect.Clock
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import cats.syntax.traverse.*
import st.btu.trading.pillar.analytics.{FxRates, OperationHistoryYears}
import st.btu.trading.pillar.gateways.{InstrumentDirectory, MarketDataSources}
import st.btu.trading.pillar.models.domain.{AccountId, AccountOperation, Currency, InstrumentKey}
import st.btu.trading.pillar.models.market.{BrokerInstrument, Ticker}
import st.btu.trading.pillar.storages.*

import java.time.{LocalDate, ZoneOffset, ZonedDateTime}

final class TaxServiceImpl[F[_]: Monad: Clock] private (
  operations: AccountOperationStorage[F],
  allocations: CorporateActionAllocationStorage[F],
  transferCosts: TransferCostStorage[F],
  directory: InstrumentDirectory[F],
  sources: MarketDataSources[F],
  priceHistory: PriceHistoryStorage[F],
  val config: TaxConfig,
  retainedCapabilities: Option[TaxServiceImpl.RetainedCapabilities[F]]
) extends TaxService[F] {

  private val lotInputs = retainedCapabilities.flatMap(_.transferLots)

  def annualReport(accountId: AccountId, year: Int): F[AnnualTaxReport] =
    for {
      lots <- loadTransferLots(accountId)
      selection <- reportOperations(accountId, year, lots)
      ops = selection.operations
      disposals = selection.disposals
      costs <- transferCosts.byAccount(accountId)
      (ledger, records) <- buildLedger(accountId, ops, costs, disposals, lots, selection.records)
      fxRate <- fxRateFn(ops, costs, disposals, lots, ledger, year)
    } yield TaxReport.annual(year, ledger, ops, fxRate, config, futuresIn(records))

  // Resolves the ticker back to its instruments through the same directory records buildLedger
  // already read, because the directory only looks up by key. A ticker can have an instrument per
  // board, so the lots of every one are returned: concatenated in instrument order, then stably
  // sorted by date, which leaves lots acquired on the same date in instrument order.
  def openLots(accountId: AccountId, ticker: Ticker): F[List[Lot]] =
    for {
      lots <- loadTransferLots(accountId)
      ops <- retainedCapabilities match {
        case Some(capabilities) if lots.nonEmpty =>
          Clock[F].realTimeInstant
            .flatMap(capabilities.history.operationsBefore(accountId, _))
            .map(_.toList)
        case _ => loadOperations(accountId)
      }
      costs <- transferCosts.byAccount(accountId)
      (ledger, records) <- buildLedger(accountId, ops, costs, Nil, lots, Map.empty)
    } yield records.toList
      .collect { case (instrument, record) if record.ticker == ticker => instrument }
      .sorted
      .flatMap(instrument => ledger.open.getOrElse(instrument, Nil))
      .sortBy(_.acquiredOn.toEpochDay)

  private def loadTransferLots(accountId: AccountId): F[List[TransferLotOverride]] =
    lotInputs.fold(Monad[F].pure(List.empty[TransferLotOverride]))(_.storage.byAccount(accountId))

  private def reportOperations(
    accountId: AccountId,
    year: Int,
    lots: List[TransferLotOverride]
  ): F[TaxServiceImpl.ReportInput] =
    retainedCapabilities match {
      case None =>
        loadOperations(accountId).map(ops => TaxServiceImpl.ReportInput(ops, Nil, Map.empty))
      case Some(capabilities) =>
        capabilities.disposals.byAccount(accountId).flatMap { marks =>
          val candidates = marks.filter(_.disposedOn.forall(_.getYear == year))
          if (candidates.isEmpty && lots.isEmpty)
            loadOperations(accountId).map(ops => TaxServiceImpl.ReportInput(ops, Nil, Map.empty))
          else
            Clock[F].realTimeInstant.flatMap { now =>
              capabilities.history.operationsBefore(accountId, now).flatMap { retained =>
                val byRef = retained.iterator.map(op => op.ref -> op).toMap
                val matched = candidates.flatMap { mark =>
                  byRef
                    .get(mark.ref)
                    .filter(op =>
                      mark.matches(op) &&
                        mark.disposedOn.getOrElse(op.occurredOn).getYear == year
                    )
                    .map(mark -> _)
                }
                matched
                  .flatMap(_._2.instrument)
                  .distinct
                  .traverse { key =>
                    directory.byKey(key).map(key -> _)
                  }
                  .map { pairs =>
                    val records = pairs.toMap
                    val applicable = matched.collect {
                      case (mark, op)
                          if !op.instrument.flatMap(records.get).flatten.exists(_.isFuture) =>
                        mark
                    }
                    val selected = if (applicable.isEmpty && lots.isEmpty) {
                      val since = now
                        .atZone(ZoneOffset.UTC)
                        .minusYears(OperationHistoryYears.toLong)
                        .toInstant
                      retained.filterNot(_.occurredAt.isBefore(since)).toList
                    } else retained.toList
                    TaxServiceImpl.ReportInput(selected, applicable, records)
                  }
              }
            }
        }
    }

  private def loadOperations(accountId: AccountId): F[List[AccountOperation]] =
    Clock[F].realTimeInstant.flatMap { now =>
      val since =
        ZonedDateTime
          .ofInstant(now, ZoneOffset.UTC)
          .minusYears(OperationHistoryYears.toLong)
          .toInstant
      operations.operations(accountId, since, now).map(_.toList)
    }

  // The directory's records are read once per call, over the distinct instruments actually present
  // in `ops` - at most one InstrumentDirectory lookup per instrument, not per operation. They give
  // the tickers and tell the futures, and are returned alongside the ledger so openLots can
  // resolve a ticker back to its instruments through the very same mapping.
  private def buildLedger(
    accountId: AccountId,
    ops: List[AccountOperation],
    costs: List[TransferCost],
    disposals: List[TransferDisposal],
    lots: List[TransferLotOverride],
    known: Map[InstrumentKey, Option[BrokerInstrument]]
  ): F[(LotLedger, Map[InstrumentKey, BrokerInstrument])] =
    for {
      pairs <- ops.iterator
        .flatMap(_.instrument)
        .toSet
        .toVector
        .filterNot(known.contains)
        .traverse(key => directory.byKey(key).map(key -> _))
      stored <- allocations.byAccount(accountId)
      records = (known ++ pairs).collect { case (key, Some(record)) => key -> record }
      tickerOf = (key: InstrumentKey) => records.get(key).map(_.ticker)
      futures = futuresIn(records)
      ledger <- lotInputs match {
        case Some(inputs) if lots.nonEmpty =>
          inputs.effect.fromEither(
            TaxLots.fifoWithTransferLots(ops, tickerOf, lots, stored, costs, futures, disposals)
          )
        case _ => Monad[F].pure(TaxLots.fifo(ops, tickerOf, stored, costs, futures, disposals))
      }
    } yield (ledger, records)

  private def futuresIn(records: Map[InstrumentKey, BrokerInstrument]): Set[InstrumentKey] =
    records.collect { case (key, record) if record.isFuture => key }.toSet

  private def fxRateFn(
    ops: List[AccountOperation],
    costs: List[TransferCost],
    disposals: List[TransferDisposal],
    lots: List[TransferLotOverride],
    ledger: LotLedger,
    year: Int
  ): F[(Currency, LocalDate) => Option[BigDecimal]] =
    Clock[F].realTimeInstant.flatMap { instant =>
      val today = LocalDate.ofInstant(instant, ZoneOffset.UTC)
      val historyStart = today.minusYears(OperationHistoryYears.toLong)
      val dates = if (disposals.nonEmpty || lots.nonEmpty) {
        ledger.realized.filter(_.sellDate.getYear == year).map(_.sellDate) ++
          ops.filter(_.occurredOn.getYear == year).map(_.occurredOn)
      } else Nil
      val earliest = dates.foldLeft(historyStart)((earliest, date) =>
        if (earliest.isBefore(date)) earliest else date
      )
      val lotCurrencies = lots.iterator.flatMap(_.lots.toList.iterator.map(_.currency))
      val used = ops.iterator.map(_.currency).toSet ++ costs.map(_.currency) ++
        disposals.map(_.currency) ++ lotCurrencies
      val currencies = used - config.baseCurrency
      currencies.toVector
        .traverse { ccy =>
          val ticker = FxRates.rateTicker(ccy, config.baseCurrency, config.fxTickers)
          val bars = retainedCapabilities match {
            case Some(capabilities) if disposals.nonEmpty || lots.nonEmpty =>
              MarketDataSources.sourceOf(sources, ticker).flatMap { source =>
                capabilities.prices
                  .barsWithPrecedingBar(ticker, source, earliest, today)
                  .map(_.toVector)
              }
            case _ =>
              FxRates.loadBars(
                priceHistory,
                sources,
                config.fxTickers,
                ccy,
                config.baseCurrency,
                earliest,
                today
              )
          }
          bars.map(ccy -> _)
        }
        .map { pairs =>
          val barsByCcy = pairs.toMap
          (ccy: Currency, date: LocalDate) =>
            barsByCcy.get(ccy).flatMap(FxRates.closeOnOrBefore(_, date))
        }
    }
}

object TaxServiceImpl {

  private final case class ReportInput(
    operations: List[AccountOperation],
    disposals: List[TransferDisposal],
    records: Map[InstrumentKey, Option[BrokerInstrument]]
  )

  private final case class RetainedCapabilities[F[_]](
    history: AccountOperationStorage.RetainedHistory[F],
    prices: PriceHistoryStorage.WithPrecedingBar[F],
    disposals: TransferDisposalStorage[F],
    transferLots: Option[TransferLotInputs[F]]
  )

  private final case class TransferLotInputs[F[_]](
    storage: TransferLotOverrideStorage[F],
    effect: MonadThrow[F]
  )

  /** Creates a tax service using the ordinary bounded operation history. */
  def create[F[_]: Monad: Clock](
    operations: AccountOperationStorage[F],
    allocations: CorporateActionAllocationStorage[F],
    transferCosts: TransferCostStorage[F],
    directory: InstrumentDirectory[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage[F],
    config: TaxConfig
  ): TaxService[F] =
    new TaxServiceImpl(
      operations,
      allocations,
      transferCosts,
      directory,
      sources,
      priceHistory,
      config,
      None
    )

  /** Creates a tax service that realizes entered transfer disposals using retained history and
    * rates.
    */
  def create[F[_]: Monad: Clock](
    operations: AccountOperationStorage.RetainedHistory[F],
    allocations: CorporateActionAllocationStorage[F],
    transferCosts: TransferCostStorage[F],
    directory: InstrumentDirectory[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithPrecedingBar[F],
    config: TaxConfig,
    transferDisposals: TransferDisposalStorage[F]
  ): TaxService[F] =
    new TaxServiceImpl(
      operations,
      allocations,
      transferCosts,
      directory,
      sources,
      priceHistory,
      config,
      Some(RetainedCapabilities(operations, priceHistory, transferDisposals, None))
    )

  /** Also replays reviewed acquisition lots against retained operations and reports invalid
    * transfer allocations as errors.
    */
  def create[F[_]: MonadThrow: Clock](
    operations: AccountOperationStorage.RetainedHistory[F],
    allocations: CorporateActionAllocationStorage[F],
    transferCosts: TransferCostStorage[F],
    directory: InstrumentDirectory[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithPrecedingBar[F],
    config: TaxConfig,
    transferDisposals: TransferDisposalStorage[F],
    transferLotOverrides: TransferLotOverrideStorage[F]
  ): TaxService[F] =
    new TaxServiceImpl(
      operations,
      allocations,
      transferCosts,
      directory,
      sources,
      priceHistory,
      config,
      Some(
        RetainedCapabilities(
          operations,
          priceHistory,
          transferDisposals,
          Some(TransferLotInputs(transferLotOverrides, MonadThrow[F]))
        )
      )
    )
}
