package st.btu.trading.pillar.services

import cats.data.NonEmptyList
import st.btu.trading.pillar.models.domain.*

/** The operations a [[CorrectionEntry]] stands for, all executed at its `effectiveAt`, in its
  * currency and with the broker type `correction <kind>`.
  *
  * An entry of cash alone is one operation of its cash, ref `correction:<entry id>`. An entry of
  * units is one operation for each leg, ref `correction:<entry id>/<leg id>`, sharing the group
  * `correction:<entry id>`, with the leg's instrument, units and price. Its cash goes on the leg
  * that gives units up with the lowest id, or on the leg with the lowest id when none gives units
  * up, so that the group carries it once.
  */
private[pillar] object CorrectionTranslation {

  def translate(entry: CorrectionEntry): List[AccountOperation] = {
    val key = s"${CorrectionEntry.RefPrefix}${entry.id.value}"
    def operation(
      kind: CorrectionKind,
      ref: String,
      instrument: Option[InstrumentKey],
      quantity: BigDecimal,
      price: Option[BigDecimal],
      amount: BigDecimal,
      group: Option[OperationGroup]
    ) =
      AccountOperation(
        entry.accountId,
        OperationRef(ref),
        kindOf(kind),
        OperationState.Executed,
        entry.effectiveAt,
        instrument,
        quantity,
        price,
        amount,
        entry.currency,
        BrokerOperationType(s"correction ${kind.value}"),
        group
      )
    entry.change match {
      case CorrectionChange.Cash(kind, amount) =>
        List(operation(kind, key, None, 0, None, amount, None))
      case CorrectionChange.Units(kind, cash, legs) =>
        val carrier = cashCarrier(legs)
        legs.toList.map(leg =>
          operation(
            kind,
            s"$key/${leg.id.value}",
            Some(leg.instrument),
            leg.quantity,
            leg.price,
            if (leg.id == carrier) cash else 0,
            Some(OperationGroup(key))
          )
        )
    }
  }

  private def cashCarrier(legs: NonEmptyList[CorrectionLeg]): CorrectionLegId = {
    val byId = legs.sortBy(_.id.value)
    byId.find(_.quantity.signum < 0).getOrElse(byId.head).id
  }

  private def kindOf(kind: CorrectionKind): OperationKind =
    kind match {
      case CorrectionKind.Conversion => OperationKind.Conversion
      case CorrectionKind.Split => OperationKind.Split
      case CorrectionKind.Spinoff => OperationKind.Spinoff
      case CorrectionKind.Removal => OperationKind.SecurityOut
      case CorrectionKind.VariationMargin => OperationKind.VariationMargin
      case CorrectionKind.Fee => OperationKind.Fee
      case CorrectionKind.Tax => OperationKind.Tax
      case CorrectionKind.RepoIncome => OperationKind.RepoIncome
      case CorrectionKind.Other => OperationKind.Other
    }
}
