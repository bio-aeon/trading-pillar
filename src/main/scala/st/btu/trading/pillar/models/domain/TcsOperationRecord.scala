package st.btu.trading.pillar.models.domain

/** A Tinkoff operation as received, paired with its translations into [[AccountOperation]]s: one,
  * or the two legs of a currency conversion. They are recorded together, the translations replacing
  * the ones recorded for the operation before.
  */
final case class TcsOperationRecord(
  operation: TcsPortfolioOperation,
  translations: List[AccountOperation]
)
