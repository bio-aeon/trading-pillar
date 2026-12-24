package st.btu.trading.pillar.strategy.backtest

import cats.Show
import tofu.logging.Loggable

package object futures {

  private[futures] val RiskPointValueField = "risk point value"

  /** The exchange's symbol for one futures maturity, independent of any broker ticker. */
  opaque type FuturesExchangeSymbol = String

  /** Constructs and displays futures symbols as published by the exchange. */
  object FuturesExchangeSymbol {

    /** Wraps the symbol without changing its spelling. */
    def apply(value: String): FuturesExchangeSymbol = value

    extension (symbol: FuturesExchangeSymbol) {

      /** Returns the exchange symbol. */
      def value: String = symbol
    }

    /** Displays the exchange symbol. */
    implicit val show: Show[FuturesExchangeSymbol] = Show.catsShowForString

    /** Logs the exchange symbol. */
    implicit val loggable: Loggable[FuturesExchangeSymbol] = Loggable.stringValue
  }

  /** The exchange board on which futures prices were observed. */
  opaque type FuturesBoard = String

  /** Constructs and displays exchange board codes for futures. */
  object FuturesBoard {

    /** Wraps the exchange board code without normalising it. */
    def apply(value: String): FuturesBoard = value

    extension (board: FuturesBoard) {

      /** Returns the exchange board code. */
      def value: String = board
    }

    /** Displays the exchange board code. */
    implicit val show: Show[FuturesBoard] = Show.catsShowForString

    /** Logs the exchange board code. */
    implicit val loggable: Loggable[FuturesBoard] = Loggable.stringValue
  }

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
