package st.btu.trading.pillar.strategy.backtest.futures

import st.btu.trading.pillar.strategy.{ParameterizedStrategy, StrategyId}
import st.btu.trading.pillar.strategy.reference.MovingAverageCrossover

/** A deterministic strategy that decides on a logical futures position at each close. */
trait FuturesStrategy {

  /** Stable identifier requested by the caller. */
  def id: StrategyId

  /** Number of signal bars needed before the first decision. */
  def warmupBars: Int

  /** Effective parameters recorded with the run. */
  def parameters: Map[String, String]

  /** Whether this strategy accepts zero and negative signal prices. */
  def supportsSignedPrices: Boolean

  /** Whether the strategy consumes historical prices without broker instrument identities. */
  def supportsPriceOnlyWarmup: Boolean = false

  /** Returns the intent to execute at the next opening. */
  def decide(context: FuturesDecision): FuturesIntent
}

/** Builds a fresh futures strategy for each simulation. */
trait FuturesStrategyFactory {

  /** Stable identifier used to select this factory. */
  def id: StrategyId

  /** Version of the strategy implementation recorded with a run. */
  def version: String

  /** Builds a strategy or returns a human-readable parameter error. */
  def build(overrides: Map[String, String]): Either[String, FuturesStrategy]
}

/** An instruction on the logical position, resolved against the active contract at execution. */
enum FuturesIntent {

  /** Leaves the position unchanged. */
  case Hold(reason: String)

  /** Adds the given positive number of contracts. */
  case Add(quantity: Long, reason: String)

  /** Adds as many contracts as the account's limits allow. */
  case Capacity(reason: String)

  /** Reduces the position by up to the given positive number of contracts. */
  case Reduce(quantity: Long, reason: String)

  /** Closes the entire position. */
  case Exit(reason: String)
}

/** Builds a long-only moving-average crossover strategy for futures simulations. */
final class FuturesMovingAverageCrossoverFactory(val id: StrategyId, fast: Int, slow: Int)
    extends FuturesStrategyFactory {
  require(
    fast > 0 && fast < slow && slow < Int.MaxValue,
    "fast must be positive and less than slow, and slow must be below Int.MaxValue"
  )

  val version: String = "1"

  def build(overrides: Map[String, String]): Either[String, FuturesStrategy] =
    for {
      _ <- ParameterizedStrategy.checkKnownKeys(
        overrides,
        Set(MovingAverageCrossover.FastKey, MovingAverageCrossover.SlowKey)
      )
      nextFast <- overrides
        .get(MovingAverageCrossover.FastKey)
        .fold[Either[String, Int]](Right(fast))(
          ParameterizedStrategy.parseInt(MovingAverageCrossover.FastKey, _)
        )
      nextSlow <- overrides
        .get(MovingAverageCrossover.SlowKey)
        .fold[Either[String, Int]](Right(slow))(
          ParameterizedStrategy.parseInt(MovingAverageCrossover.SlowKey, _)
        )
      _ <- Either.cond(
        nextFast > 0 && nextFast < nextSlow && nextSlow < Int.MaxValue,
        (),
        "fast must be positive and less than slow, and slow must be below Int.MaxValue"
      )
    } yield new FuturesMovingAverageCrossover(id, nextFast, nextSlow)
}

private final class FuturesMovingAverageCrossover(val id: StrategyId, fast: Int, slow: Int)
    extends FuturesStrategy {
  val warmupBars: Int = slow + 1
  val parameters: Map[String, String] = Map(
    MovingAverageCrossover.FastKey -> fast.toString,
    MovingAverageCrossover.SlowKey -> slow.toString
  )
  val supportsSignedPrices: Boolean = true
  override val supportsPriceOnlyWarmup: Boolean = true

  def decide(context: FuturesDecision): FuturesIntent = {
    val name = s"Moving Average Crossover ($fast/$slow)"
    MovingAverageCrossover.decision(context.signalCloses, fast, slow, context.quantity > 0) match {
      case Some(MovingAverageCrossover.Decision.Buy) =>
        FuturesIntent.Capacity(s"$name: fast SMA crossed above slow SMA")
      case Some(MovingAverageCrossover.Decision.Sell) =>
        FuturesIntent.Exit(s"$name: fast SMA crossed below slow SMA")
      case Some(MovingAverageCrossover.Decision.Hold) =>
        FuturesIntent.Hold(s"$name: no crossover")
      case None => FuturesIntent.Hold(s"$name: insufficient history")
    }
  }
}
