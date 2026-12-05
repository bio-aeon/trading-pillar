package st.btu.trading.pillar.models.tcs

import st.btu.trading.pillar.models.domain.{Currency, Figi}
import st.btu.trading.pillar.models.market.Ticker

/** A security or futures contract a Tinkoff account holds, as Tinkoff reports it.
  *
  * @param ticker
  *   Tinkoff's ticker for the instrument, when it gives one
  * @param quantity
  *   the units held, those blocked by open orders included
  */
final case class TcsPosition(figi: Figi, ticker: Option[Ticker], quantity: BigDecimal)

/** What a Tinkoff account holds, as Tinkoff reports it.
  *
  * @param instruments
  *   the securities and futures contracts it holds
  * @param money
  *   the money in each currency, the part blocked by open orders included
  * @param limitsLoading
  *   whether Tinkoff is still loading the account's limits, while which its figures may be
  *   incomplete
  */
final case class TcsPositions(
  instruments: List[TcsPosition],
  money: Map[Currency, BigDecimal],
  limitsLoading: Boolean
)
