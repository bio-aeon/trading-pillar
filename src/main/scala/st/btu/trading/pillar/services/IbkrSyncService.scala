package st.btu.trading.pillar.services

import st.btu.trading.pillar.models.ibkr.IbkrOpenPositions

/** Brings the stored statement rows of one IB account up to date. */
trait IbkrSyncService[F[_]] {

  /** Reads the account's available statements through the day before today in the statement zone,
    * window by window in date order. It records each statement's rows with their translations and
    * the instruments it describes before reading the next.
    *
    * With no row stored, the first window starts on `IbkrSyncConfig.historyStart`, but never before
    * the earliest date IB keeps (`IbkrSyncConfig.earliestHistory`); with rows stored, it starts the
    * configured number of days before the latest stored report date. A window that IB cannot
    * generate is read again as two halves, down to a single day.
    *
    * At the first unavailable window ending after the latest due weekday, including a split window
    * before the final planned window, the sync tries earlier end dates. A weekday's report is due
    * at 05:00 Eastern Time the following day, independently of the statement zone. The sync defers
    * newer dates only if an actual statement covers the latest due weekday; later passes catch up.
    * A successful response whose statement ends before that weekday is unexpected.
    *
    * A window that has corporate action rows interprets them together with the corporate action
    * legs stored earlier, and records those again with its own, so that a leg stored earlier takes
    * up what the window adds. The corporate actions that could not be read for certain are raised
    * as the system alert `ibkr-corporate-actions:<account id>`, once for each.
    *
    * @return
    *   the positions the statement of the last window read reports as open at the end of the last
    *   day that statement covers, or `None` when no window was read; a failed `F` when a statement
    *   cannot be read, when it is not the configured account's, or when one of its rows cannot be
    *   translated
    */
  def sync: F[Option[IbkrOpenPositions]]

  /** Records every row stored for the account again, each with its translation, which replaces the
    * stored translations and leaves the stored rows as they are. It brings the translations up to
    * date after a change to how rows are translated, and raises the alert for the corporate actions
    * that could not be read for certain, as `sync` does.
    */
  def rebuildTranslations: F[Unit]
}
