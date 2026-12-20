package st.btu.trading.pillar.tax

import cats.data.NonEmptyList
import cats.syntax.traverse.*
import st.btu.trading.pillar.analytics.Proportions
import st.btu.trading.pillar.analytics.portfolio.Holdings
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.market.Ticker
import st.btu.trading.pillar.strategy.indicators.Indicators.divide
import st.btu.trading.pillar.tax.Costs.{over, perUnit, plus, times}

import java.math.BigDecimal as JBigDecimal
import java.time.{LocalDate, ZoneOffset}
import java.time.temporal.ChronoUnit
import scala.math.BigDecimal.RoundingMode

/** Pure FIFO cost-basis engine over an account's executed operations. A buy, stock dividend or
  * reward that adds units opens a lot. Transfers in can open several reviewed acquisition lots. A
  * sell consumes the oldest open lots first and always produces exactly one `RealizedGain`. A
  * security transfer out consumes the oldest lots and realizes a gain when it has entered disposal
  * proceeds.
  *
  * A lot keeps its cost in the currencies it was paid in, and a sale reports the cost of the lots
  * it consumed in those currencies, for the report to convert on the day of the sale.
  *
  * Corporate actions carry the lots through: a split scales the lots of its instrument, a
  * conversion moves the lots of what was given up to what was received, a spin-off gives the new
  * instrument lots out of the parent's, and a stock dividend opens a lot at its market value. Lots
  * keep their acquisition dates through all of them.
  *
  * A future has no lots: its operations are left out, since its gain or loss is the variation
  * margin that `TaxReport` counts.
  */
object TaxLots {

  private val Zero = BigDecimal(0)

  // The kinds whose operations of one group take effect together, at the first of them.
  private val AppliedTogether: Set[OperationKind] =
    Set(OperationKind.Conversion, OperationKind.Spinoff)

  /** Matches `operations` into open lots and realized gains, FIFO per instrument, in one
    * chronological pass over every instrument of the account, so that a corporate action can move
    * lots from one instrument to another.
    *
    * @param tickerOf
    *   resolves an instrument to its ticker, for reporting only
    * @param allocations
    *   the share of a spin-off parent's cost that moves to each new instrument; a spin-off with no
    *   allocation for an instrument gives it none of the cost
    * @param transferCosts
    *   what the owner paid for the units of a transfer in, by the operation's `ref`: its lot costs
    *   that, in the currency of the cost, and is acquired on the day the cost gives where it gives
    *   one; a transfer in with none costs its own price
    * @param transferDisposals
    *   proceeds and optional disposal dates for executed transfers out, by operation ref; units are
    *   consumed at the transfer and the gain is dated by the disposal
    * @param futures
    *   the instruments that are futures: their operations open, consume and carry no lot, realize
    *   no gain and leave nothing unmatched, and their fees join no fee pool
    */
  def fifo(
    operations: List[AccountOperation],
    tickerOf: InstrumentKey => Option[Ticker],
    allocations: List[CorporateActionAllocation] = Nil,
    transferCosts: List[TransferCost] = Nil,
    futures: Set[InstrumentKey] = Set.empty,
    transferDisposals: List[TransferDisposal] = Nil
  ): LotLedger = {
    val ordered = orderedEntries(operations, futures)
    foldLots(
      ordered,
      stepsOf(ordered),
      tickerOf,
      allocations,
      transferCosts,
      transferDisposals,
      Map.empty
    )
  }

  /** Replays all operations of one account with reviewed acquisition lots. Each override must match
    * its eligible transfer rows and fully cover their units. Lots become available at the last
    * member in FIFO chronology, and their original acquisition dates determine FIFO order. An
    * invalid override returns an error before any lots are replayed.
    */
  def fifoWithTransferLots(
    operations: List[AccountOperation],
    tickerOf: InstrumentKey => Option[Ticker],
    transferLotOverrides: List[TransferLotOverride],
    allocations: List[CorporateActionAllocation] = Nil,
    transferCosts: List[TransferCost] = Nil,
    futures: Set[InstrumentKey] = Set.empty,
    transferDisposals: List[TransferDisposal] = Nil
  ): Either[TransferLotOverrideError, LotLedger] = {
    val ordered = orderedEntries(operations, futures)
    val steps = stepsOf(ordered)
    reviewedTransfers(steps.toVector, transferLotOverrides).map { lots =>
      foldLots(ordered, steps, tickerOf, allocations, transferCosts, transferDisposals, lots)
    }
  }

  private def orderedEntries(
    operations: List[AccountOperation],
    futures: Set[InstrumentKey]
  ): List[OnInstrument] =
    // One chronological order for the whole account: the operation's instant, then its ref as a
    // tiebreaker for same-instant operations.
    operations
      .filter(_.state == OperationState.Executed)
      .flatMap(op => op.instrument.filterNot(futures).map(OnInstrument(_, op)))
      .sortBy(entry => (entry.operation.occurredAt, entry.operation.ref.value))

  private def foldLots(
    ordered: List[OnInstrument],
    steps: List[Step],
    tickerOf: InstrumentKey => Option[Ticker],
    allocations: List[CorporateActionAllocation],
    transferCosts: List[TransferCost],
    transferDisposals: List[TransferDisposal],
    transferLots: Map[OperationRef, TransferLotApplication]
  ): LotLedger = {
    val basis = Basis.Fifo
    val fold =
      replayFold(ordered, allocations, transferCosts, transferDisposals, transferLots, basis)
    val end = steps.foldLeft(State.empty(basis))(fold(_, _))

    LotLedger(
      end.open.view.mapValues(_.map(_.taxLot)).toMap,
      end.realized.reverse
        .map(_.taxGain(tickerOf))
        .sortBy(rg => (rg.sellDate.toEpochDay, rg.instrument)),
      end.unmatched.filter { case (_, quantity) => quantity > Zero }
    )
  }

  private[tax] def movingWeightedAverage(
    operations: List[AccountOperation],
    currencyOf: InstrumentKey => Option[Currency],
    fxRate: (Currency, Currency, LocalDate) => Option[BigDecimal],
    through: LocalDate,
    snapshotDates: Set[LocalDate],
    allocations: List[CorporateActionAllocation],
    transferCosts: List[TransferCost],
    transferLotOverrides: List[TransferLotOverride],
    transferDisposals: List[TransferDisposal],
    futures: Set[InstrumentKey]
  ): Either[TransferLotOverrideError, MovingWeightedAverageCostBasis.Report] = {
    val ordered = orderedEntries(operations.filterNot(_.occurredOn.isAfter(through)), futures)
    val steps = stepsOf(ordered)
    val (completed, pending) = transferLotOverrides.partition(
      _.members.forall(member =>
        !LocalDate.ofInstant(member.occurredAt, ZoneOffset.UTC).isAfter(through)
      )
    )
    val deferred = pending.iterator
      .flatMap(_.members.toList)
      .map { member =>
        member.ref -> TransferLotApplication.EarlierMember
      }
      .toMap
    val basis = Basis.Moving(currencyOf, fxRate)
    reviewedTransfers(steps.toVector, completed).map { transfers =>
      val fold = replayFold(
        ordered,
        allocations,
        transferCosts,
        transferDisposals,
        deferred ++ transfers,
        basis
      )
      val dates = snapshotDates.toList.filterNot(_.isAfter(through)).sortBy(_.toEpochDay)
      val checkpoints = dates.foldLeft(
        Checkpoints(steps, ordered, State.empty(basis), Map.empty, Map.empty)
      )((before, date) => before.advance(date, fold, currencyOf))
      val end = checkpoints.steps.foldLeft(checkpoints.state)(fold(_, _))
      val sales = end.realized.reverse
        .filterNot(_.date.isAfter(through))
        .sortBy(sale => (sale.date.toEpochDay, sale.instrument))
        .map(sale => sale.movingDisposal(basis, currencyOf(sale.instrument)))
      MovingWeightedAverageCostBasis.Report(checkpoints.positions, sales, end.unallocatedDisposals)
    }
  }

  private final case class Checkpoints(
    steps: List[Step],
    entries: List[OnInstrument],
    state: State,
    held: Map[InstrumentKey, BigDecimal],
    positions: Map[LocalDate, Map[InstrumentKey, MovingWeightedAverageCostBasis.Position]]
  ) {
    def advance(
      date: LocalDate,
      fold: Fold,
      currencyOf: InstrumentKey => Option[Currency]
    ): Checkpoints = {
      val (due, later) = steps.span(step => !step.occursOn.isAfter(date))
      val (executed, future) = entries.span(entry => !entry.operation.occurredOn.isAfter(date))
      val asOf = due.foldLeft(state)(fold(_, _))
      val holdings = Holdings.after(held, executed.map(_.operation))
      val open = holdings.iterator
        .filter(_._2.signum > 0)
        .flatMap { case (instrument, quantity) =>
          currencyOf(instrument).map { currency =>
            val cost = asOf
              .lotsOf(instrument)
              .headOption
              .filter(_.quantity == quantity)
              .flatMap(_.unitCost.valueIn(currency))
            instrument -> MovingWeightedAverageCostBasis.Position(quantity, cost, currency)
          }
        }
        .toMap
      Checkpoints(later, future, asOf, holdings, positions.updated(date, open))
    }
  }

  private def replayFold(
    ordered: List[OnInstrument],
    allocations: List[CorporateActionAllocation],
    transferCosts: List[TransferCost],
    transferDisposals: List[TransferDisposal],
    transferLots: Map[OperationRef, TransferLotApplication],
    basis: Basis
  ): Fold =
    new Fold(
      FeePools.of(ordered),
      allocations,
      transferCosts.map(cost => cost.ref -> cost).toMap,
      transferDisposals.map(disposal => disposal.ref -> disposal).toMap,
      transferLots,
      basis
    )

  // An executed operation with the instrument it names.
  private final case class OnInstrument(instrument: InstrumentKey, operation: AccountOperation)

  private final case class Consumed(lot: ReplayLot, quantity: BigDecimal)

  // What the fold applies at one point of the chronology.
  private enum Step {

    // One operation, or one of a kind that takes effect together with its group but has none.
    case Single(entry: OnInstrument)

    // The operations of one group, dated by the first of them.
    case Group(date: LocalDate, legs: List[OnInstrument])

    def occursOn: LocalDate = this match {
      case Single(entry) => entry.operation.occurredOn
      case Group(date, _) => date
    }
  }

  private final case class TransferStep(entry: OnInstrument, index: Int)

  private enum TransferLotApplication {
    case EarlierMember
    case Open(lots: NonEmptyList[TransferAcquisitionLot])
  }

  private def reviewedTransfers(
    steps: Vector[Step],
    overrides: List[TransferLotOverride]
  ): Either[TransferLotOverrideError, Map[OperationRef, TransferLotApplication]] = {
    val refs = overrides.flatMap(_.members.toList.map(_.ref))
    val eligible = steps.iterator.zipWithIndex
      .collect {
        case (Step.Single(entry), index)
            if entry.operation.kind == OperationKind.SecurityIn && entry.operation.quantity > Zero =>
          entry.operation.ref -> TransferStep(entry, index)
      }
      .toList
      .groupMap(_._1)(_._2)

    refs.diff(refs.distinct).headOption match {
      case Some(ref) => Left(TransferLotOverrideError.RepeatedMember(ref))
      case None =>
        overrides
          .traverse { overrideLots =>
            reviewedMembers(overrideLots, eligible).flatMap { members =>
              reviewedLots(steps, overrideLots, members)
            }
          }
          .map(_.flatten.toMap)
    }
  }

  private def reviewedMembers(
    overrideLots: TransferLotOverride,
    eligible: Map[OperationRef, List[TransferStep]]
  ): Either[TransferLotOverrideError, NonEmptyList[TransferStep]] =
    overrideLots.members.traverse { member =>
      eligible.get(member.ref) match {
        case Some(found :: Nil) =>
          val entry = found.entry
          val op = entry.operation
          Either.cond(
            entry.instrument == overrideLots.instrument && op.quantity == member.quantity &&
              op.occurredAt == member.occurredAt,
            found,
            TransferLotOverrideError.ChangedMember(member.ref)
          )
        case _ => Left(TransferLotOverrideError.IneligibleMember(member.ref))
      }
    }

  private def reviewedLots(
    steps: Vector[Step],
    overrideLots: TransferLotOverride,
    members: NonEmptyList[TransferStep]
  ): Either[TransferLotOverrideError, List[(OperationRef, TransferLotApplication)]] = {
    val first = members.toList.minBy(_.index)
    val last = members.toList.maxBy(_.index)
    val firstOp = first.entry.operation
    val refs = overrideLots.members.toList.map(_.ref)
    val lots = overrideLots.lots.toList
    val validLots = lots.forall(lot =>
      lot.quantity.signum > 0 && lot.cost.signum >= 0 && lot.currency.value.trim.nonEmpty &&
        !lot.acquiredOn.isAfter(firstOp.occurredOn)
    )
    val sameAccount = members.forall(_.entry.operation.accountId == firstOp.accountId)
    val quantity = quantitySum(members.toList.iterator.map(_.entry.operation.quantity))
    val selected = refs.toSet
    val intervenes = steps.slice(first.index + 1, last.index).exists {
      case Step.Single(entry) =>
        entry.instrument == overrideLots.instrument && !selected(entry.operation.ref) &&
        changesLots(entry.operation)
      case Step.Group(_, legs) => legs.exists(_.instrument == overrideLots.instrument)
    }

    if (!sameAccount) Left(TransferLotOverrideError.IneligibleMember(firstOp.ref))
    else if (!validLots) Left(TransferLotOverrideError.InvalidLot(firstOp.ref))
    else if (quantitySum(lots.iterator.map(_.quantity)).compareTo(quantity) != 0)
      Left(TransferLotOverrideError.QuantityMismatch(firstOp.ref))
    else if (intervenes) Left(TransferLotOverrideError.InterveningOperation(firstOp.ref))
    else {
      val lastRef = last.entry.operation.ref
      val earlier = refs.filterNot(_ == lastRef).map(_ -> TransferLotApplication.EarlierMember)
      Right(earlier :+ (lastRef -> TransferLotApplication.Open(overrideLots.lots)))
    }
  }

  private def quantitySum(quantities: Iterator[BigDecimal]): JBigDecimal =
    quantities.foldLeft(JBigDecimal.ZERO)((sum, quantity) => sum.add(quantity.bigDecimal))

  private[tax] def changesLots(operation: AccountOperation): Boolean = operation.kind match {
    case OperationKind.Buy | OperationKind.SecurityIn =>
      operation.quantity.signum > 0
    case OperationKind.Sell | OperationKind.SecurityOut | OperationKind.StockDividend |
        OperationKind.Reward =>
      operation.quantity.signum != 0
    case OperationKind.Split | OperationKind.Conversion | OperationKind.Spinoff =>
      true
    case OperationKind.Deposit | OperationKind.Withdrawal | OperationKind.Dividend |
        OperationKind.Coupon | OperationKind.Interest | OperationKind.Fee | OperationKind.Tax |
        OperationKind.Exchange | OperationKind.VariationMargin | OperationKind.RepoIncome |
        OperationKind.Other =>
      false
  }

  // The group's operations are applied once, where the fold reaches the first of them.
  private def stepsOf(ordered: List[OnInstrument]): List[Step] = {
    val groups =
      ordered.filter(entry => AppliedTogether(entry.operation.kind)).groupBy(_.operation.group)
    val (_, steps) = ordered.foldLeft((Set.empty[OperationGroup], List.empty[Step])) {
      case ((applied, reached), entry) =>
        entry.operation.group.filter(_ => AppliedTogether(entry.operation.kind)) match {
          case Some(group) if applied(group) => (applied, reached)
          case Some(group) =>
            val legs = groups(Some(group))
            (applied + group, Step.Group(entry.operation.occurredOn, legs) :: reached)
          case None => (applied, Step.Single(entry) :: reached)
        }
    }
    steps.reverse
  }

  private enum Basis {
    case Fifo
    case Moving(
      currencyOf: InstrumentKey => Option[Currency],
      fxRate: (Currency, Currency, LocalDate) => Option[BigDecimal]
    )

    def recorded(
      amounts: Map[Currency, BigDecimal],
      date: LocalDate,
      instrument: InstrumentKey
    ): ReplayCost = this match {
      case Fifo => ReplayCost(Some(amounts))
      case Moving(currencyOf, _) =>
        val converted = for {
          currency <- currencyOf(instrument)
          total <- amounts.iterator.foldLeft(Option(Zero)) { case (sum, (source, amount)) =>
            for {
              previous <- sum
              value <- comparedAmount(amount, source, currency, date)
            } yield previous + value
          }
        } yield Costs.in(currency, total)
        ReplayCost(converted)
    }

    def missing: ReplayCost = this match {
      case Fifo => ReplayCost.Free
      case _: Moving => ReplayCost.Unknown
    }

    def recorded(
      amounts: Option[Map[Currency, BigDecimal]],
      date: LocalDate,
      instrument: InstrumentKey
    ): ReplayCost = amounts.fold(missing)(recorded(_, date, instrument))

    def carried(cost: ReplayCost, date: LocalDate, instrument: InstrumentKey): ReplayCost =
      recorded(cost.amounts, date, instrument)

    def comparedAmount(
      amount: BigDecimal,
      source: Currency,
      target: Currency,
      date: LocalDate
    ): Option[BigDecimal] = this match {
      case Fifo => Some(amount)
      case Moving(_, fxRate) =>
        if (source == target || amount.signum == 0) Some(amount)
        else fxRate(source, target, date).filter(_.signum > 0).map(amount * _)
    }
  }

  private final case class ReplayCost(amounts: Option[Map[Currency, BigDecimal]]) {
    def plus(other: ReplayCost): ReplayCost =
      ReplayCost(for {
        left <- amounts
        right <- other.amounts
      } yield left.plus(right))

    def times(factor: BigDecimal): ReplayCost =
      if (factor.signum == 0) ReplayCost.Free else ReplayCost(amounts.map(_.times(factor)))

    def over(divisor: BigDecimal): ReplayCost = ReplayCost(amounts.map(_.over(divisor)))

    def perUnit(quantity: BigDecimal): ReplayCost = ReplayCost(amounts.map(_.perUnit(quantity)))

    def valueIn(currency: Currency): Option[BigDecimal] =
      amounts.map(_.getOrElse(currency, Zero))

    def taxAmounts: Map[Currency, BigDecimal] = amounts.getOrElse(Costs.Free)
  }

  private object ReplayCost {
    val Free: ReplayCost = ReplayCost(Some(Costs.Free))
    val Unknown: ReplayCost = ReplayCost(None)
  }

  private final case class ReplayLot(
    instrument: InstrumentKey,
    quantity: BigDecimal,
    unitCost: ReplayCost,
    acquiredOn: LocalDate
  ) {
    def taxLot: Lot = Lot(instrument, quantity, unitCost.taxAmounts, acquiredOn)
  }

  private final case class Sale(
    ref: OperationRef,
    instrument: InstrumentKey,
    date: LocalDate,
    quantity: BigDecimal,
    matchedQuantity: BigDecimal,
    proceedsCurrency: Currency,
    proceeds: BigDecimal,
    otherFees: Map[Currency, BigDecimal],
    cost: ReplayCost,
    holdingDays: Long
  ) {
    def taxGain(tickerOf: InstrumentKey => Option[Ticker]): RealizedGain =
      RealizedGain(
        instrument,
        tickerOf(instrument),
        date,
        matchedQuantity,
        proceedsCurrency,
        proceeds,
        cost.taxAmounts.plus(otherFees),
        holdingDays
      )

    def movingDisposal(
      basis: Basis,
      currency: Option[Currency]
    ): MovingWeightedAverageCostBasis.Disposal = {
      val gross = basis.recorded(Costs.in(proceedsCurrency, proceeds), date, instrument)
      val fees = basis.recorded(otherFees, date, instrument)
      val net = currency.flatMap { ccy =>
        for {
          received <- gross.valueIn(ccy)
          charged <- fees.valueIn(ccy)
        } yield received - charged
      }
      MovingWeightedAverageCostBasis.Disposal(
        ref,
        instrument,
        date,
        currency,
        quantity,
        matchedQuantity,
        currency.filter(_ => matchedQuantity.signum > 0).flatMap(cost.valueIn),
        net
      )
    }
  }

  // What the fold has made of the operations so far. `open` has no entry for an instrument without
  // open lots, each instrument's lots are oldest first, and `realized` is newest first.
  private final case class State(
    open: Map[InstrumentKey, List[ReplayLot]],
    realized: List[Sale],
    unmatched: Map[InstrumentKey, BigDecimal],
    basis: Basis,
    unallocatedDisposals: Set[OperationRef]
  ) {

    def lotsOf(instrument: InstrumentKey): List[ReplayLot] = open.getOrElse(instrument, Nil)

    // A lot of no units, such as a buy that executed none, is not a lot. A lot carried over from
    // another one can be older than the lots already open, and goes before the later ones.
    def withLot(lot: ReplayLot): State =
      if (lot.quantity.signum <= 0) this
      else
        basis match {
          case Basis.Fifo =>
            val (older, newer) = lotsOf(lot.instrument).span(!_.acquiredOn.isAfter(lot.acquiredOn))
            withLots(lot.instrument, older ::: (lot :: newer))
          case _: Basis.Moving => withPooledLot(lot)
        }

    private def withPooledLot(lot: ReplayLot): State = {
      val outstanding = unmatched.getOrElse(lot.instrument, Zero)
      val covered = outstanding.min(lot.quantity)
      val remaining = outstanding - covered
      val updated =
        if (remaining.signum == 0) unmatched - lot.instrument
        else unmatched.updated(lot.instrument, remaining)
      val afterCover = copy(unmatched = updated)
      val opened = lot.copy(quantity = lot.quantity - covered)
      if (opened.quantity.signum == 0) afterCover
      else {
        val pooled = lotsOf(lot.instrument).headOption.fold(opened) { previous =>
          val quantity = previous.quantity + opened.quantity
          val cost =
            previous.unitCost.times(previous.quantity).plus(opened.unitCost.times(opened.quantity))
          previous.copy(quantity = quantity, unitCost = cost.perUnit(quantity))
        }
        afterCover.withLots(lot.instrument, List(pooled))
      }
    }

    def withLots(instrument: InstrumentKey, lots: List[ReplayLot]): State =
      copy(open = if (lots.isEmpty) open - instrument else open.updated(instrument, lots))

    def withRealized(sale: Sale): State = copy(realized = sale :: realized)

    def withUnallocatedDisposal(ref: OperationRef): State =
      copy(unallocatedDisposals = unallocatedDisposals + ref)

    // Takes `quantity` units from the oldest open lots of `instrument`. Whatever the lots cannot
    // cover is added to the unmatched units of the instrument.
    def consume(instrument: InstrumentKey, quantity: BigDecimal): (List[Consumed], State) = {
      val (consumed, remaining) = TaxLots.consume(lotsOf(instrument), quantity)
      val shortfall = quantity - consumed.iterator.map(_.quantity).sum
      (consumed, withLots(instrument, remaining).withUnmatched(instrument, shortfall))
    }

    private def withUnmatched(instrument: InstrumentKey, quantity: BigDecimal): State =
      if (quantity.signum > 0)
        copy(unmatched =
          unmatched.updated(instrument, unmatched.getOrElse(instrument, Zero) + quantity)
        )
      else this
  }

  private object State {
    def empty(basis: Basis): State = State(Map.empty, Nil, Map.empty, basis, Set.empty)
  }

  // The fees and the trades that share a fee: those of one instrument on one day.
  private final case class Day(instrument: InstrumentKey, date: LocalDate)

  // The trades of one day in one currency. A fee goes to the trades in its own currency when there
  // are any; otherwise it goes to all of the day's trades, whatever their currency.
  private final case class FeePool(day: Day, currency: Currency)

  // What was traded on one side, buys or sells, in each pool and in each day.
  private final case class Traded(byPool: Map[FeePool, BigDecimal], byDay: Map[Day, BigDecimal])

  // Each day's fees by currency, pro-rated by quantity separately into that same day's buys (added
  // to cost) and sells (taken from proceeds, or added to the cost basis when the fee is in another
  // currency). A single day's fee is used in full for each side independently; this is a
  // documented simplification (docs/tax.md), not a claim that a day never mixes a buy's and a
  // sell's own separate commissions.
  private final class FeePools(
    fees: Map[Day, Map[Currency, BigDecimal]],
    buys: Traded,
    sells: Traded
  ) {

    // The fee amounts that join the cost of the buy, by currency, in total and not per unit.
    def buyShares(entry: OnInstrument): Map[Currency, BigDecimal] =
      sharesOf(entry, entry.operation.quantity, buys)

    // The fee amounts that come off the sale, by currency: the share in the sale's own currency
    // comes off the proceeds, the others join the cost basis.
    def sellShares(entry: OnInstrument): Map[Currency, BigDecimal] =
      sharesOf(entry, entry.operation.quantity.abs, sells)

    private def sharesOf(
      entry: OnInstrument,
      quantity: BigDecimal,
      traded: Traded
    ): Map[Currency, BigDecimal] = {
      val day = FeePools.dayOf(entry)
      Costs.total(fees.getOrElse(day, Map.empty).toList.flatMap { case (currency, fee) =>
        val inCurrency = traded.byPool.getOrElse(FeePool(day, currency), Zero)
        val (among, owes) =
          if (inCurrency > Zero) (inCurrency, currency == entry.operation.currency)
          else (traded.byDay.getOrElse(day, Zero), true)
        Option.when(owes && among > Zero)(Costs.in(currency, fee * quantity / among))
      })
    }
  }

  private object FeePools {

    def of(entries: List[OnInstrument]): FeePools =
      new FeePools(
        entries
          .filter(_.operation.kind == OperationKind.Fee)
          .groupBy(dayOf)
          .view
          .mapValues(_.groupMapReduce(_.operation.currency)(_.operation.amount.abs)(_ + _))
          .toMap,
        tradedOf(entries, OperationKind.Buy),
        tradedOf(entries, OperationKind.Sell)
      )

    def dayOf(entry: OnInstrument): Day = Day(entry.instrument, entry.operation.occurredOn)

    private def tradedOf(entries: List[OnInstrument], kind: OperationKind): Traded = {
      val trades = entries.filter(_.operation.kind == kind)
      Traded(
        trades.groupMapReduce(poolOf)(_.operation.quantity.abs)(_ + _),
        trades.groupMapReduce(dayOf)(_.operation.quantity.abs)(_ + _)
      )
    }

    private def poolOf(entry: OnInstrument): FeePool =
      FeePool(dayOf(entry), entry.operation.currency)
  }

  // A part of what a conversion gave up: `units` of one lot, or of the units no lot covered.
  private final case class Piece(units: BigDecimal, acquiredOn: LocalDate, cost: ReplayCost)

  // A leg of a conversion that received units, and its share of the cost of what was given up.
  private final case class Received(leg: OnInstrument, costShare: BigDecimal)

  // What the legs of a conversion have in common: the currency of its cash, the fraction of what
  // was given up that the cash disposes of, and what each instrument received takes of the cost.
  private final case class Terms(
    date: LocalDate,
    cashCurrency: Option[Currency],
    disposed: Option[BigDecimal],
    received: List[Received]
  )

  // What one leg that gave up units takes of a conversion: the units of each instrument received,
  // in the order of `Terms.received`, the cash it is paid, and the cash it pays, which adds to the
  // cost of the units received in the currency of the cash.
  private final case class Portion(units: List[BigDecimal], cash: BigDecimal, paid: BigDecimal)

  private final class Fold(
    fees: FeePools,
    allocations: List[CorporateActionAllocation],
    transferCosts: Map[OperationRef, TransferCost],
    transferDisposals: Map[OperationRef, TransferDisposal],
    transferLots: Map[OperationRef, TransferLotApplication],
    basis: Basis
  ) {

    def apply(state: State, step: Step): State =
      step match {
        case Step.Single(entry) => single(state, entry)
        case Step.Group(date, legs) => together(state, date, legs)
      }

    private def single(state: State, entry: OnInstrument): State = {
      val op = entry.operation
      val instrument = entry.instrument
      val date = op.occurredOn
      op.kind match {
        case OperationKind.Buy =>
          val cost = Costs.in(op.currency, op.amount.abs).plus(fees.buyShares(entry))
          val unitCost = basis.recorded(cost, date, instrument).perUnit(op.quantity)
          state.withLot(ReplayLot(instrument, op.quantity, unitCost, date))
        case OperationKind.SecurityIn =>
          transferLots.get(op.ref) match {
            case Some(TransferLotApplication.EarlierMember) => state
            case Some(TransferLotApplication.Open(lots)) =>
              lots.foldLeft(state) { (current, lot) =>
                val cost =
                  basis.recorded(Costs.in(lot.currency, lot.cost), lot.acquiredOn, instrument)
                current.withLot(
                  ReplayLot(instrument, lot.quantity, cost.perUnit(lot.quantity), lot.acquiredOn)
                )
              }
            case None => state.withLot(transferredIn(entry))
          }
        case OperationKind.Sell =>
          val shares = fees.sellShares(entry)
          realize(
            state,
            entry,
            date,
            op.currency,
            op.amount.abs - shares.getOrElse(op.currency, Zero),
            shares.removed(op.currency)
          )
        case OperationKind.SecurityOut =>
          transferDisposals
            .get(op.ref)
            .filter(_.matches(op)) match {
            case Some(disposal) =>
              realize(
                state,
                entry,
                disposal.disposedOn.getOrElse(date),
                disposal.currency,
                disposal.proceeds,
                Costs.Free
              )
            case None => state.consume(instrument, op.quantity.abs)._2
          }
        case OperationKind.Split =>
          split(state, instrument, op.quantity, date)
        case OperationKind.StockDividend | OperationKind.Reward =>
          if (op.quantity.signum < 0) state.consume(instrument, op.quantity.abs)._2
          else {
            val cost = basis.recorded(op.price.map(Costs.in(op.currency, _)), date, instrument)
            state.withLot(ReplayLot(instrument, op.quantity, cost, date))
          }
        case OperationKind.Conversion | OperationKind.Spinoff =>
          together(state, date, List(entry))
        case OperationKind.Deposit | OperationKind.Withdrawal | OperationKind.Dividend |
            OperationKind.Coupon | OperationKind.Interest | OperationKind.Fee | OperationKind.Tax |
            OperationKind.Exchange | OperationKind.VariationMargin | OperationKind.RepoIncome |
            OperationKind.Other =>
          state
      }
    }

    private def realize(
      state: State,
      entry: OnInstrument,
      date: LocalDate,
      currency: Currency,
      proceeds: BigDecimal,
      extraCost: Map[Currency, BigDecimal]
    ): State = {
      val instrument = entry.instrument
      val quantity = entry.operation.quantity.abs
      val (consumed, remaining) = state.consume(instrument, quantity)
      val matchedQty = consumed.iterator.map(_.quantity).sum
      remaining.withRealized(
        Sale(
          entry.operation.ref,
          instrument,
          date,
          quantity,
          matchedQty,
          currency,
          proceeds,
          extraCost,
          costOf(consumed),
          holdingDaysOf(consumed, date, matchedQty)
        )
      )
    }

    private def transferredIn(entry: OnInstrument): ReplayLot = {
      val op = entry.operation
      transferCosts.get(op.ref) match {
        case Some(entered) =>
          val date = entered.acquiredOn.getOrElse(op.occurredOn)
          val cost =
            basis.recorded(Costs.in(entered.currency, entered.cost), date, entry.instrument)
          ReplayLot(entry.instrument, op.quantity, cost.perUnit(op.quantity), date)
        case None =>
          val cost =
            basis.recorded(op.price.map(Costs.in(op.currency, _)), op.occurredOn, entry.instrument)
          ReplayLot(entry.instrument, op.quantity, cost, op.occurredOn)
      }
    }

    // The instrument's lots scale their units by (held + quantity) / held and keep their cost, so
    // the unit cost scales the other way; the last lot takes the units the others leave, so the
    // lots add up to the units held exactly. Units that would leave nothing close the lots without
    // a gain, whatever is beyond them being unmatched.
    private def split(
      state: State,
      instrument: InstrumentKey,
      quantity: BigDecimal,
      date: LocalDate
    ): State = {
      val lots = state.lotsOf(instrument)
      val held = lots.iterator.map(_.quantity).sum
      val after = held + quantity
      if (held.signum == 0 && quantity.signum > 0)
        state.withLot(ReplayLot(instrument, quantity, basis.missing, date))
      else if (after <= Zero) state.consume(instrument, quantity.abs)._2
      else
        state.withLots(
          instrument,
          lots.zip(Proportions.apportion(after, lots.map(_.quantity))).collect {
            case (lot, units) if units.signum > 0 =>
              lot.copy(quantity = units, unitCost = lot.unitCost.times(lot.quantity).over(units))
          }
        )
    }

    private def together(state: State, date: LocalDate, legs: List[OnInstrument]): State = {
      val conversions = legs.filter(_.operation.kind == OperationKind.Conversion)
      val spinoffs = legs.filter(_.operation.kind == OperationKind.Spinoff)
      val converted = if (conversions.isEmpty) state else convert(state, date, conversions)
      if (spinoffs.isEmpty) converted else spinOff(converted, date, spinoffs)
    }

    // Each leg that gave up units moves the lots it consumed to what the group received: the units
    // keep their acquisition dates and their cost, apart from the share the cash disposes of, which
    // is a sale. A group that receives no units disposes of all of them, for its cash or for
    // nothing, as in a buyout or a delisting. Several legs that gave up units split what was
    // received, and the cash, by their value when every one has a value above zero, else by their
    // units, so each has a share that carries its cost. The shares are apportioned, so they add up
    // to the units received and to the cash exactly.
    private def convert(state: State, date: LocalDate, legs: List[OnInstrument]): State = {
      val gaveUp = legs.filter(_.operation.quantity.signum < 0)
      val received = legs.filter(_.operation.quantity.signum > 0)
      val cash = legs.iterator.map(_.operation.amount).sum
      val cashCurrency = legs.find(_.operation.amount.signum != 0).map(_.operation.currency)
      val denomination = cashCurrency.getOrElse(legs.head.operation.currency)
      def compared(leg: OnInstrument): Option[BigDecimal] =
        valueOf(leg).flatMap(basis.comparedAmount(_, leg.operation.currency, denomination, date))

      val incoming = received.map(compared)
      val outgoing = gaveUp.map(compared)
      val allocated = basis match {
        case Basis.Fifo => true
        case _: Basis.Moving =>
          val originalIn = received.map(valueOf)
          val originalOut = gaveUp.map(valueOf)
          val needsIncomingValues = usesValueShares(originalIn) && received.sizeCompare(1) > 0
          val needsOutgoingValues =
            originalOut.forall(_.exists(_.signum > 0)) && gaveUp.sizeCompare(1) > 0
          val cashShareKnown = cash.signum <= 0 || incoming.forall(_.exists(_.signum >= 0))
          cashShareKnown && (!needsIncomingValues || incoming.forall(_.isDefined)) &&
          (!needsOutgoingValues || outgoing.forall(_.isDefined))
      }
      val terms = Terms(
        date,
        cashCurrency,
        Option.when(allocated) {
          if (received.isEmpty) BigDecimal(1)
          else if (cash.signum > 0) divide(cash, cash + incoming.flatten.sum)
          else Zero
        },
        received.zip(sharesOf(received, incoming)).map { case (leg, share) => Received(leg, share) }
      )
      val proceeds = cash.max(Zero)
      val paid = (-cash).max(Zero)
      if (gaveUp.isEmpty)
        convertedFrom(
          state,
          None,
          Portion(received.map(_.operation.quantity), proceeds, paid),
          terms
        )
      else {
        val weights = outLegWeights(gaveUp, outgoing)
        val unitsReceived =
          received.map(leg => Proportions.apportion(leg.operation.quantity, weights))
        val portions = gaveUp.indices.toList
          .map(index => unitsReceived.map(_(index)))
          .lazyZip(Proportions.apportion(proceeds, weights))
          .lazyZip(Proportions.apportion(paid, weights))
          .map(Portion(_, _, _))
        gaveUp.zip(portions).foldLeft(state) { case (current, (leg, portion)) =>
          convertedFrom(current, Some(leg), portion, terms)
        }
      }
    }

    // The part of the conversion that `from` gave up. Units received for nothing that was given up,
    // as when no leg gave anything up, form a lot on the date of the conversion. The units of each
    // instrument received, and the cash paid, are apportioned among the pieces given up by their
    // units, so the lots add up to the units received exactly.
    private def convertedFrom(
      state: State,
      from: Option[OnInstrument],
      portion: Portion,
      terms: Terms
    ): State = {
      val units = from.fold(BigDecimal(1))(_.operation.quantity.abs)
      val (consumed, remaining) =
        from.fold((List.empty[Consumed], state))(leg => state.consume(leg.instrument, units))
      val matched = consumed.iterator.map(_.quantity).sum
      val pieces =
        consumed.map(c => Piece(c.quantity, c.lot.acquiredOn, c.lot.unitCost.times(c.quantity))) ++
          Option.when(units > matched)(
            Piece(
              units - matched,
              terms.date,
              if (from.isDefined) basis.missing else ReplayCost.Free
            )
          )
      val pieceUnits = pieces.map(_.units)
      val paidByPiece = Proportions.apportion(portion.paid, pieceUnits)
      val lots = for {
        (received, unitsReceived) <- terms.received.zip(portion.units)
        ((piece, quantity), paid) <-
          pieces.zip(Proportions.apportion(unitsReceived, pieceUnits)).zip(paidByPiece)
        if quantity.signum > 0
      } yield {
        val instrument = received.leg.instrument
        val cost = terms.disposed.fold(ReplayCost.Unknown) { fraction =>
          if (received.costShare.signum == 0) ReplayCost.Free
          else {
            val retained =
              basis.carried(piece.cost.times(BigDecimal(1) - fraction), terms.date, instrument)
            val charged = basis.recorded(
              terms.cashCurrency.fold(Costs.Free)(Costs.in(_, paid)),
              terms.date,
              instrument
            )
            retained.plus(charged).times(received.costShare)
          }
        }
        ReplayLot(instrument, quantity, cost.over(quantity), piece.acquiredOn)
      }
      val afterSale = from.fold(remaining) { leg =>
        terms.disposed match {
          case Some(fraction) if fraction.signum > 0 =>
            remaining.withRealized(
              realizedFrom(leg, portion.cash, consumed, matched, terms, fraction)
            )
          case None if portion.cash.signum > 0 =>
            remaining.withUnallocatedDisposal(leg.operation.ref)
          case Some(_) | None => remaining
        }
      }
      lots.foldLeft(afterSale)(_.withLot(_))
    }

    // The sale of the share of the consumed lots that the cash pays for.
    private def realizedFrom(
      leg: OnInstrument,
      proceeds: BigDecimal,
      consumed: List[Consumed],
      matched: BigDecimal,
      terms: Terms,
      fraction: BigDecimal
    ): Sale =
      Sale(
        leg.operation.ref,
        leg.instrument,
        terms.date,
        fraction * leg.operation.quantity.abs,
        fraction * matched,
        terms.cashCurrency.getOrElse(leg.operation.currency),
        proceeds,
        Costs.Free,
        costOf(consumed).times(fraction),
        holdingDaysOf(consumed, terms.date, matched)
      )

    // The new instruments take lots out of each lot of the parent, the parent keeping the rest of
    // the cost; a new instrument's units are apportioned among the parent's lots, so its lots add
    // up to them exactly. Without a parent, or one with no open lots, a new instrument's lot costs
    // nothing and is dated by the spin-off. A leg that gives up units, which no broker gives, is a
    // transfer out.
    private def spinOff(state: State, date: LocalDate, legs: List[OnInstrument]): State = {
      val withdrawn = legs.filter(_.operation.quantity.signum < 0)
      val children = legs.filter(_.operation.quantity.signum > 0)
      val parent = legs.find(_.operation.quantity.signum == 0).map(_.instrument)
      val afterWithdrawals =
        withdrawn.foldLeft(state)((s, leg) =>
          s.consume(leg.instrument, leg.operation.quantity.abs)._2
        )
      parent.filter(afterWithdrawals.lotsOf(_).nonEmpty) match {
        case Some(instrument) =>
          val parentLots = afterWithdrawals.lotsOf(instrument)
          val entered = children.map(allocationOf)
          val fractions = allocatedFractions(entered.map(_.getOrElse(Zero)))
          val parentUnits = parentLots.map(_.quantity)
          val lots =
            children.zip(fractions).zip(entered).flatMap { case ((child, fraction), specified) =>
              parentLots
                .zip(Proportions.apportion(child.operation.quantity, parentUnits))
                .collect {
                  case (lot, quantity) if quantity.signum > 0 =>
                    val evidence = if (specified.isDefined) ReplayCost.Free else basis.missing
                    val cost = basis.carried(
                      lot.unitCost.times(fraction * lot.quantity).plus(evidence),
                      date,
                      child.instrument
                    )
                    ReplayLot(child.instrument, quantity, cost.over(quantity), lot.acquiredOn)
                }
            }
          val kept = BigDecimal(1) - fractions.sum
          val evidence = if (entered.forall(_.isDefined)) ReplayCost.Free else basis.missing
          val reduced =
            parentLots.map(lot => lot.copy(unitCost = lot.unitCost.times(kept).plus(evidence)))
          lots.foldLeft(afterWithdrawals.withLots(instrument, reduced))(_.withLot(_))
        case None =>
          children.foldLeft(afterWithdrawals) { (current, child) =>
            current.withLot(
              ReplayLot(child.instrument, child.operation.quantity, basis.missing, date)
            )
          }
      }
    }

    // The fraction of the parent's cost each new instrument takes: the allocation, kept within 0
    // and 1, and scaled down when the allocations of the spin-off add up to more than the whole.
    private def allocatedFractions(requested: List[BigDecimal]): List[BigDecimal] = {
      val total = requested.sum
      if (total > BigDecimal(1)) requested.map(divide(_, total)) else requested
    }

    private def allocationOf(child: OnInstrument): Option[BigDecimal] =
      child.operation.group
        .flatMap(group =>
          allocations.find(a => a.group == group && a.instrument == child.instrument)
        )
        .map(_.costFraction.max(Zero).min(BigDecimal(1)))
  }

  private def valueOf(leg: OnInstrument): Option[BigDecimal] =
    leg.operation.price.map(_ * leg.operation.quantity.abs)

  // The fraction each leg has of `legs`: by market value when every leg has a price, else by units.
  private def sharesOf(
    legs: List[OnInstrument],
    values: List[Option[BigDecimal]]
  ): List[BigDecimal] = {
    val weights =
      if (usesValueShares(values)) values.flatten else legs.map(_.operation.quantity.abs)
    val total = weights.sum
    weights.map(divide(_, total))
  }

  private def usesValueShares(values: List[Option[BigDecimal]]): Boolean =
    values.forall(_.isDefined) && values.flatten.sum.signum > 0

  // How the legs that gave up units share what a conversion pays: by market value when every one
  // of them has a value above zero, else by units. A leg with no share would have no lot to carry
  // its cost.
  private def outLegWeights(
    legs: List[OnInstrument],
    values: List[Option[BigDecimal]]
  ): List[BigDecimal] =
    if (values.forall(_.exists(_.signum > 0))) values.flatten
    else legs.map(_.operation.quantity.abs)

  private def costOf(consumed: List[Consumed]): ReplayCost =
    consumed.foldLeft(ReplayCost.Free)((cost, c) => cost.plus(c.lot.unitCost.times(c.quantity)))

  // Quantity-weighted average of the consumed lots' own holding periods, rounded to the nearest
  // whole day - see RealizedGain's doc comment. `0` when nothing was matched (nothing to average).
  private def holdingDaysOf(
    consumed: List[Consumed],
    sellDate: LocalDate,
    matchedQty: BigDecimal
  ): Long =
    if (matchedQty <= Zero) 0L
    else {
      val weightedDaysSum =
        consumed.iterator
          .map(c => c.quantity * BigDecimal(ChronoUnit.DAYS.between(c.lot.acquiredOn, sellDate)))
          .sum
      (weightedDaysSum / matchedQty).setScale(0, RoundingMode.HALF_UP).toLongExact
    }

  // Takes up to `qty` units from the front of `lots` (oldest first, i.e. FIFO), splitting the one
  // lot that only partially covers the remainder. When `lots` is exhausted before `qty` is
  // satisfied, whatever was available is returned as consumed; the caller derives the unmatched
  // shortfall as `qty - consumed.map(_.quantity).sum`.
  private def consume(lots: List[ReplayLot], qty: BigDecimal): (List[Consumed], List[ReplayLot]) = {
    @annotation.tailrec
    def go(
      remaining: List[ReplayLot],
      toConsume: BigDecimal,
      acc: List[Consumed]
    ): (List[Consumed], List[ReplayLot]) =
      remaining match {
        case lot :: rest if toConsume > Zero && lot.quantity <= toConsume =>
          go(rest, toConsume - lot.quantity, Consumed(lot, lot.quantity) :: acc)
        case lot :: rest if toConsume > Zero =>
          val piece = Consumed(lot, toConsume)
          val leftover = lot.copy(quantity = lot.quantity - toConsume)
          ((piece :: acc).reverse, leftover :: rest)
        case _ => (acc.reverse, remaining)
      }
    go(lots, qty, Nil)
  }
}
