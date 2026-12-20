package st.btu.trading.pillar.tax

import cats.{Monad, MonadThrow}
import cats.effect.Clock
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import cats.syntax.traverse.*
import st.btu.trading.pillar.analytics.{FxRates, OperationHistoryYears}
import st.btu.trading.pillar.gateways.{InstrumentDirectory, MarketDataSources}
import st.btu.trading.pillar.models.domain.{AccountId, AccountOperation, Currency, InstrumentKey}
import st.btu.trading.pillar.models.market.{Bar, BrokerInstrument, Ticker}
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
    loadReport(accountId, year).map(legacyReport(year, _))

  /** Builds the legacy estimate and records the rates eligible under its lookup rules. */
  def annualReportWithFx(accountId: AccountId, year: Int): F[LegacyTaxReportWithFx] =
    loadReport(accountId, year).map { inputs =>
      val rates = TaxReport
        .prepare(year, inputs.ledger, inputs.operations, inputs.futures)
        .requirements(config.baseCurrency)
        .toVector
        .sortBy { case (request, _) => (request.date.toEpochDay, request.source.value) }
        .map { case (request, figures) =>
          val ticker = FxRates.rateTicker(request.source, config.baseCurrency, config.fxTickers)
          LegacyTaxFxRate(request, ticker, inputs.barFor(request), figures)
        }
      LegacyTaxReportWithFx(legacyReport(year, inputs), rates)
    }

  private def legacyReport(year: Int, inputs: TaxServiceImpl.LegacyInputs): AnnualTaxReport =
    TaxReport.annual(
      year,
      inputs.ledger,
      inputs.operations,
      (currency, date) => inputs.barFor(TaxFxRequest(currency, date)).map(_.close),
      config,
      inputs.futures
    )

  private def loadReport(accountId: AccountId, year: Int): F[TaxServiceImpl.LegacyInputs] =
    for {
      lots <- loadTransferLots(accountId)
      selection <- reportOperations(accountId, year, lots)
      ops = selection.operations
      disposals = selection.disposals
      costs <- transferCosts.byAccount(accountId)
      (ledger, records) <- buildLedger(accountId, ops, costs, disposals, lots, selection.records)
      rates <- loadRateBars(ops, costs, disposals, lots, ledger, year)
    } yield TaxServiceImpl.LegacyInputs(ops, ledger, TaxLedger.futuresIn(records), rates)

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
    } yield TaxLedger.lotsFor(ticker, ledger, records)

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

  private def buildLedger(
    accountId: AccountId,
    ops: List[AccountOperation],
    costs: List[TransferCost],
    disposals: List[TransferDisposal],
    lots: List[TransferLotOverride],
    known: Map[InstrumentKey, Option[BrokerInstrument]]
  ): F[(LotLedger, Map[InstrumentKey, BrokerInstrument])] =
    for {
      records <- TaxLedger.recordsFor(
        ops.iterator.flatMap(_.instrument).toSet,
        known,
        directory.byKey
      )
      stored <- allocations.byAccount(accountId)
      ledger <- lotInputs match {
        case Some(inputs) if lots.nonEmpty =>
          inputs.effect.fromEither(TaxLedger.replay(ops, records, stored, costs, disposals, lots))
        case _ =>
          Monad[F].pure(
            TaxLots.fifo(
              ops,
              key => records.get(key).map(_.ticker),
              stored,
              costs,
              TaxLedger.futuresIn(records),
              disposals
            )
          )
      }
    } yield (ledger, records)

  private def loadRateBars(
    ops: List[AccountOperation],
    costs: List[TransferCost],
    disposals: List[TransferDisposal],
    lots: List[TransferLotOverride],
    ledger: LotLedger,
    year: Int
  ): F[Map[Currency, Vector[Bar]]] =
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
        .map(_.toMap)
    }
}

object TaxServiceImpl {

  private final case class LegacyInputs(
    operations: List[AccountOperation],
    ledger: LotLedger,
    futures: Set[InstrumentKey],
    bars: Map[Currency, Vector[Bar]]
  ) {
    def barFor(request: TaxFxRequest): Option[Bar] =
      bars.get(request.source).flatMap(FxRates.barOnOrBefore(_, request.date))
  }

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
    createWithFxEvidence(
      operations,
      allocations,
      transferCosts,
      directory,
      sources,
      priceHistory,
      config,
      transferDisposals,
      transferLotOverrides
    )

  /** Creates the legacy retained-history service with optional audit of the selected rate dates. */
  def createWithFxEvidence[F[_]: MonadThrow: Clock](
    operations: AccountOperationStorage.RetainedHistory[F],
    allocations: CorporateActionAllocationStorage[F],
    transferCosts: TransferCostStorage[F],
    directory: InstrumentDirectory[F],
    sources: MarketDataSources[F],
    priceHistory: PriceHistoryStorage.WithPrecedingBar[F],
    config: TaxConfig,
    transferDisposals: TransferDisposalStorage[F],
    transferLotOverrides: TransferLotOverrideStorage[F]
  ): TaxServiceImpl[F] =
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
