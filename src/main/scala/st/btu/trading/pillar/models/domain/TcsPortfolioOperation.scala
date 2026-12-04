package st.btu.trading.pillar.models.domain

import java.time.ZonedDateTime

/** An operation of a Tinkoff account, as Tinkoff reported it. */
final case class TcsPortfolioOperation(
  id: PortfolioOperationId,
  extId: PortfolioOperationExtId,
  operationType: PortfolioOperationType,
  instrumentType: Option[PortfolioInstrumentType],
  status: PortfolioOperationStatus,
  figi: Option[Figi],
  currency: Currency,
  price: BigDecimal,
  quantity: Int,
  quantityRest: Int,
  amount: BigDecimal,
  protocolVersion: ProtocolVersion,
  createdAt: ZonedDateTime,
  accountId: AccountId
) {

  // Decoded view of `operationType`/`status` - see OperationType/OperationStatus.
  def operationTypeEnum: OperationType = OperationType.decode(operationType.value)
  def statusEnum: OperationStatus = OperationStatus.decode(status.value)

  /** The `ref` of the operation's translation: its id and its type joined with a slash, such as
    * `123/OPERATION_TYPE_BUY`, the key a stored Tinkoff operation is identified by.
    */
  def ref: OperationRef =
    OperationRef(s"${extId.value}${TcsPortfolioOperation.RefSeparator}${operationType.value}")

  /** The `ref` of one of several translations of the operation, told apart by `suffix`: the
    * operation's `ref`, a slash and the suffix, such as `123/OPERATION_TYPE_BUY/USD`.
    */
  def refWith(suffix: String): OperationRef =
    OperationRef(s"${ref.value}${TcsPortfolioOperation.RefSeparator}$suffix")

  /** Whether `operationRef` belongs to a translation of this operation: it is the operation's
    * `ref`, or that followed by a slash and a suffix. `123/OPERATION_TYPE_BUY` owns
    * `123/OPERATION_TYPE_BUY/USD`, and not `123/OPERATION_TYPE_BUY_CARD`.
    */
  def owns(operationRef: OperationRef): Boolean = {
    val own = ref.value
    val candidate = operationRef.value
    candidate == own || candidate.startsWith(own + TcsPortfolioOperation.RefSeparator)
  }
}

object TcsPortfolioOperation {
  private val RefSeparator = "/"
}
