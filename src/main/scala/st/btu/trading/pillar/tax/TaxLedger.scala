package st.btu.trading.pillar.tax

import cats.Monad
import cats.syntax.functor.*
import cats.syntax.traverse.*
import st.btu.trading.pillar.models.domain.{AccountOperation, InstrumentKey}
import st.btu.trading.pillar.models.market.{BrokerInstrument, Ticker}

private[tax] object TaxLedger {
  def recordsFor[F[_]: Monad](
    keys: Set[InstrumentKey],
    known: Map[InstrumentKey, Option[BrokerInstrument]],
    find: InstrumentKey => F[Option[BrokerInstrument]]
  ): F[Map[InstrumentKey, BrokerInstrument]] =
    keys.iterator
      .filterNot(known.contains)
      .toVector
      .sorted
      .traverse(key => find(key).map(key -> _))
      .map(pairs => (known ++ pairs).collect { case (key, Some(record)) => key -> record })

  def futuresIn(records: Map[InstrumentKey, BrokerInstrument]): Set[InstrumentKey] =
    records.iterator.collect { case (key, record) if record.isFuture => key }.toSet

  def replay(
    operations: List[AccountOperation],
    records: Map[InstrumentKey, BrokerInstrument],
    allocations: List[CorporateActionAllocation],
    costs: List[TransferCost],
    disposals: List[TransferDisposal],
    overrides: List[TransferLotOverride]
  ): Either[TransferLotOverrideError, LotLedger] = {
    val tickerOf = (key: InstrumentKey) => records.get(key).map(_.ticker)
    val futures = futuresIn(records)
    if (overrides.isEmpty)
      Right(TaxLots.fifo(operations, tickerOf, allocations, costs, futures, disposals))
    else
      TaxLots.fifoWithTransferLots(
        operations,
        tickerOf,
        overrides,
        allocations,
        costs,
        futures,
        disposals
      )
  }

  def lotsFor(
    ticker: Ticker,
    ledger: LotLedger,
    records: Map[InstrumentKey, BrokerInstrument]
  ): List[Lot] =
    records.toList
      .collect { case (key, record) if record.ticker == ticker => key }
      .sorted
      .flatMap(key => ledger.open.getOrElse(key, Nil))
      .sortBy(_.acquiredOn.toEpochDay)
}
