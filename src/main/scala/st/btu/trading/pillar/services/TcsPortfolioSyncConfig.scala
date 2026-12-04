package st.btu.trading.pillar.services

import st.btu.trading.pillar.models.domain.{Currency, Figi}
import st.btu.trading.pillar.models.tcs

import scala.concurrent.duration.FiniteDuration

/** What differs between deployments in how an account's Tinkoff operations are synced.
  *
  * @param initialYearsAgo
  *   how far back the first sync of an account with no stored operation reaches, in years
  * @param rereadWindow
  *   how far back every sync reads the account's operations again, so that an operation Tinkoff
  *   reports late, or changes after the sync passed it, is fetched and stored again
  * @param currencyInstruments
  *   the currency each of Tinkoff's currency instruments stands for, by FIGI, so that a buy or sell
  *   of one is recorded as a conversion between two currencies; by default the ones this library
  *   knows, [[st.btu.trading.pillar.models.tcs.CurrencyInstruments]]
  */
final case class TcsPortfolioSyncConfig(
  initialYearsAgo: Int,
  rereadWindow: FiniteDuration,
  currencyInstruments: Map[Figi, Currency] = tcs.CurrencyInstruments
)
