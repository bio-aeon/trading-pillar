package st.btu.trading.pillar.analytics.portfolio

import st.btu.trading.pillar.models.domain.{AccountId, InstrumentKey}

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

  /** Adds optional acquisition cost basis to retained-ledger valuation results. */
  trait CostBasisReporting[F[_]] extends Reporting[F] {

    /** Returns the snapshot with available cost basis per unit in each holding's currency. */
    def positionsWithCostBasis(
      accountId: AccountId,
      date: LocalDate
    ): F[PositionSnapshotWithCostBasis]

    /** Returns the report and available basis for the holdings in its requested snapshots. */
    def reportWithCostBasis(
      accountId: AccountId,
      from: LocalDate,
      to: LocalDate,
      snapshotDates: Set[LocalDate]
    ): F[PortfolioValuationReportWithCostBasis]
  }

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

/** A holdings snapshot and available per-unit basis in each holding's currency. */
final case class PositionSnapshotWithCostBasis(
  snapshot: PositionSnapshot,
  movingWeightedAverageCostBasis: Map[InstrumentKey, BigDecimal]
)

/** A valuation report and available per-unit basis for each requested snapshot date. */
final case class PortfolioValuationReportWithCostBasis(
  report: PortfolioValuationReport,
  movingWeightedAverageCostBasis: Map[LocalDate, Map[InstrumentKey, BigDecimal]]
)
