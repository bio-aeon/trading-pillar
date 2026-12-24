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
  * `dueOn` is the trading date on which new obligations settle. `paymentAt` starts the main cash
  * session. A same-day schedule can also post an interim mark at `interimAt`.
  */
final case class FuturesSession(
  date: LocalDate,
  openAt: Instant,
  paymentAt: Instant,
  decisionAt: Instant,
  dueOn: LocalDate,
  interimAt: Option[Instant] = None
) {

  /** Checks the sequence of clearing phases, including immediate payment of interim marks. */
  def validTiming: Boolean =
    openAt.isBefore(paymentAt) && paymentAt.isBefore(decisionAt) && !dueOn.isBefore(date) &&
      interimAt.forall(at => dueOn == date && openAt.isBefore(at) && at.isBefore(paymentAt))

  /** A same-day clearing can end exactly at the start of the next evening session. */
  def precedes(next: FuturesSession): Boolean =
    decisionAt.isBefore(next.openAt) || (dueOn == date && decisionAt == next.openAt)
}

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

/** Identifies the source of an interim settlement price. */
enum FuturesSettlementOrigin {

  /** The published clearing price. */
  case Official

  /** A completed minute bar with its UTC start, traded volume and source SHA-256 digest. */
  case EstimatedMinuteClose(startAt: Instant, volume: Long, sourceSha256: String)
}

/** The interim settlement in quote units, its price provenance and its independently fixed RUB
  * value per tick.
  */
final case class FuturesInterimClearing(
  settlement: BigDecimal,
  rubTickValue: BigDecimal,
  origin: FuturesSettlementOrigin = FuturesSettlementOrigin.Official
)

/** The main settlement and exact RUB tick for the entire day's P&L. An interim payment is credited
  * against that total at the main clearing.
  */
final case class FuturesClearingInput(
  settlement: BigDecimal,
  rubTickValue: BigDecimal,
  interim: Option[FuturesInterimClearing] = None
)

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

/** Exchange listing and quotation units for a maturity used to warm a strategy's signals. */
final case class FuturesWarmupContract(
  exchangeSymbol: FuturesExchangeSymbol,
  board: FuturesBoard,
  maturity: YearMonth,
  firstTrade: LocalDate,
  lastTrade: LocalDate,
  priceStep: BigDecimal,
  nominalTick: BigDecimal,
  quoteCurrency: Currency,
  lot: BigDecimal
)

/** One price-only observation identified by exchange trading date and maturity. */
final case class FuturesWarmupBar(
  maturity: YearMonth,
  date: LocalDate,
  open: BigDecimal,
  high: BigDecimal,
  low: BigDecimal,
  close: BigDecimal,
  volume: Long
)

/** Raw prices and exchange trading dates before the archive's scoring coverage. Trading dates and
  * closures together cover every date through the day before scoring coverage starts.
  */
final case class FuturesWarmupHistory(
  calendar: String,
  sessions: Vector[LocalDate],
  closedDates: Vector[LocalDate],
  contracts: Vector[FuturesWarmupContract],
  bars: Vector[FuturesWarmupBar]
)

/** One immutable daily archive. Scoring bounds include exchange closures and separate price-only
  * history can supply earlier strategy inputs. Session rows beyond the scoring bounds can define
  * roll and payment dates. The calendar label identifies the published or retrospective schedule.
  */
final case class FuturesMarket(
  family: FuturesFamily,
  coveredFrom: LocalDate,
  coveredTo: LocalDate,
  calendar: String,
  sessions: Vector[FuturesSession],
  contracts: Vector[FuturesContract],
  bars: Vector[FuturesRawBar],
  unlistedQuarters: Set[YearMonth] = Set.empty,
  warmup: Option[FuturesWarmupHistory] = None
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

/** Latest completed signal history and the simulated position and funds at decision time.
  * `historicalWarmup` contains adjusted exchange observations preceding the broker-keyed `history`.
  */
final case class FuturesDecision(
  logicalId: String,
  active: InstrumentKey,
  history: Vector[FuturesSignalBar],
  quantity: Long,
  entryDate: Option[LocalDate],
  equityRub: BigDecimal,
  availableRub: BigDecimal,
  historicalWarmup: Vector[FuturesWarmupBar] = Vector.empty
) {

  /** Returns the adjusted closes in trading-date order through the current decision. */
  def signalCloses: Vector[BigDecimal] = historicalWarmup.map(_.close) ++ history.map(_.close)
}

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
  private[futures] val days: Vector[FuturesTradingDay],
  private[futures] val historicalWarmup: Vector[FuturesWarmupBar] = Vector.empty
)
