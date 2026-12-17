package st.btu.trading.pillar.strategy.backtest.futures

import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.{Broker, BrokerInstrumentId, InstrumentKey}
import st.btu.trading.pillar.strategy.StrategyId

import java.time.{Instant, LocalDate, ZoneOffset}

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
    slippage: Int = 0
  ): FuturesTradingDay = {
    val openAt = date.atStartOfDay(ZoneOffset.UTC).toInstant
    val clearing = FuturesClearingInput(settlement, pointValue * BigDecimal("0.01"))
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
      FuturesSession(date, openAt, openAt.plusSeconds(3600), openAt.plusSeconds(7200), due),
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
