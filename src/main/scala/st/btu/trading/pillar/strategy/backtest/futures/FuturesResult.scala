package st.btu.trading.pillar.strategy.backtest.futures

import st.btu.trading.pillar.models.domain.InstrumentKey
import st.btu.trading.pillar.strategy.StrategyId

import java.math.RoundingMode
import java.time.LocalDate

/** Terminal trading state. An exit pending at the cutoff still has open exposure. */
enum FuturesStatus(val value: String) {
  case Completed extends FuturesStatus("completed")
  case ExitPending extends FuturesStatus("exit_pending")
  case Insolvent extends FuturesStatus("insolvent")
}

/** A simulated fill side. Quantities are always positive whole contracts. */
enum FuturesSide {
  case Buy, Sell
}

/** Classifies fills independently of any explanation supplied by the strategy. */
enum FuturesFillCause(val value: String) {
  case Strategy extends FuturesFillCause("strategy")
  case Roll extends FuturesFillCause("scheduled_roll")
  case MarginLiquidation extends FuturesFillCause("margin_liquidation")
  case MaturityCutoff extends FuturesFillCause("maturity_cutoff")
}

/** The position after clearing with all remaining contracts marked at the settlement. */
final case class FuturesHolding(
  contract: InstrumentKey,
  quantity: Long,
  entryDate: LocalDate,
  settlement: BigDecimal,
  pointValue: BigDecimal
)

/** A fill with the actual raw opening reference, adverse ticks, fee and optional roll date. */
final case class FuturesFill(
  contract: InstrumentKey,
  side: FuturesSide,
  quantity: Long,
  rawOpen: BigDecimal,
  price: BigDecimal,
  feeRub: BigDecimal,
  roll: Option[LocalDate],
  reason: String,
  cause: FuturesFillCause = FuturesFillCause.Strategy
)

/** Variation margin or a commission. A payable has a negative amount. */
enum FuturesCashKind {
  case VariationMargin, Fee
}

/** A dated obligation or receivable, kept until the corresponding cash session. */
final case class FuturesCashFlow(
  contract: InstrumentKey,
  kind: FuturesCashKind,
  occurredOn: LocalDate,
  dueOn: LocalDate,
  amountRub: BigDecimal
)

/** A group of contracts sharing the same two marks in one clearing. `interimRub` is the signed
  * amount already posted for the entire group, in rubles.
  */
final case class FuturesMark(
  quantity: Long,
  reference: BigDecimal,
  end: BigDecimal,
  fromRub: BigDecimal,
  toRub: BigDecimal,
  interimRub: BigDecimal = 0
) {

  /** Returns the signed amount still due for this group at the current clearing, in RUB. */
  def variationRub: BigDecimal =
    FuturesMoney.rub(
      (FuturesMoney.kopecks(toRub) - FuturesMoney.kopecks(fromRub)) * quantity -
        FuturesMoney.kopecks(interimRub)
    )
}

/** The phase that committed a still-open position to liquidation. */
enum FuturesCallTrigger {
  case ReserveChange, OpeningGap, Clearing

  /** An interim shortfall requires liquidation at the next open even if the main clearing restores
    * sufficient funds.
    */
  case InterimClearing
}

/** The reason an actionable order did not result in a fill. */
enum FuturesSkipReason {
  case Margin, RollMarginShortfall, RollInProgress, FlatExit, NoCapacity
  case MandatoryExit, FinalBar
}

/** The simulated state that prevented asking the strategy for a decision. */
enum FuturesDecisionBlock {
  case MarginCall, Insolvent, Cutoff, InsufficientFunds
}

/** One auditable event inside a trading day. */
enum FuturesEventDetail {
  case Switch(from: InstrumentKey, to: InstrumentKey, offset: BigDecimal)
  case Decision(intent: FuturesIntent)
  case DecisionSuppressed(contract: InstrumentKey, reason: FuturesDecisionBlock)
  case Fill(value: FuturesFill)
  case Skip(
    contract: InstrumentKey,
    reason: FuturesSkipReason,
    requested: Option[Long],
    shortfallRub: Option[BigDecimal]
  )
  case CashPosted(value: FuturesCashFlow)
  case Clearing(value: FuturesCashFlow, pointValue: BigDecimal, marks: Vector[FuturesMark])
  case MarginCall(trigger: FuturesCallTrigger, shortfallRub: BigDecimal)
}

/** Events carry the trading date and are emitted in simulation order. */
final case class FuturesEvent(date: LocalDate, detail: FuturesEventDetail)

/** Clearing equity and cash view for one trading date. The holding has no principal value. */
final case class FuturesEquityPoint(
  date: LocalDate,
  equityRub: BigDecimal,
  settledRub: BigDecimal,
  availableRub: BigDecimal,
  reservedRub: BigDecimal,
  unsettledVmRub: BigDecimal,
  unsettledFeesRub: BigDecimal,
  holding: Option[FuturesHolding]
)

/** Performance and execution attribution for the scored portion of a simulation.
  *
  * @param estimatedMarks
  *   number of distinct contract and trading date pairs whose estimated price marked open positions
  *   at interim clearing
  */
final case class FuturesMetrics(
  netRub: BigDecimal,
  totalReturn: Option[BigDecimal],
  annualizedReturn: Option[BigDecimal],
  sharpe: Option[BigDecimal],
  maxDrawdown: Option[BigDecimal],
  variationRub: BigDecimal,
  feesRub: BigDecimal,
  maxCollateralRub: BigDecimal,
  fills: Int,
  switches: Int,
  rolls: Int,
  skips: Int,
  marginCalls: Int,
  forcedExits: Int,
  failedReplacements: Int,
  winRate: Option[BigDecimal],
  estimatedMarks: Int = 0
)

/** A minute close used to mark open contracts at interim clearing, with its source observation. The
  * settlement is in raw quotation units.
  */
final case class FuturesEstimatedSettlement(
  date: LocalDate,
  contract: InstrumentKey,
  settlement: BigDecimal,
  origin: FuturesSettlementOrigin.EstimatedMinuteClose
)

/** Complete result of one deterministic futures simulation.
  *
  * @param estimatedSettlements
  *   estimates used to mark open exposure in clearing order, once per contract and trading date
  */
final case class FuturesResult(
  strategyId: StrategyId,
  parameters: Map[String, String],
  logicalId: String,
  anchor: LocalDate,
  calendar: String,
  status: FuturesStatus,
  metrics: FuturesMetrics,
  curve: Vector[FuturesEquityPoint],
  events: Vector[FuturesEvent],
  outstanding: Vector[FuturesCashFlow],
  estimatedSettlements: Vector[FuturesEstimatedSettlement] = Vector.empty
) {

  /** Returns the original funding deficit behind a mandatory exit left outstanding. */
  def exitShortfallRub: Option[BigDecimal] =
    Option
      .when(status == FuturesStatus.ExitPending)(events.reverseIterator.collectFirst {
        case FuturesEvent(_, FuturesEventDetail.MarginCall(_, amount)) => amount
      })
      .flatten
}

private[futures] object FuturesMoney {
  private val RubScale = 2
  private val PointScale = 5
  private val HalfUp = RoundingMode.HALF_UP

  def isCash(value: BigDecimal): Boolean = value.bigDecimal.stripTrailingZeros.scale <= RubScale

  def kopecks(value: BigDecimal): BigInt =
    BigInt(value.bigDecimal.movePointRight(RubScale).toBigIntegerExact)

  def rub(value: BigInt): BigDecimal = BigDecimal(value, RubScale)

  def point(tick: BigDecimal, step: BigDecimal): BigDecimal =
    BigDecimal(tick.bigDecimal.divide(step.bigDecimal, PointScale, HalfUp))

  def mark(price: BigDecimal, pointValue: BigDecimal): BigInt =
    kopecks(BigDecimal(price.bigDecimal.multiply(pointValue.bigDecimal).setScale(RubScale, HalfUp)))
}
