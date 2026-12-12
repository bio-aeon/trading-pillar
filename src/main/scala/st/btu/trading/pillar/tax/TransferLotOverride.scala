package st.btu.trading.pillar.tax

import cats.data.NonEmptyList
import st.btu.trading.pillar.models.domain.{Currency, InstrumentKey, OperationRef}

import java.time.{Instant, LocalDate}

/** An incoming transfer ref and the quantity and occurrence reviewed for its cost basis. */
final case class TransferLotMember(ref: OperationRef, quantity: BigDecimal, occurredAt: Instant)

/** The original acquisition date and total cost in its own currency for a positive quantity of
  * transferred units.
  */
final case class TransferAcquisitionLot(
  quantity: BigDecimal,
  cost: BigDecimal,
  currency: Currency,
  acquiredOn: LocalDate
)

/** The reviewed acquisition lots for one instrument's transfer event. Members identify all of the
  * account's incoming transfers for the event. Lot order breaks ties between acquisition dates.
  */
final case class TransferLotOverride(
  instrument: InstrumentKey,
  members: NonEmptyList[TransferLotMember],
  lots: NonEmptyList[TransferAcquisitionLot]
)

/** A reviewed allocation failed validation against the operations selected for FIFO. */
enum TransferLotOverrideError(message: String) extends IllegalArgumentException(message) {

  /** A transfer was assigned more than once. */
  case RepeatedMember(ref: OperationRef)
      extends TransferLotOverrideError(s"Transfer ${ref.value} has more than one lot assignment.")

  /** The reviewed operation is missing or is no longer an eligible transfer. */
  case IneligibleMember(ref: OperationRef)
      extends TransferLotOverrideError(s"Reviewed transfer ${ref.value} is missing or ineligible.")

  /** The stored operation disagrees with the reviewed event or instrument. */
  case ChangedMember(ref: OperationRef)
      extends TransferLotOverrideError(
        s"Reviewed transfer ${ref.value} has changed. Review its lots."
      )

  /** At least one entered lot has invalid units, cost, currency, or acquisition date. */
  case InvalidLot(ref: OperationRef)
      extends TransferLotOverrideError(
        s"Transfer ${ref.value} has invalid acquisition lot details."
      )

  /** The entered lots do not cover the group's full quantity. */
  case QuantityMismatch(ref: OperationRef)
      extends TransferLotOverrideError(
        s"Acquisition lots do not cover transfer ${ref.value} in full."
      )

  /** Applying the transfers together would change which lots are available to another operation. */
  case InterveningOperation(ref: OperationRef)
      extends TransferLotOverrideError(
        s"Another inventory operation intervenes in the group for transfer ${ref.value}."
      )
}
