package st.btu.trading.pillar.storages

import st.btu.trading.pillar.models.market.{Bar, Source, SourceSetting, Ticker}

import java.time.LocalDate

/** Persisted daily OHLCV bars. */
trait PriceHistoryStorage[F[_]] {

  /** The date of `ticker`'s most recent stored bar from `source`, or `None` if there isn't one. */
  def lastBarDate(ticker: Ticker, source: Source): F[Option[LocalDate]]

  /** `ticker`'s bars from `source` between `from` and `to`. */
  def bars(ticker: Ticker, source: Source, from: LocalDate, to: LocalDate): F[List[Bar]]

  /** The most recent `limit` bars for `ticker` from `source`, chronological. */
  def latestBars(ticker: Ticker, source: Source, limit: Int): F[List[Bar]]

  /** Inserts or updates `bars`.
    *
    * @return
    *   the number of rows written
    */
  def upsertBars(bars: List[Bar]): F[Int]
}

object PriceHistoryStorage {

  /** Reads and writes bars with the exact source, board or symbol that produced them. */
  trait WithOrigin[F[_]] extends WithPrecedingBar[F] {

    /** The latest bar date at this origin, excluding bars of unknown origin. */
    def lastBarDateAtOrigin(ticker: Ticker, origin: SourceSetting): F[Option[LocalDate]]

    /** The inclusive range and latest earlier bar at this origin, ordered by date. */
    def barsWithPrecedingBarAtOrigin(
      ticker: Ticker,
      origin: SourceSetting,
      from: LocalDate,
      to: LocalDate
    ): F[List[Bar]]

    /** Stores bars with their exact origin, returning the number of rows written. */
    def upsertBarsAtOrigin(origin: SourceSetting, bars: List[Bar]): F[Int]
  }

  /** Reads a range together with its preceding retained bar. */
  trait WithPrecedingBar[F[_]] extends PriceHistoryStorage[F] {

    /** Returns the inclusive range and the latest strictly earlier bar, in chronological order. */
    def barsWithPrecedingBar(
      ticker: Ticker,
      source: Source,
      from: LocalDate,
      to: LocalDate
    ): F[List[Bar]]
  }
}
