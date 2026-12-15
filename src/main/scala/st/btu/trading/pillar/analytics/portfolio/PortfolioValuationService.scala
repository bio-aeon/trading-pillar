package st.btu.trading.pillar.analytics.portfolio

import st.btu.trading.pillar.models.domain.AccountId

import java.time.LocalDate

/** Values holdings and cash in an account's reporting currency. */
trait PortfolioValuationService[F[_]] {

  /** Returns a valuation point per calendar day in the inclusive range, or an empty series if `to`
    * precedes `from`.
    */
  def dailySeries(accountId: AccountId, from: LocalDate, to: LocalDate): F[ValuationSeries]

  /** Returns open holdings and cash through `date`, using that date's price lookback. */
  def positionsAsOf(accountId: AccountId, date: LocalDate): F[PositionSnapshot]
}

/** Valuation capabilities for building an account's reporting history. */
object PortfolioValuationService {

  /** Values an account from its complete retained ledger for publication of a reporting history. */
  trait Reporting[F[_]] extends PortfolioValuationService[F] {

    /** Returns an in-memory report for the inclusive range, with market data shared between daily
      * values and snapshots. Snapshots are ordered by date and dates outside the range are ignored.
      * The report is empty when `to` precedes `from`.
      */
    def report(
      accountId: AccountId,
      from: LocalDate,
      to: LocalDate,
      snapshotDates: Set[LocalDate]
    ): F[PortfolioValuationReport]
  }
}
