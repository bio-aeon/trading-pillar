package st.btu.trading.pillar.models.domain

import enumeratum.values.{StringEnum, StringEnumEntry}

/** What a [[CorrectionEntry]] records, and so the kind of the operations it stands for: a kind of
  * `OfUnits`, which moves units of instruments, or of `OfCash`, which moves cash alone. `value` is
  * the string a consumer persists.
  */
sealed abstract class CorrectionKind(val value: String) extends StringEnumEntry

object CorrectionKind extends StringEnum[CorrectionKind] {

  /** A kind of correction that moves units of instruments, with any cash the event paid. */
  sealed abstract class OfUnits(value: String) extends CorrectionKind(value)

  /** A kind of correction of cash alone. */
  sealed abstract class OfCash(value: String) extends CorrectionKind(value)

  /** Units given up for units of other instruments or for cash, as in a rename, a merger, an
    * exchange of depositary receipts, a buyout or a delisting: `conversion` legs of one group.
    */
  case object Conversion extends OfUnits("conversion")

  /** The units of one instrument changing with no cash, as in a forward or a reverse split: one
    * `split` leg.
    */
  case object Split extends OfUnits("split")

  /** New instruments received for a parent that keeps its units: `spinoff` legs of one group. */
  case object Spinoff extends OfUnits("spinoff")

  /** Units that left the account without a disposal: `security_out` legs. */
  case object Removal extends OfUnits("removal")

  /** Variation margin the broker settled but did not report: one `variation_margin` operation. */
  case object VariationMargin extends OfCash("variation_margin")

  /** A charge the broker made but did not report: one `fee` operation. */
  case object Fee extends OfCash("fee")

  /** Tax withheld or refunded that the broker did not report. */
  case object Tax extends OfCash("tax")

  /** Income transferred or reimbursed under a REPO transaction. */
  case object RepoIncome extends OfCash("repo_income")

  /** Cash the broker paid or charged that no other kind describes: one `other` operation. */
  case object Other extends OfCash("other")

  val values: IndexedSeq[CorrectionKind] = findValues
}
