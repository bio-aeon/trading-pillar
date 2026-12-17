package st.btu.trading.pillar.strategy.backtest

import cats.Show
import tofu.logging.Loggable

package object futures {

  private[futures] val RiskPointValueField = "risk point value"

  /** Identifies an exchange contract family independently of any individual maturity. */
  opaque type FuturesFamily = String

  /** Constructs and displays exchange contract family codes. */
  object FuturesFamily {

    /** Wraps the family code used by the market catalogue. */
    def apply(value: String): FuturesFamily = value

    extension (id: FuturesFamily) {

      /** Returns the catalogue code. */
      def value: String = id
    }

    /** Displays the catalogue code. */
    implicit val show: Show[FuturesFamily] = Show.catsShowForString

    /** Logs the catalogue code. */
    implicit val loggable: Loggable[FuturesFamily] = Loggable.stringValue
  }
}
