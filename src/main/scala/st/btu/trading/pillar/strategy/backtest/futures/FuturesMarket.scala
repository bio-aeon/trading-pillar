package st.btu.trading.pillar.strategy.backtest.futures

import io.circe.{Codec, Decoder, Encoder}
import st.btu.trading.pillar.models.domain.{Currency, InstrumentKey}
import st.btu.trading.pillar.models.market.Ticker

import java.time.{Instant, LocalDate, YearMonth}
import scala.annotation.targetName

/** Selects either one physical maturity or a rolling family in a pinned dataset. */
enum FuturesSelection {
  case Contract(key: InstrumentKey)
  case Chain(family: FuturesFamily, rollLead: Int)
}

/** A dated trading and settlement schedule with archived information cutoffs in UTC.
  *
  * `paymentAt` is the cash session for previously accrued obligations. `dueOn` is the trading date
  * on which this day's new obligations settle.
  */
final case class FuturesSession(
  date: LocalDate,
  openAt: Instant,
  paymentAt: Instant,
  decisionAt: Instant,
  dueOn: LocalDate
)

/** A cash-settled maturity with its exchange symbol, broker key and effective specifications. */
final case class FuturesContract(
  key: InstrumentKey,
  ticker: Ticker,
  exchangeSymbol: String,
  board: String,
  maturity: YearMonth,
  firstTrade: LocalDate,
  lastTrade: LocalDate,
  finalPayment: LocalDate,
  terms: Vector[FuturesContractTerms]
)

/** Terms in effect on the inclusive interval, published before they could affect a fill.
  *
  * `nominalTick` is in the quote currency and already includes the contract lot. The clearing
  * convention of this simulator settles in RUB.
  */
final case class FuturesContractTerms(
  from: LocalDate,
  to: LocalDate,
  knownAt: Instant,
  priceStep: BigDecimal,
  nominalTick: BigDecimal,
  quoteCurrency: Currency,
  lot: BigDecimal,
  rule: String
)

/** Constructs dated terms from a catalogue currency code. */
object FuturesContractTerms {

  /** Normalises the provider's quote currency before constructing the terms. */
  @targetName("applyCurrencyCode")
  def apply(
    from: LocalDate,
    to: LocalDate,
    knownAt: Instant,
    priceStep: BigDecimal,
    nominalTick: BigDecimal,
    quoteCurrency: String,
    lot: BigDecimal,
    rule: String
  ): FuturesContractTerms =
    FuturesContractTerms(
      from,
      to,
      knownAt,
      priceStep,
      nominalTick,
      Currency(quoteCurrency),
      lot,
      rule
    )
}

/** The exchange settlement and the exact RUB tick used to compute that day's cash P&L. */
final case class FuturesClearingInput(settlement: BigDecimal, rubTickValue: BigDecimal)

/** One raw exchange OHLCV record, optionally carrying settlement for a scored trading day. */
final case class FuturesRawBar(
  contract: InstrumentKey,
  date: LocalDate,
  open: BigDecimal,
  high: BigDecimal,
  low: BigDecimal,
  close: BigDecimal,
  volume: Long,
  clearing: Option[FuturesClearingInput]
)

/** One immutable daily archive. Bounds include exchange closures. Session rows beyond them can
  * define roll and payment dates. The calendar label identifies the published schedule and records
  * the retrospective assumption when a contemporaneous calendar is unavailable.
  */
final case class FuturesMarket(
  family: FuturesFamily,
  coveredFrom: LocalDate,
  coveredTo: LocalDate,
  calendar: String,
  sessions: Vector[FuturesSession],
  contracts: Vector[FuturesContract],
  bars: Vector[FuturesRawBar],
  unlistedQuarters: Set[YearMonth] = Set.empty
)

/** A dated client margin scenario, quoted in RUB per contract on an inclusive interval. */
final case class FuturesReserve(
  contract: InstrumentKey,
  from: LocalDate,
  to: LocalDate,
  knownAt: Instant,
  rub: BigDecimal
)

/** Determines the prior clearing evidence an opening order may use. */
enum FuturesOpeningRisk {

  /** Requires a previous clearing for the traded maturity. */
  case RequireContractClearing

  /** On the listing day, accepts an agreed prior fixing from compatible listed maturities. */
  case AllowCompatiblePriorFixing
}

/** Provides the funding profile's stored representation of the opening risk policy. */
object FuturesOpeningRisk {

  /** Persists the policy as the boolean that enables a compatible fixing on the listing day. */
  implicit val codecForFuturesOpeningRisk: Codec[FuturesOpeningRisk] =
    Codec.from(
      Decoder.decodeBoolean.map {
        case false => RequireContractClearing
        case true => AllowCompatiblePriorFixing
      },
      Encoder.encodeBoolean.contramap {
        case RequireContractClearing => false
        case AllowCompatiblePriorFixing => true
      }
    )
}

/** Frozen execution scenario.
  *
  * Cash amounts must be whole kopecks. The fee applies to each contract on each fill side. The
  * prior fixing policy applies only on the contract's first trading day.
  */
final case class FuturesProfile(
  name: String,
  initialRub: BigDecimal,
  contractCap: Long,
  feeRub: BigDecimal,
  slippageTicks: Int,
  reserves: Vector[FuturesReserve],
  allowPriorFixingForNewListing: FuturesOpeningRisk = FuturesOpeningRisk.RequireContractClearing
)

/** Inclusive scoring dates and an optional first signal date for reproducible comparisons. */
final case class FuturesRange(from: LocalDate, to: LocalDate, anchor: Option[LocalDate] = None)

/** Adjusted signal OHLCV from the active physical maturity. Quoted prices may be signed. */
final case class FuturesSignalBar(
  date: LocalDate,
  contract: InstrumentKey,
  open: BigDecimal,
  high: BigDecimal,
  low: BigDecimal,
  close: BigDecimal,
  volume: Long,
  offset: BigDecimal
)

/** Latest completed signal history and the simulated position and funds at decision time. */
final case class FuturesDecision(
  logicalId: String,
  active: InstrumentKey,
  history: Vector[FuturesSignalBar],
  quantity: Long,
  entryDate: Option[LocalDate],
  equityRub: BigDecimal,
  availableRub: BigDecimal
)

/** An invalid request, insufficient history, or a dated gap in market and execution inputs. */
enum FuturesFailure(message: String) extends Exception(message) {
  case Invalid(reason: String) extends FuturesFailure(reason)
  case History(required: Int, available: Int)
      extends FuturesFailure(
        s"Strategy requires $required bars, $available available at first decision"
      )
  case Input(date: LocalDate, contract: InstrumentKey, field: String, reason: String)
      extends FuturesFailure(s"$date ${contract.id.value} $field - $reason")
  case InvalidIntent(date: LocalDate, contract: InstrumentKey, reason: String)
      extends FuturesFailure(s"$date ${contract.id.value} strategy intent - $reason")
}

private[futures] final case class FuturesLeg(
  raw: FuturesRawBar,
  terms: FuturesContractTerms,
  clearing: FuturesClearingInput,
  previousPointValue: Option[BigDecimal],
  reserveRub: BigDecimal
)

private[futures] final case class FuturesTradingDay(
  session: FuturesSession,
  signal: FuturesSignalBar,
  active: FuturesLeg,
  outgoing: Option[FuturesLeg],
  atCutoff: Boolean,
  feeKopecks: BigInt,
  slippage: Int
)

/** A validated slice of the archive prepared for a particular selector and execution profile.
  * Preparation is shared by repeated simulations with the same warm-up anchor.
  *
  * @param logicalId
  *   exchange symbol of a single maturity or catalogue code of the rolling family
  * @param range
  *   inclusive scoring dates
  * @param anchor
  *   first signal date, which can precede the scoring dates to warm up the strategy
  * @param calendar
  *   label of the archived exchange schedule
  * @param profile
  *   frozen funding and execution scenario
  */
final class FuturesPlan private[futures] (
  val logicalId: String,
  val range: FuturesRange,
  val anchor: LocalDate,
  val calendar: String,
  val profile: FuturesProfile,
  private[futures] val warmup: Vector[FuturesSignalBar],
  private[futures] val days: Vector[FuturesTradingDay]
)
