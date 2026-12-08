package st.btu.trading.pillar.tax

import st.btu.trading.pillar.models.domain.*

import java.time.LocalDate

/** Proceeds of an executed transfer out that disposed of its units without recording cash again.
  * The proceeds are the nonnegative total in the given currency. The disposal date selects the tax
  * and exchange-rate date; when absent, it is the transfer's UTC date.
  */
final case class TransferDisposal(
  ref: OperationRef,
  proceeds: BigDecimal,
  currency: Currency,
  disposedOn: Option[LocalDate] = None
) {
  private[pillar] def matches(operation: AccountOperation): Boolean =
    operation.ref == ref && operation.state == OperationState.Executed &&
      operation.kind == OperationKind.SecurityOut && operation.quantity.signum < 0 &&
      operation.instrument.isDefined && proceeds.signum >= 0
}
