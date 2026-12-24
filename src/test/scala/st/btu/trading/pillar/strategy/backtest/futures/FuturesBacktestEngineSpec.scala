package st.btu.trading.pillar.strategy.backtest.futures

import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.{Broker, BrokerInstrumentId, InstrumentKey}
import st.btu.trading.pillar.strategy.StrategyId
import st.btu.trading.pillar.strategy.backtest.futures.FuturesEventDetail.{
  CashPosted,
  Clearing,
  MarginCall
}

import java.time.{Instant, LocalDate}

class FuturesBacktestEngineSpec extends Specification {
  private val Old = InstrumentKey(Broker.Tinkoff, BrokerInstrumentId("SFZ6"))
  private val Next = InstrumentKey(Broker.Tinkoff, BrokerInstrumentId("SFH7"))
  private val Start = LocalDate.of(2026, 12, 10)
  private val Roll = LocalDate.of(2026, 12, 15)
  private val Terms = FuturesContractTerms(
    Start.minusYears(1),
    Roll.plusYears(1),
    Instant.EPOCH,
    BigDecimal("0.01"),
    BigDecimal("0.01"),
    "USD",
    1,
    "example"
  )
  private val Hold = strategy(_ => FuturesIntent.Hold("hold"))
  private val EstimatedPrice = BigDecimal(95)

  private def estimated(date: LocalDate): FuturesInterimClearing =
    FuturesInterimClearing(EstimatedPrice, Terms.priceStep, FuturesTestSessions.lastMinute(date))

  private def strategy(decision: FuturesDecision => FuturesIntent): FuturesStrategy =
    new FuturesStrategy {
      val id = StrategyId("scripted")
      val warmupBars = 1
      val parameters = Map.empty[String, String]
      val supportsSignedPrices = true
      def decide(context: FuturesDecision): FuturesIntent = decision(context)
    }

  private def day(
    date: LocalDate,
    key: InstrumentKey,
    open: BigDecimal,
    close: BigDecimal,
    settlement: BigDecimal,
    pointValue: BigDecimal,
    reserve: BigDecimal,
    due: LocalDate,
    outgoing: Option[FuturesLeg] = None,
    offset: BigDecimal = 0,
    fee: BigInt = 0,
    slippage: Int = 0,
    interim: Option[FuturesInterimClearing] = None
  ): FuturesTradingDay = {
    val clearing = FuturesClearingInput(settlement, pointValue * Terms.priceStep, interim)
    val raw =
      FuturesRawBar(key, date, open, open.max(close), open.min(close), close, 100, Some(clearing))
    val leg = FuturesLeg(raw, Terms, clearing, Some(pointValue), reserve)
    val signal = FuturesSignalBar(
      date,
      key,
      open + offset,
      raw.high + offset,
      raw.low + offset,
      close + offset,
      raw.volume,
      offset
    )
    FuturesTradingDay(
      FuturesTestSessions.session(date, due, interim),
      signal,
      leg,
      outgoing,
      false,
      fee,
      slippage
    )
  }

  private def plan(days: Vector[FuturesTradingDay], cash: BigDecimal): FuturesPlan =
    new FuturesPlan(
      "SPYF",
      FuturesRange(days.head.session.date, days.last.session.date),
      days.head.session.date,
      "example",
      FuturesProfile("example", cash, 5, 0, 0, Vector.empty),
      Vector.empty,
      days
    )

  private def seed(
    reference: BigDecimal,
    pointValue: BigDecimal = 1,
    quantity: Long = 1
  ): FuturesHolding =
    FuturesHolding(Old, quantity, Start.minusDays(1), reference, pointValue)

  private def result(
    days: Vector[FuturesTradingDay],
    cash: BigDecimal,
    holding: FuturesHolding = seed(100)
  ): FuturesResult =
    FuturesBacktestEngine.simulate(plan(days, cash), Hold, Some(holding)).toOption.get

  private def fills(run: FuturesResult): Vector[FuturesFill] = run.events.collect {
    case FuturesEvent(_, FuturesEventDetail.Fill(fill)) => fill
  }

  private def rollDay: FuturesTradingDay = {
    val old = day(
      Roll,
      Old,
      BigDecimal("701.73"),
      BigDecimal("691.23"),
      BigDecimal("692.71"),
      BigDecimal("83.36030"),
      6000,
      Roll.plusDays(1)
    ).active
      .copy(previousPointValue = Some(BigDecimal("83.48180")))
    day(
      Roll,
      Next,
      BigDecimal("702.01"),
      BigDecimal("693.97"),
      BigDecimal("694.52"),
      BigDecimal("83.36030"),
      6500,
      Roll.plusDays(1),
      Some(old),
      BigDecimal("-0.28"),
      1000,
      1
    )
      .copy(active =
        day(
          Roll,
          Next,
          BigDecimal("702.01"),
          BigDecimal("693.97"),
          BigDecimal("694.52"),
          BigDecimal("83.36030"),
          6500,
          Roll.plusDays(1)
        ).active
          .copy(previousPointValue = Some(BigDecimal("83.48180")))
      )
  }

  "FuturesBacktestEngine" >> {
    "roll" >> {
      "clears both December legs and retains the replacement" >> {
        val run = result(Vector(rollDay), 20000, seed(707, BigDecimal("83.48180")))
        (
          fills(run).map(f => (f.side, f.price)),
          run.curve.last.equityRub,
          run.curve.last.availableRub,
          run.curve.last.holding.map(_.contract)
        ) must_==
          ((
            Vector(
              (FuturesSide.Sell, BigDecimal("701.72")),
              (FuturesSide.Buy, BigDecimal("702.02"))
            ),
            BigDecimal("18914.66"),
            BigDecimal("12414.66"),
            Some(Next)
          ))
      }

      "leaves the account flat when the replacement exceeds available funds" >> {
        val run = result(Vector(rollDay), 6950, seed(707, BigDecimal("83.48180")))
        (
          fills(run).map(_.side),
          run.curve.last.equityRub,
          run.curve.last.holding,
          run.metrics.failedReplacements
        ) must_==
          ((Vector(FuturesSide.Sell), BigDecimal("6499.86"), None, 1))
      }
    }

    "margin and clearing" >> {
      "reports an exit pending after the December clearing loss" >> {
        val loss = day(
          Start,
          Old,
          720,
          705,
          BigDecimal("711.93"),
          BigDecimal("82.77170"),
          6000,
          Start.plusDays(1)
        )
        val run = result(Vector(loss), 6800, seed(BigDecimal("724.88"), BigDecimal("82.79610")))
        (
          run.status,
          run.curve.last.equityRub,
          run.curve.last.availableRub,
          run.exitShortfallRub,
          run.metrics.skips
        ) must_== ((
          FuturesStatus.ExitPending,
          BigDecimal("5728.11"),
          BigDecimal("-271.89"),
          Some(BigDecimal("271.89")),
          0
        ))
      }

      "sells the called position at the next opening" >> {
        val loss = day(
          Start,
          Old,
          720,
          705,
          BigDecimal("711.93"),
          BigDecimal("82.77170"),
          6000,
          Start.plusDays(1)
        )
        val sale = day(
          Start.plusDays(1),
          Old,
          BigDecimal("702.37"),
          705,
          BigDecimal("706.55"),
          BigDecimal("82.79370"),
          6000,
          Start.plusDays(2),
          fee = 1000,
          slippage = 1
        )
        val run =
          result(Vector(loss, sale), 6800, seed(BigDecimal("724.88"), BigDecimal("82.79610")))
        (
          fills(run).map(f => (f.side, f.price)),
          run.curve.last.equityRub,
          run.curve.last.holding
        ) must_==
          ((Vector((FuturesSide.Sell, BigDecimal("702.36"))), BigDecimal("4925.77"), None))
      }

      "counts unpaid credits in equity but only debits in available funds" >> {
        val credit = day(Start, Old, 100, 110, 110, 1, 100, Start.plusDays(3))
        val debit = day(Start.plusDays(1), Old, 110, 105, 105, 1, 100, Start.plusDays(3))
        val points = result(Vector(credit, debit), 1000).curve
        (
          points.last.equityRub,
          points.last.settledRub,
          points.last.availableRub,
          points.last.unsettledVmRub
        ) must_== ((BigDecimal(1005), BigDecimal(1000), BigDecimal(895), BigDecimal(5)))
      }
    }

    "same-day clearing" >> {
      "posts each rounded mark and carries the main settlement forward" >> {
        val main = BigDecimal("103.29")
        val mainPointValue = BigDecimal("3.33333")
        val session = day(
          Start,
          Old,
          100,
          103,
          main,
          mainPointValue,
          100,
          Start,
          interim = Some(FuturesInterimClearing(BigDecimal("97.31"), BigDecimal("0.0211111")))
        )
        val run = result(Vector(session), 1000, seed(100, quantity = 2))
        val interimFlow =
          FuturesCashFlow(Old, FuturesCashKind.VariationMargin, Start, Start, BigDecimal("-11.36"))
        val mainFlow = interimFlow.copy(amountRub = BigDecimal("33.30"))
        val cashEvents = run.events.map(_.detail).collect {
          case Clearing(flow, _, _) => Left(flow)
          case CashPosted(flow) => Right(flow)
        }
        val last = run.curve.last
        (
          cashEvents,
          last.settledRub,
          last.availableRub,
          last.holding.map(h => h.settlement -> h.pointValue),
          run.outstanding
        ) must_== ((
          Vector(Left(interimFlow), Right(interimFlow), Left(mainFlow), Right(mainFlow)),
          BigDecimal("1021.94"),
          BigDecimal("821.94"),
          Some(main -> mainPointValue),
          Vector.empty
        ))
      }

      "counts one estimated price per contract and date across opening and carried quantities" >> {
        val next = Start.plusDays(1)
        val days = Vector(
          day(Start, Old, 100, 94, 100, 1, 100, Start, interim = Some(estimated(Start))),
          day(next, Old, 100, 94, 100, 1, 100, next, interim = Some(estimated(next)))
        )
        val add = strategy(_ => FuturesIntent.Add(1, "add"))
        FuturesBacktestEngine
          .simulate(plan(days, 1000), add, Some(seed(100)))
          .map(run => (run.metrics.estimatedMarks, run.estimatedSettlements)) must beRight(
          2 -> Vector(
            FuturesEstimatedSettlement(
              Start,
              Old,
              EstimatedPrice,
              FuturesTestSessions.lastMinute(Start)
            ),
            FuturesEstimatedSettlement(
              next,
              Old,
              EstimatedPrice,
              FuturesTestSessions.lastMinute(next)
            )
          )
        )
      }

      "excludes estimated prices for flat days and contracts closed at the open" >> {
        val session =
          day(Start, Old, 100, 94, 100, 1, 100, Start, interim = Some(estimated(Start)))
        val flat = FuturesBacktestEngine.run(plan(Vector(session), 1000), Hold)
        val closed = result(Vector(session.copy(atCutoff = true)), 1000)
        val runs = Vector(flat.toOption.get, closed)
        runs.map(run => (run.metrics.estimatedMarks, run.estimatedSettlements)) must_==
          Vector(0 -> Vector.empty, 0 -> Vector.empty)
      }

      "reprices both roll legs at the main fixing and posts each fill fee once" >> {
        val outgoing = day(
          Roll,
          Old,
          110,
          120,
          120,
          3,
          100,
          Roll,
          interim = Some(FuturesInterimClearing(95, BigDecimal("0.02")))
        ).active
        val session = day(
          Roll,
          Next,
          200,
          210,
          210,
          5,
          100,
          Roll,
          outgoing = Some(outgoing),
          fee = 250,
          interim = Some(FuturesInterimClearing(190, BigDecimal("0.04")))
        )
        val run = result(Vector(session), 1000)
        val amounts = run.events.collect { case FuturesEvent(_, Clearing(flow, _, marks)) =>
          (flow.contract, flow.amountRub, marks.map(_.interimRub))
        }
        val fees = run.events.collect {
          case FuturesEvent(_, CashPosted(flow)) if flow.kind == FuturesCashKind.Fee =>
            flow.contract -> flow.amountRub
        }
        (amounts, fees, run.metrics.variationRub, run.curve.last.settledRub) must_== ((
          Vector(
            (Old, BigDecimal(20), Vector(BigDecimal(0))),
            (Next, BigDecimal(-40), Vector(BigDecimal(0))),
            (Old, BigDecimal(10), Vector(BigDecimal(20))),
            (Next, BigDecimal(90), Vector(BigDecimal(-40)))
          ),
          Vector(Old -> BigDecimal("-2.50"), Next -> BigDecimal("-2.50")),
          BigDecimal(80),
          BigDecimal(1075)
        ))
      }

      "requires a next-opening exit after an interim shortfall even if main clearing recovers" >> {
        val loss = day(
          Start,
          Old,
          100,
          105,
          105,
          2,
          100,
          Start,
          interim = Some(FuturesInterimClearing(80, Terms.priceStep))
        )
        val next = Start.plusDays(1)
        val liquidation = day(next, Old, 106, 106, 106, 3, 100, next)
        val pending = result(Vector(loss), 110)
        val closed = result(Vector(loss, liquidation), 110)
        val triggers = pending.events.collect { case FuturesEvent(_, MarginCall(trigger, _)) =>
          trigger
        }
        (
          pending.status,
          pending.curve.last.availableRub,
          pending.exitShortfallRub,
          triggers,
          fills(closed).map(_.cause),
          closed.curve.last.settledRub
        ) must_== ((
          FuturesStatus.ExitPending,
          BigDecimal(20),
          Some(BigDecimal(10)),
          Vector(FuturesCallTrigger.InterimClearing),
          Vector(FuturesFillCause.MarginLiquidation),
          BigDecimal(123)
        ))
      }

      "reserves a fill fee when checking interim funds" >> {
        val first = day(Start, Old, 100, 100, 100, 1, 100, Start)
        val next = Start.plusDays(1)
        val reduction = day(
          next,
          Old,
          100,
          101,
          101,
          2,
          100,
          next,
          fee = 200,
          interim = Some(FuturesInterimClearing(99, BigDecimal("1.01")))
        )
        val reduce = strategy(_ => FuturesIntent.Reduce(1, "reduce"))
        val run = FuturesBacktestEngine
          .simulate(plan(Vector(first, reduction), 202), reduce, Some(seed(100, quantity = 2)))
          .toOption
          .get
        (run.status, run.exitShortfallRub, run.curve.last.settledRub) must_== ((
          FuturesStatus.ExitPending,
          Some(BigDecimal(1)),
          BigDecimal(202)
        ))
      }
    }

    "opening decisions" >> {
      "classifies a strategy fill independently of its explanation" >> {
        val first = day(Start, Old, 100, 100, 100, 1, 100, Start.plusDays(1))
        val second = day(Start.plusDays(1), Old, 100, 100, 100, 1, 100, Start.plusDays(2))
        val add = strategy(context =>
          if (context.quantity == 0) FuturesIntent.Add(1, "margin_liquidation")
          else FuturesIntent.Hold("hold")
        )
        val run = FuturesBacktestEngine.run(plan(Vector(first, second), 100), add).toOption.get
        (fills(run).map(_.cause), run.metrics.forcedExits) must_==
          ((Vector(FuturesFillCause.Strategy), 0))
      }

      "uses the prior point value when later clearing prices change" >> {
        val first = day(Start, Old, 100, 100, 100, 1, 100, Start.plusDays(1))
        val second =
          day(Start.plusDays(1), Old, 100, 100, 100, 1, 100, Start.plusDays(2), slippage = 1)
        val alternate =
          second.copy(active = second.active.copy(clearing = FuturesClearingInput(110, 5)))
        val add = strategy(_ => FuturesIntent.Add(1, "enter"))
        val cash = BigDecimal("100.01")
        val original =
          FuturesBacktestEngine.run(plan(Vector(first, second), cash), add).toOption.get
        val changed =
          FuturesBacktestEngine.run(plan(Vector(first, alternate), cash), add).toOption.get
        val expected = Vector((FuturesSide.Buy, 1L, BigDecimal(100), BigDecimal("100.01")))
        def executions(run: FuturesResult) =
          fills(run).map(fill => (fill.side, fill.quantity, fill.rawOpen, fill.price))
        (executions(original), executions(changed)) must_== ((expected, expected))
      }

      "admits an entry at the reserve and rejects it one kopeck below" >> {
        val first = day(Start, Old, 100, 100, 100, 1, 100, Start.plusDays(1))
        val second = day(Start.plusDays(1), Old, 100, 100, 100, 1, 100, Start.plusDays(2))
        val add = strategy(_ => FuturesIntent.Add(1, "enter"))
        val exact = FuturesBacktestEngine.run(plan(Vector(first, second), 100), add).toOption.get
        val short = FuturesBacktestEngine
          .run(plan(Vector(first, second), BigDecimal("99.99")), add)
          .toOption
          .get
        (fills(exact).map(_.quantity), fills(short)) must_== ((Vector(1L), Vector.empty))
      }
    }
  }
}
