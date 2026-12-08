package st.btu.trading.pillar.tax

import cats.Monad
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
  enhanced: Option[TaxServiceImpl.DisposalCapabilities[F]]
) extends TaxService[F] {

  def annualReport(accountId: AccountId, year: Int): F[AnnualTaxReport] =
    for {
      selection <- reportOperations(accountId, year)
      ops = selection.operations
      disposals = selection.disposals
      costs <- transferCosts.byAccount(accountId)
      (ledger, records) <- buildLedger(accountId, ops, costs, disposals, selection.records)
      fxRate <- fxRateFn(ops, costs, disposals, ledger, year)
    } yield TaxReport.annual(year, ledger, ops, fxRate, config, futuresIn(records))

  // Resolves the ticker back to its instruments through the same directory records buildLedger
  // already read, because the directory only looks up by key. A ticker can have an instrument per
  // board, so the lots of every one are returned: concatenated in instrument order, then stably
  // sorted by date, which leaves lots acquired on the same date in instrument order.
  def openLots(accountId: AccountId, ticker: Ticker): F[List[Lot]] =
    for {
      ops <- loadOperations(accountId)
      costs <- transferCosts.byAccount(accountId)
      (ledger, records) <- buildLedger(accountId, ops, costs, Nil, Map.empty)
    } yield records.toList
      .collect { case (instrument, record) if record.ticker == ticker => instrument }
      .sorted
      .flatMap(instrument => ledger.open.getOrElse(instrument, Nil))
      .sortBy(_.acquiredOn.toEpochDay)

  private def reportOperations(accountId: AccountId, year: Int): F[TaxServiceImpl.ReportInput] =
    enhanced match {
      case None =>
        loadOperations(accountId).map(ops => TaxServiceImpl.ReportInput(ops, Nil, Map.empty))
      case Some(capabilities) =>
        capabilities.disposals.byAccount(accountId).flatMap { marks =>
          val candidates = marks.filter(_.disposedOn.forall(_.getYear == year))
          if (candidates.isEmpty)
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
                    val selected = if (applicable.isEmpty) {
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
    } yield {
      val records = (known ++ pairs).collect { case (key, Some(record)) => key -> record }
      val ledger =
        TaxLots.fifo(
          ops,
          key => records.get(key).map(_.ticker),
          stored,
          costs,
          futuresIn(records),
          disposals
        )
      (ledger, records)
    }

  private def futuresIn(records: Map[InstrumentKey, BrokerInstrument]): Set[InstrumentKey] =
    records.collect { case (key, record) if record.isFuture => key }.toSet

  private def fxRateFn(
    ops: List[AccountOperation],
    costs: List[TransferCost],
    disposals: List[TransferDisposal],
    ledger: LotLedger,
    year: Int
  ): F[(Currency, LocalDate) => Option[BigDecimal]] =
    Clock[F].realTimeInstant.flatMap { instant =>
      val today = LocalDate.ofInstant(instant, ZoneOffset.UTC)
      val historyStart = today.minusYears(OperationHistoryYears.toLong)
      val dates = if (disposals.nonEmpty) {
        ledger.realized.filter(_.sellDate.getYear == year).map(_.sellDate) ++
          ops.filter(_.occurredOn.getYear == year).map(_.occurredOn)
      } else Nil
      val earliest = dates.foldLeft(historyStart)((earliest, date) =>
        if (earliest.isBefore(date)) earliest else date
      )
      val used =
        ops.iterator.map(_.currency).toSet ++ costs.map(_.currency) ++ disposals.map(_.currency)
      val currencies = used - config.baseCurrency
      currencies.toVector
        .traverse { ccy =>
          val ticker = FxRates.rateTicker(ccy, config.baseCurrency, config.fxTickers)
          val bars = enhanced match {
            case Some(capabilities) if disposals.nonEmpty =>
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

  private final case class DisposalCapabilities[F[_]](
    history: AccountOperationStorage.RetainedHistory[F],
    prices: PriceHistoryStorage.WithPrecedingBar[F],
    disposals: TransferDisposalStorage[F]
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
      Some(DisposalCapabilities(operations, priceHistory, transferDisposals))
    )
}
