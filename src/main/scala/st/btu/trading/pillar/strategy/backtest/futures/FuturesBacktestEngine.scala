package st.btu.trading.pillar.strategy.backtest.futures

import st.btu.trading.pillar.models.domain.InstrumentKey
import st.btu.trading.pillar.strategy.backtest.futures.FuturesEventDetail.*
import st.btu.trading.pillar.strategy.backtest.futures.FuturesMoney.{kopecks, mark, point, rub}

import java.math.BigDecimal as JBigDecimal
import java.time.LocalDate

/** Offline, long-only futures simulation with clearing, collateral and one opening per day. */
object FuturesBacktestEngine {

  /** Runs a strategy from flat using a prepared, immutable market slice and funding profile. */
  def run(plan: FuturesPlan, strategy: FuturesStrategy): Either[FuturesFailure, FuturesResult] =
    simulate(plan, strategy, None)

  private[futures] def simulate(
    plan: FuturesPlan,
    strategy: FuturesStrategy,
    seed: Option[FuturesHolding]
  ): Either[FuturesFailure, FuturesResult] = {
    val profile = plan.profile
    val initial = Account(kopecks(profile.initialRub), seed, Vector.empty, None, false)
    val available = plan.historicalWarmup.size + plan.warmup.size + 1
    if (available < strategy.warmupBars)
      Left(FuturesFailure.History(strategy.warmupBars, available))
    else if (plan.historicalWarmup.nonEmpty && !strategy.supportsPriceOnlyWarmup)
      Left(FuturesFailure.Invalid("Strategy requires broker identities for its warmup bars"))
    else if (
      !strategy.supportsSignedPrices && (plan.historicalWarmup.exists(_.low <= 0) ||
        (plan.warmup.iterator ++ plan.days.iterator.map(_.signal)).exists(_.low <= 0))
    )
      Left(FuturesFailure.Invalid("Strategy requires positive adjusted signal prices"))
    else {
      val start = Simulation(initial, plan.warmup, Vector.empty, Vector.empty)
      plan.days.zipWithIndex
        .foldLeft[Either[FuturesFailure, Simulation]](Right(start)) { case (result, (day, index)) =>
          result.flatMap(simulateDay(_, day, plan, strategy, index < plan.days.size - 1))
        }
        .map { result =>
          val status =
            if (result.account.insolvent) FuturesStatus.Insolvent
            else if (result.account.call.nonEmpty) FuturesStatus.ExitPending
            else FuturesStatus.Completed
          FuturesResult(
            strategy.id,
            strategy.parameters,
            plan.logicalId,
            plan.anchor,
            plan.calendar,
            status,
            FuturesStatistics.compute(
              profile.initialRub,
              plan.range.from,
              plan.range.to,
              result.curve,
              result.events,
              seed.map(_.quantity).getOrElse(0L),
              result.estimatedSettlements.size
            ),
            result.curve,
            result.events,
            result.account.unpaid,
            result.estimatedSettlements
          )
        }
    }
  }

  private final case class Account(
    cash: BigInt,
    holding: Option[FuturesHolding],
    unpaid: Vector[FuturesCashFlow],
    call: Option[FuturesCallTrigger],
    insolvent: Boolean
  ) {
    def equity: BigInt = cash + unpaid.map(flow => kopecks(flow.amountRub)).sum
    def available(reserved: BigInt): BigInt =
      cash - reserved + unpaid.iterator.map(flow => kopecks(flow.amountRub).min(0)).sum

    def transfer(flows: Vector[FuturesCashFlow]): (Account, Vector[CashPosted]) = {
      val paid = copy(cash = cash + flows.map(flow => kopecks(flow.amountRub)).sum)
      (paid, flows.map(CashPosted.apply))
    }

    def post(date: LocalDate): (Account, Vector[CashPosted]) = {
      val (due, later) = unpaid.partition(flow => !flow.dueOn.isAfter(date))
      copy(unpaid = later).transfer(due)
    }
  }

  private final case class Simulation(
    account: Account,
    history: Vector[FuturesSignalBar],
    curve: Vector[FuturesEquityPoint],
    events: Vector[FuturesEvent],
    pending: Option[FuturesIntent] = None,
    estimatedSettlements: Vector[FuturesEstimatedSettlement] = Vector.empty
  )

  private final case class Opening(
    quantity: Long,
    fills: Vector[FuturesFill] = Vector.empty,
    events: Vector[FuturesEventDetail] = Vector.empty
  ) {
    def addFill(fill: FuturesFill): Opening =
      copy(fills = fills :+ fill, events = events :+ Fill(fill))
    def addSkip(skip: FuturesEventDetail): Opening = copy(events = events :+ skip)
  }

  private final case class DayMark(
    quantity: Long,
    reference: BigDecimal,
    exitPrice: Option[BigDecimal]
  ) {
    def at(settlement: BigDecimal, pointValue: BigDecimal): FuturesMark = {
      val end = exitPrice.getOrElse(settlement)
      FuturesMark(
        quantity,
        reference,
        end,
        rub(mark(reference, pointValue)),
        rub(mark(end, pointValue))
      )
    }
  }

  private final case class DayClearing(
    interim: Vector[Clearing],
    main: Vector[Clearing],
    estimatedSettlements: Vector[FuturesEstimatedSettlement]
  )

  private final case class LegClearing(
    interim: Option[Clearing],
    main: Clearing,
    estimatedSettlement: Option[FuturesEstimatedSettlement]
  )

  private final case class ClearedDay(
    account: Account,
    reserved: BigInt,
    available: BigInt,
    events: Vector[FuturesEventDetail],
    estimatedSettlements: Vector[FuturesEstimatedSettlement]
  )

  private enum BuySize {
    case Exact(quantity: Long)
    case Available
  }

  private def simulateDay(
    sim: Simulation,
    day: FuturesTradingDay,
    plan: FuturesPlan,
    strategy: FuturesStrategy,
    hasNextOpen: Boolean
  ): Either[FuturesFailure, Simulation] = {
    val before = sim.account
    val date = day.session.date
    val active = day.active.raw.contract
    val old = day.outgoing.getOrElse(day.active)
    val quantity = before.holding.map(_.quantity).getOrElse(0L)
    val beforeOpen = before.available(kopecks(old.reserveRub) * quantity)
    val reserveCall = Option.when[MarginCall](
      quantity > 0 && beforeOpen < 0 && before.call.isEmpty
    )(MarginCall(FuturesCallTrigger.ReserveChange, rub(-beforeOpen)))
    val roll = day.outgoing.map(out => Switch(out.raw.contract, active, day.signal.offset))
    val openingCall = before.call.orElse(reserveCall.map(_.trigger))
    val aligned = before.holding.forall(holding => holding.contract == old.raw.contract)
    if (!aligned)
      Left(
        FuturesFailure
          .Input(date, old.raw.contract, "position", "holding does not match the opening leg")
      )
    else
      for {
        opened <- open(before, day, plan.profile.contractCap, sim.pending, openingCall)
        openingFunds <- fundsAfterOpening(before, day, opened)
        gapCall = Option.when[MarginCall](
          opened.quantity > 0 && openingFunds < 0 && openingCall.isEmpty
        )(MarginCall(FuturesCallTrigger.OpeningGap, rub(-openingFunds)))
        cleared = settleDay(before, day, opened, gapCall)
        end = cleared.account
        history = sim.history :+ day.signal
        decision <- decide(end, day, plan, history, cleared.available, strategy, hasNextOpen)
        (pending, decisionEvents) = decision
        point = FuturesEquityPoint(
          date,
          rub(end.equity),
          rub(end.cash),
          rub(cleared.available),
          rub(cleared.reserved),
          unpaidRub(end, FuturesCashKind.VariationMargin),
          -unpaidRub(end, FuturesCashKind.Fee),
          end.holding
        )
        events = reserveCall.toVector ++ roll ++ opened.events ++ gapCall ++ cleared.events ++
          decisionEvents
      } yield Simulation(
        end,
        history,
        sim.curve :+ point,
        sim.events ++ events.map(FuturesEvent(date, _)),
        pending,
        sim.estimatedSettlements ++ cleared.estimatedSettlements
      )
  }

  private def settleDay(
    before: Account,
    day: FuturesTradingDay,
    opened: Opening,
    gapCall: Option[MarginCall]
  ): ClearedDay = {
    val date = day.session.date
    val clearing = clear(before.holding, day, opened)
    val fees = feeFlows(day, opened)
    val reserved = kopecks(day.active.reserveRub) * opened.quantity
    val (afterInterim, interimPostings) = before.transfer(clearing.interim.map(_.value))
    val interimAvailable =
      afterInterim.available(reserved) + fees.map(fee => kopecks(fee.amountRub)).sum
    val interimCall = Option.when[MarginCall](
      clearing.interim.nonEmpty && opened.quantity > 0 && interimAvailable < 0 && gapCall.isEmpty
    )(MarginCall(FuturesCallTrigger.InterimClearing, rub(-interimAvailable)))
    val held = Option.when(opened.quantity > 0)(
      FuturesHolding(
        day.active.raw.contract,
        opened.quantity,
        before.holding.map(_.entryDate).getOrElse(date),
        day.active.clearing.settlement,
        pointValue(day.active)
      )
    )
    val (afterPayment, postings) = afterInterim.post(date)
    val (settled, mainPostings) = afterPayment
      .copy(holding = held, unpaid = afterPayment.unpaid ++ fees ++ clearing.main.map(_.value))
      .post(date)
    val available = settled.available(reserved)
    val clearingCall = Option.when[MarginCall](
      opened.quantity > 0 && available < 0 && gapCall.isEmpty && interimCall.isEmpty
    )(MarginCall(FuturesCallTrigger.Clearing, rub(-available)))
    val end = settled.copy(
      call = gapCall.orElse(interimCall).orElse(clearingCall).map(_.trigger),
      insolvent = before.insolvent || (held.isEmpty && settled.equity <= 0)
    )
    val events = clearing.interim ++ interimPostings ++ interimCall ++ postings ++
      clearing.main ++ mainPostings ++ clearingCall
    ClearedDay(end, reserved, available, events, clearing.estimatedSettlements)
  }

  private def open(
    account: Account,
    day: FuturesTradingDay,
    contractCap: Long,
    pending: Option[FuturesIntent],
    call: Option[FuturesCallTrigger]
  ): Either[FuturesFailure, Opening] = {
    val quantity = account.holding.map(_.quantity).getOrElse(0L)
    val start = Opening(quantity)
    if (account.insolvent) Right(start)
    else if (call.nonEmpty || day.atCutoff) {
      val skipped = pending
        .filter(actionable)
        .fold(start)(intent =>
          start.addSkip(
            Skip(day.active.raw.contract, FuturesSkipReason.MandatoryExit, requested(intent), None)
          )
        )
      val cause =
        if (call.nonEmpty) FuturesFillCause.MarginLiquidation else FuturesFillCause.MaturityCutoff
      val reason =
        if (call.nonEmpty && day.atCutoff)
          s"${cause.value}, ${FuturesFillCause.MaturityCutoff.value}"
        else cause.value
      sell(day, skipped, quantity, reason, cause)
    } else
      day.outgoing.filter(_ => quantity > 0) match {
        case Some(_) =>
          val target = pending match {
            case Some(FuturesIntent.Exit(_)) => 0L
            case Some(FuturesIntent.Reduce(n, _)) => quantity - n.min(quantity)
            case _ => quantity
          }
          val adjusted = pending
            .filter(increase)
            .fold(start)(intent =>
              start.addSkip(
                Skip(
                  day.active.raw.contract,
                  FuturesSkipReason.RollInProgress,
                  requested(intent),
                  None
                )
              )
            )
          val cause = FuturesFillCause.Roll
          sell(day, adjusted, quantity, cause.value, cause).flatMap { exit =>
            if (target == 0) Right(exit)
            else admit(account, day, contractCap, exit, BuySize.Exact(target), cause.value, cause)
          }
        case None =>
          pending match {
            case Some(FuturesIntent.Add(n, reason)) =>
              admit(account, day, contractCap, start, BuySize.Exact(n), reason)
            case Some(FuturesIntent.Capacity(reason)) =>
              admit(account, day, contractCap, start, BuySize.Available, reason)
            case Some(FuturesIntent.Reduce(n, reason)) =>
              reduce(day, start, n.min(quantity), reason)
            case Some(FuturesIntent.Exit(reason)) =>
              reduce(day, start, quantity, reason)
            case None | Some(FuturesIntent.Hold(_)) => Right(start)
          }
      }
  }

  private def reduce(
    day: FuturesTradingDay,
    opening: Opening,
    n: Long,
    reason: String
  ): Either[FuturesFailure, Opening] =
    if (n == 0)
      Right(opening.addSkip(Skip(day.active.raw.contract, FuturesSkipReason.FlatExit, None, None)))
    else sell(day, opening, n, reason)

  private def sell(
    day: FuturesTradingDay,
    opening: Opening,
    n: Long,
    reason: String,
    cause: FuturesFillCause = FuturesFillCause.Strategy
  ): Either[FuturesFailure, Opening] =
    if (n == 0) Right(opening)
    else {
      val leg = day.outgoing.getOrElse(day.active)
      fill(day, leg, FuturesSide.Sell, n, reason, cause).map { sold =>
        opening.copy(quantity = opening.quantity - n).addFill(sold)
      }
    }

  private def admit(
    account: Account,
    day: FuturesTradingDay,
    contractCap: Long,
    opening: Opening,
    size: BuySize,
    reason: String,
    cause: FuturesFillCause = FuturesFillCause.Strategy
  ): Either[FuturesFailure, Opening] = {
    val contract = day.active.raw.contract
    val limit = contractCap - opening.quantity
    val roll = day.outgoing.nonEmpty && opening.fills.exists(_.side == FuturesSide.Sell)
    for {
      available <- fundsAfterOpening(account, day, opening)
      single <- fill(day, day.active, FuturesSide.Buy, 1, reason, cause)
      slip <- buyLoss(single, day.active)
      perUnit = kopecks(day.active.reserveRub) + kopecks(single.feeRub) + slip
      capacity = (available.max(0) / perUnit).min(BigInt(limit)).toLong
      n = size match {
        case BuySize.Exact(quantity) => quantity
        case BuySize.Available => capacity
      }
      result <-
        if (n <= 0)
          Right(opening.addSkip(Skip(contract, FuturesSkipReason.NoCapacity, None, None)))
        else if (n > capacity) {
          val why =
            if (roll) FuturesSkipReason.RollMarginShortfall
            else if (n > limit) FuturesSkipReason.NoCapacity
            else FuturesSkipReason.Margin
          val deficit = perUnit * n - available
          Right(
            opening.addSkip(Skip(contract, why, Some(n), Option.when(deficit > 0)(rub(deficit))))
          )
        } else {
          val next = opening
            .copy(quantity = opening.quantity + n)
            .addFill(single.copy(quantity = n, feeRub = rub(kopecks(single.feeRub) * n)))
          fundsAfterOpening(account, day, next).map { projected =>
            if (projected >= 0) next
            else
              opening.addSkip(
                Skip(
                  contract,
                  if (roll) FuturesSkipReason.RollMarginShortfall else FuturesSkipReason.Margin,
                  Some(n),
                  Some(rub(-projected))
                )
              )
          }
        }
    } yield result
  }

  private def fill(
    day: FuturesTradingDay,
    leg: FuturesLeg,
    side: FuturesSide,
    n: Long,
    reason: String,
    cause: FuturesFillCause
  ): Either[FuturesFailure, FuturesFill] = {
    val step =
      leg.terms.priceStep.bigDecimal.multiply(JBigDecimal.valueOf(day.slippage.toLong))
    val raw = leg.raw.open
    val price = side match {
      case FuturesSide.Buy => BigDecimal(raw.bigDecimal.add(step))
      case FuturesSide.Sell => BigDecimal(raw.bigDecimal.subtract(step))
    }
    Either.cond(
      price > 0,
      FuturesFill(
        leg.raw.contract,
        side,
        n,
        raw,
        price,
        rub(day.feeKopecks * n),
        day.outgoing.map(_ => day.session.date),
        reason,
        cause
      ),
      FuturesFailure.Input(day.session.date, leg.raw.contract, "fill", "nonpositive slipped price")
    )
  }

  private def fundsAfterOpening(
    account: Account,
    day: FuturesTradingDay,
    opening: Opening
  ): Either[FuturesFailure, BigInt] = {
    val sold = opening.fills.filter(_.side == FuturesSide.Sell)
    val retained = account.holding.fold(BigInt(0)) { h =>
      val leg = day.outgoing.getOrElse(day.active)
      val remaining = h.quantity - sold.map(_.quantity).sum
      val carry = loss(h.settlement, leg.raw.open, h.pointValue) * remaining
      carry + sold.map(fill => loss(h.settlement, fill.price, h.pointValue) * fill.quantity).sum
    }
    val bought = opening.fills.find(_.side == FuturesSide.Buy)
    val entryLoss = bought.fold[Either[FuturesFailure, BigInt]](Right(0))(buyLoss(_, day.active))
    val fees = opening.fills.map(fill => kopecks(fill.feeRub)).sum
    val reserved = kopecks(day.active.reserveRub) * opening.quantity
    entryLoss.map(entry => account.available(reserved) - retained - entry - fees)
  }

  private def buyLoss(fill: FuturesFill, leg: FuturesLeg): Either[FuturesFailure, BigInt] =
    leg.previousPointValue
      .toRight(
        FuturesFailure.Input(
          leg.raw.date,
          leg.raw.contract,
          RiskPointValueField,
          "previous clearing point value is unavailable"
        )
      )
      .map(value => loss(fill.price, fill.rawOpen, value) * fill.quantity)

  private def loss(from: BigDecimal, to: BigDecimal, value: BigDecimal): BigInt =
    (mark(from, value) - mark(to, value)).max(0)

  private def feeFlows(day: FuturesTradingDay, opening: Opening): Vector[FuturesCashFlow] =
    opening.fills
      .filter(_.feeRub != 0)
      .map(fill =>
        FuturesCashFlow(
          fill.contract,
          FuturesCashKind.Fee,
          day.session.date,
          day.session.dueOn,
          -fill.feeRub
        )
      )

  private def pointValue(leg: FuturesLeg): BigDecimal =
    point(leg.clearing.rubTickValue, leg.terms.priceStep)

  private def clear(
    prior: Option[FuturesHolding],
    day: FuturesTradingDay,
    opening: Opening
  ): DayClearing = {
    val old = day.outgoing.getOrElse(day.active)
    val closed = opening.fills.filter(_.side == FuturesSide.Sell)
    val bought = opening.fills.filter(_.side == FuturesSide.Buy)
    val marks = prior.toVector.flatMap { h =>
      val remaining = h.quantity - closed.map(_.quantity).sum
      closed.map(fill => old -> DayMark(fill.quantity, h.settlement, Some(fill.price))) ++
        Option.when(remaining > 0)(old -> DayMark(remaining, h.settlement, None))
    } ++ bought.map(fill => day.active -> DayMark(fill.quantity, fill.price, None))
    val order = Vector(old, day.active).distinct
    val grouped = marks.groupMap(_._1)(_._2)
    val phases = order.flatMap { leg =>
      grouped.get(leg).map { lines =>
        val interim = leg.clearing.interim.map { input =>
          val value = point(input.rubTickValue, leg.terms.priceStep)
          clearingEvent(leg, day.session, value, lines.map(_.at(input.settlement, value)))
        }
        val value = pointValue(leg)
        // The main fixing reprices the whole day, including units sold before interim clearing.
        val gross = lines.map(_.at(leg.clearing.settlement, value))
        val net = interim.fold(gross)(event =>
          gross.zip(event.marks).map { case (mainMark, interimMark) =>
            mainMark.copy(interimRub = interimMark.variationRub)
          }
        )
        val estimate = leg.clearing.interim.flatMap { input =>
          input.origin match {
            case FuturesSettlementOrigin.Official => None
            case origin: FuturesSettlementOrigin.EstimatedMinuteClose =>
              Option.when(lines.exists(_.exitPrice.isEmpty))(
                FuturesEstimatedSettlement(
                  day.session.date,
                  leg.raw.contract,
                  input.settlement,
                  origin
                )
              )
          }
        }
        LegClearing(interim, clearingEvent(leg, day.session, value, net), estimate)
      }
    }
    DayClearing(
      phases.flatMap(_.interim),
      phases.map(_.main),
      phases.flatMap(_.estimatedSettlement)
    )
  }

  private def clearingEvent(
    leg: FuturesLeg,
    session: FuturesSession,
    pointValue: BigDecimal,
    marks: Vector[FuturesMark]
  ): Clearing =
    Clearing(
      FuturesCashFlow(
        leg.raw.contract,
        FuturesCashKind.VariationMargin,
        session.date,
        session.dueOn,
        rub(marks.map(line => kopecks(line.variationRub)).sum)
      ),
      pointValue,
      marks
    )

  private def unpaidRub(account: Account, kind: FuturesCashKind): BigDecimal =
    rub(account.unpaid.iterator.filter(_.kind == kind).map(flow => kopecks(flow.amountRub)).sum)

  private def decide(
    account: Account,
    day: FuturesTradingDay,
    plan: FuturesPlan,
    history: Vector[FuturesSignalBar],
    available: BigInt,
    strategy: FuturesStrategy,
    hasNext: Boolean
  ): Either[FuturesFailure, (Option[FuturesIntent], Vector[FuturesEventDetail])] = {
    val contract = day.active.raw.contract
    val holding = account.holding
    val blocked =
      if (account.insolvent) Some(FuturesDecisionBlock.Insolvent)
      else if (account.call.nonEmpty) Some(FuturesDecisionBlock.MarginCall)
      else if (day.atCutoff) Some(FuturesDecisionBlock.Cutoff)
      else Option.when(holding.isEmpty && available <= 0)(FuturesDecisionBlock.InsufficientFunds)
    if (blocked.nonEmpty)
      Right(None -> blocked.toVector.map(DecisionSuppressed(contract, _)))
    else {
      val context = FuturesDecision(
        plan.logicalId,
        contract,
        history,
        holding.map(_.quantity).getOrElse(0L),
        holding.map(_.entryDate),
        rub(account.equity),
        rub(available),
        plan.historicalWarmup
      )
      val intent = strategy.decide(context)
      if (requested(intent).exists(_ <= 0))
        Left(
          FuturesFailure
            .InvalidIntent(day.session.date, contract, "quantity must be positive")
        )
      else if (hasNext) Right(Some(intent) -> Vector(Decision(intent)))
      else
        Right(
          None -> (Vector(Decision(intent)) ++ Option.when(actionable(intent))(
            Skip(contract, FuturesSkipReason.FinalBar, requested(intent), None)
          ))
        )
    }
  }

  private def requested(intent: FuturesIntent): Option[Long] = intent match {
    case FuturesIntent.Add(n, _) => Some(n)
    case FuturesIntent.Reduce(n, _) => Some(n)
    case FuturesIntent.Hold(_) | FuturesIntent.Capacity(_) | FuturesIntent.Exit(_) => None
  }

  private def increase(intent: FuturesIntent): Boolean = intent match {
    case FuturesIntent.Add(_, _) | FuturesIntent.Capacity(_) => true
    case FuturesIntent.Hold(_) | FuturesIntent.Reduce(_, _) | FuturesIntent.Exit(_) => false
  }

  private def actionable(intent: FuturesIntent): Boolean = intent match {
    case FuturesIntent.Hold(_) => false
    case FuturesIntent.Add(_, _) | FuturesIntent.Capacity(_) | FuturesIntent.Reduce(_, _) |
        FuturesIntent.Exit(_) =>
      true
  }
}
