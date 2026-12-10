package st.btu.trading.pillar.processes

import scala.concurrent.duration.FiniteDuration

/** Controls the analytics schedule and the range of valuations it recomputes. */
final case class AnalyticsConfig(
  interval: FiniteDuration,
  recomputeDays: Int,
  startup: AnalyticsStartup = AnalyticsStartup.TrailingWindow
)

/** The valuation history to recompute on the first successful run for each account. */
enum AnalyticsStartup {

  /** Recompute the trailing window on every run. */
  case TrailingWindow

  /** Rebuild from the first stored valuation in the performance window, then resume rolling. */
  case RebuildHistory
}
