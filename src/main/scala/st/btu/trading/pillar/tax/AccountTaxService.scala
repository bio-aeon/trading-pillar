package st.btu.trading.pillar.tax

import cats.MonadThrow
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import st.btu.trading.pillar.gateways.MarketDataSources
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.market.{BrokerInstrument, Ticker}
import st.btu.trading.pillar.storages.*

import java.time.{Instant, LocalDate, ZoneOffset}

/** An account's annual reporting profile and the historical conversion plan for its currency. */
final case class AccountTaxSettings(profile: TaxReportProfile, fx: TaxFxPlan) {
  require(profile.currency == fx.target, "The FX target must match the tax report currency")
}

/** Computes annual figures and FIFO lots from stored account history. */
trait AccountTaxService[F[_]] {

  /** Selects the profile of an account configured for annual reporting. */
  def profileFor(accountId: AccountId): Option[TaxReportProfile]

  /** Reports one UTC calendar year using operations strictly before the supplied cut-off. The year
    * must be positive and no later than the cut-off's UTC year. Fails if the account is
    * unconfigured or its retained ledger has missing instrument information or invalid transfer
    * lots.
    */
  def annualReport(accountId: AccountId, year: Int, cutoff: Instant): F[AccountTaxReport]

  /** Returns the ticker's remaining FIFO lots in original cost currencies, oldest first. Replays
    * operations strictly before the cut-off and fails on an unconfigured account or invalid ledger
    * inputs.
    */
  def openLots(accountId: AccountId, ticker: Ticker, cutoff: Instant): F[List[Lot]]
}

/** A request or ledger validation failure from account tax reporting. */
sealed abstract class AccountTaxError(message: String) extends Exception(message)

object AccountTaxError {

  /** The requested year falls outside the range supported by the report cut-off. */
  final case class InvalidYear(year: Int) extends AccountTaxError("Invalid report year")

  /** The account has no configured tax reporting profile. */
  final case class UnconfiguredAccount(account: AccountId)
      extends AccountTaxError("Tax reporting is unavailable for this account")
}

/** A retained instrument could not be classified safely for FIFO or futures reporting. */
final case class MissingTaxInstrument(instrument: InstrumentKey)
    extends AccountTaxError("A stored instrument classification is missing")

/** An executed operation that affects FIFO has no instrument key. */
final case class MissingTaxOperationInstrument(ref: OperationRef)
    extends AccountTaxError("A FIFO operation is missing an instrument key")

object AccountTaxService {

  /** Builds account reports from retained inputs and exact-origin daily bars. */
  def create[F[_]: MonadThrow](
    operations: AccountOperationStorage.RetainedHistory[F],
    allocations: CorporateActionAllocationStorage[F],
    transferCosts: TransferCostStorage[F],
    instruments: BrokerInstrumentStorage[F],
    sources: MarketDataSources[F],
    prices: PriceHistoryStorage.WithOrigin[F],
    disposals: TransferDisposalStorage[F],
    transferLots: TransferLotOverrideStorage[F],
    settings: Map[AccountId, AccountTaxSettings]
  ): AccountTaxService[F] =
    new RetainedTaxService(
      operations,
      allocations,
      transferCosts,
      instruments,
      sources,
      prices,
      disposals,
      transferLots,
      settings
    )
}

private final class RetainedTaxService[F[_]](
  operations: AccountOperationStorage.RetainedHistory[F],
  allocations: CorporateActionAllocationStorage[F],
  transferCosts: TransferCostStorage[F],
  instruments: BrokerInstrumentStorage[F],
  sources: MarketDataSources[F],
  prices: PriceHistoryStorage.WithOrigin[F],
  disposals: TransferDisposalStorage[F],
  transferLots: TransferLotOverrideStorage[F],
  settings: Map[AccountId, AccountTaxSettings]
)(using F: MonadThrow[F])
    extends AccountTaxService[F] {

  def profileFor(accountId: AccountId): Option[TaxReportProfile] =
    settings.get(accountId).map(_.profile)

  def annualReport(accountId: AccountId, year: Int, cutoff: Instant): F[AccountTaxReport] = {
    val today = LocalDate.ofInstant(cutoff, ZoneOffset.UTC)
    for {
      profile <- configured(accountId)
      _ <- F.raiseWhen(year < 1 || year > today.getYear)(AccountTaxError.InvalidYear(year))
      replayed <- replay(accountId, cutoff, Some(year))
      inputs = TaxReport.prepare(
        year,
        replayed.ledger,
        replayed.operations,
        TaxLedger.futuresIn(replayed.records)
      )
      fxRequests = inputs.requirements(profile.profile.currency)
      rates <- TaxFxRates.load(profile.fx, fxRequests.keySet, sources, prices)
    } yield TaxReport.forAccount(
      accountId,
      year,
      cutoff,
      inputs,
      profile.profile,
      profile.fx,
      fxRequests,
      rates
    )
  }

  def openLots(accountId: AccountId, ticker: Ticker, cutoff: Instant): F[List[Lot]] =
    configured(accountId)
      .flatMap(_ => replay(accountId, cutoff, None))
      .map(result => TaxLedger.lotsFor(ticker, result.ledger, result.records))

  private def configured(id: AccountId): F[AccountTaxSettings] =
    F.fromOption(settings.get(id), AccountTaxError.UnconfiguredAccount(id))

  private def replay(
    accountId: AccountId,
    cutoff: Instant,
    year: Option[Int]
  ): F[ReplayedTaxLedger] =
    for {
      history <- operations.operationsBefore(accountId, cutoff)
      ops = history.toList
      records <- loadRecords(ops)
      marks <- year.fold(F.pure(List.empty[TransferDisposal]))(_ => disposals.byAccount(accountId))
      today = LocalDate.ofInstant(cutoff, ZoneOffset.UTC)
      transfers = ops.iterator
        .filter(_.kind == OperationKind.SecurityOut)
        .map(op => op.ref -> op)
        .toMap
      applicable = marks.filter(mark =>
        transfers.get(mark.ref).exists { op =>
          val date = mark.disposedOn.getOrElse(op.occurredOn)
          mark.matches(op) && year.contains(date.getYear) && !date.isAfter(today) &&
          !op.instrument.flatMap(records.get).exists(_.isFuture)
        }
      )
      costAllocations <- allocations.byAccount(accountId)
      costs <- transferCosts.byAccount(accountId)
      overrides <- transferLots.byAccount(accountId)
      fifoOperations = ops.filter(_.instrument.forall(records.contains))
      ledger <- F.fromEither(
        TaxLedger.replay(fifoOperations, records, costAllocations, costs, applicable, overrides)
      )
    } yield ReplayedTaxLedger(ops, records, ledger)

  private def loadRecords(ops: List[AccountOperation]): F[Map[InstrumentKey, BrokerInstrument]] = {
    val executed = ops.filter(_.state == OperationState.Executed)
    val lotActions = executed.filter(op =>
      TaxLots.changesLots(op) || (op.kind == OperationKind.Sell && op.amount.signum != 0)
    )
    val feeKeys = executed.iterator
      .filter(op => op.kind == OperationKind.Fee && op.amount.signum != 0)
      .flatMap(_.instrument)
    val keys = (lotActions.iterator.flatMap(_.instrument) ++ feeKeys).toSet
    for {
      _ <- lotActions
        .find(_.instrument.isEmpty)
        .fold(F.unit)(op => F.raiseError[Unit](MissingTaxOperationInstrument(op.ref)))
      records <- TaxLedger.recordsFor(keys, Map.empty, instruments.find)
      incomplete = keys.toList.sorted.find(key =>
        records
          .get(key)
          .forall(record => key.broker == Broker.Tinkoff && record.instrumentType.isBlank)
      )
      _ <- incomplete.fold(F.unit)(key => F.raiseError[Unit](MissingTaxInstrument(key)))
    } yield records
  }
}

private final case class ReplayedTaxLedger(
  operations: List[AccountOperation],
  records: Map[InstrumentKey, BrokerInstrument],
  ledger: LotLedger
)
