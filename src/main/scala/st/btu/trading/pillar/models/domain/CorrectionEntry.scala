package st.btu.trading.pillar.models.domain

import cats.data.NonEmptyList

import java.time.Instant

/** An event a broker did not report, entered by the owner so that the account's operations show it:
  * a corporate action Tinkoff applied without an operation, or cash its API omits.
  *
  * @param effectiveAt
  *   when the event took effect, the instant its operations occur at
  * @param currency
  *   the currency of the entry's cash and of every leg's price
  */
final case class CorrectionEntry(
  id: CorrectionEntryId,
  accountId: AccountId,
  effectiveAt: Instant,
  currency: Currency,
  change: CorrectionChange
)

object CorrectionEntry {

  /** What the ref of every operation recorded for a correction starts with, which no broker's own
    * ref does.
    */
  val RefPrefix: String = "correction:"
}

/** What a [[CorrectionEntry]] changes in the account. */
enum CorrectionChange {

  /** Units of instruments, one leg each, with the cash the event paid: positive when paid to the
    * holder, negative when the holder paid it, zero when there is none.
    */
  case Units(kind: CorrectionKind.OfUnits, cash: BigDecimal, legs: NonEmptyList[CorrectionLeg])

  /** Cash alone, positive when paid to the holder and negative when the holder paid it. */
  case Cash(kind: CorrectionKind.OfCash, amount: BigDecimal)
}

/** The units one instrument changed by in a [[CorrectionEntry]].
  *
  * @param quantity
  *   negative for units given up, positive for units received, zero for the parent of a spin-off
  * @param price
  *   the market value per unit in the entry's currency, where the event gives one
  */
final case class CorrectionLeg(
  id: CorrectionLegId,
  instrument: InstrumentKey,
  quantity: BigDecimal,
  price: Option[BigDecimal]
)
