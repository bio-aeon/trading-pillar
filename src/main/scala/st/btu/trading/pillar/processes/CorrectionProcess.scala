package st.btu.trading.pillar.processes

import fs2.Stream

/** Keeps the operations of the owner's corrections up to date in every account. */
trait CorrectionProcess[F[_]] {

  /** Records the corrections of every account once an interval, for as long as the stream runs. */
  def run: Stream[F, Unit]
}
