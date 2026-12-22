package st.btu.trading.pillar.models

import cats.Show
import st.btu.trading.pillar.models.domain.{Currency, Figi}

/** Tinkoff Invest identifier types: `X(value)` wraps a value unchecked and `x.value` unwraps it.
  */
package object tcs {

  /** Tinkoff's instrument type of a futures contract, in an operation and in an instrument record
    * alike.
    */
  private[pillar] val FuturesInstrumentType: String = "futures"

  private[pillar] val BondInstrumentType: String = "bond"

  /** Tinkoff's instrument type of an option, in an instrument record. */
  private[pillar] val OptionInstrumentType: String = "option"

  /** The currency each of Tinkoff's currency instruments stands for, by FIGI. A buy or sell of a
    * listed instrument is translated as a conversion into its currency; an instrument not listed,
    * such as a precious metal Tinkoff also sells as a currency, is translated as a holding.
    * `BBG0013HGFT4` is USD000UTSTOM, the dollar against the ruble.
    */
  val CurrencyInstruments: Map[Figi, Currency] = Map(Figi("BBG0013HGFT4") -> Currency("USD"))

  /** A Tinkoff Invest API token, the secret sent as the bearer token of every gRPC call. */
  opaque type Token = String

  object Token {
    def apply(value: String): Token = value
    extension (token: Token) def value: String = token
    implicit val show: Show[Token] = Show.catsShowForString
  }

  /** A Tinkoff brokerage account id: the account whose portfolio and operations are read. */
  opaque type BrokerAccountId = String

  object BrokerAccountId {
    def apply(value: String): BrokerAccountId = value
    extension (brokerAccountId: BrokerAccountId) def value: String = brokerAccountId
    implicit val show: Show[BrokerAccountId] = Show.catsShowForString
  }
}
