package st.btu.trading.pillar.analytics.portfolio

import st.btu.trading.pillar.models.domain.Currency
import st.btu.trading.pillar.models.market.{Source, Ticker}

import java.time.LocalDate

/** The first date a nonzero amount lacked a usable rate from `currency` to the reporting currency.
  */
final case class MissingValuationRate(currency: Currency, ticker: Ticker, date: LocalDate)

/** One amount converted using a stored close. The rate is in reporting currency per source unit. */
final case class ValuationRateSample(
  currency: Currency,
  ticker: Ticker,
  source: Source,
  valuedOn: LocalDate,
  barDate: LocalDate,
  rate: BigDecimal,
  amount: BigDecimal
) {

  /** The amount in reporting currency. */
  def converted: BigDecimal = amount * rate
}

/** Daily values and requested holdings snapshots calculated from the same history.
  *
  * `missingRates` identifies the first failed conversion per currency. `rateSamples` shows one
  * actual conversion per foreign currency on the latest date a nonzero amount was converted. Both
  * lists are ordered by currency.
  */
final case class PortfolioValuationReport(
  series: ValuationSeries,
  snapshots: Vector[PositionSnapshot],
  missingRates: Vector[MissingValuationRate],
  rateSamples: Vector[ValuationRateSample]
)
