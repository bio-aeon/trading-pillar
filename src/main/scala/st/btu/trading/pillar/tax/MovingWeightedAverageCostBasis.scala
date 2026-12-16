package st.btu.trading.pillar.tax

import st.btu.trading.pillar.models.domain.{AccountOperation, Currency, InstrumentKey, OperationRef}

import java.time.LocalDate

/** Pooled acquisition costs for exploring long positions and sales in their instrument currencies.
  */
object MovingWeightedAverageCostBasis {

  /** The open units of an instrument and their acquisition cost per unit, when complete. */
  final case class Position(quantity: BigDecimal, perUnit: Option[BigDecimal], currency: Currency)

  /** One disposal with the units requested, the units matched to the pool, and amounts in the
    * instrument's currency. `costBasis` covers the matched units. `proceeds` covers the disposal
    * after sale fees.
    */
  final case class Disposal(
    ref: OperationRef,
    instrument: InstrumentKey,
    date: LocalDate,
    currency: Option[Currency],
    quantity: BigDecimal,
    matchedQuantity: BigDecimal,
    costBasis: Option[BigDecimal],
    proceeds: Option[BigDecimal]
  ) {

    /** Net proceeds less acquisition cost when every disposed unit and amount was accounted for. */
    def realizedGain: Option[BigDecimal] =
      if (quantity.signum > 0 && quantity == matchedQuantity)
        for {
          net <- proceeds
          cost <- costBasis
        } yield net - cost
      else None
  }

  /** Requested positive holdings and disposals ordered by date and instrument. An unallocated
    * disposal names a cash conversion whose consideration could not be compared in one currency.
    */
  final case class Report(
    positions: Map[LocalDate, Map[InstrumentKey, Position]],
    disposals: List[Disposal],
    unallocatedDisposals: Set[OperationRef] = Set.empty
  )

  /** Replays one account through `through` (UTC date). Acquisitions and proceeds use the supplied
    * dated rate from their original currency to the instrument currency, and carried cost uses the
    * action's date when its currency changes. A missing cost or rate leaves the affected basis
    * unavailable. An invalid completed transfer override returns an error.
    */
  def replay(
    operations: List[AccountOperation],
    currencyOf: InstrumentKey => Option[Currency],
    fxRate: (Currency, Currency, LocalDate) => Option[BigDecimal],
    through: LocalDate,
    snapshotDates: Set[LocalDate],
    allocations: List[CorporateActionAllocation] = Nil,
    transferCosts: List[TransferCost] = Nil,
    transferLotOverrides: List[TransferLotOverride] = Nil,
    transferDisposals: List[TransferDisposal] = Nil,
    futures: Set[InstrumentKey] = Set.empty
  ): Either[TransferLotOverrideError, Report] =
    TaxLots.movingWeightedAverage(
      operations,
      currencyOf,
      fxRate,
      through,
      snapshotDates,
      allocations,
      transferCosts,
      transferLotOverrides,
      transferDisposals,
      futures
    )
}
