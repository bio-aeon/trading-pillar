package st.btu.trading.pillar.strategy.backtest.futures

import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.{Broker, BrokerInstrumentId, InstrumentKey}
import st.btu.trading.pillar.models.market.Ticker
import st.btu.trading.pillar.strategy.StrategyId

import java.time.{Instant, LocalDate, YearMonth}

class FuturesComparisonsSpec extends Specification {
  private val Start = LocalDate.of(2024, 1, 1)
  private val Key = InstrumentKey(Broker.Tinkoff, BrokerInstrumentId("future"))
  private val Published = Instant.parse("2023-12-01T00:00:00Z")
  private val Sessions = (0 to 10).toVector.map { i =>
    val date = Start.plusDays(i.toLong)
    FuturesTestSessions.session(date, date.plusDays(1))
  }
  private val Terms =
    FuturesContractTerms(Start, Start.plusDays(10), Published, 1, 1, "USD", 1, "rule")
  private val Contract = FuturesContract(
    Key,
    Ticker("FUT"),
    "FUT",
    "board",
    YearMonth.of(2024, 3),
    Start,
    Start.plusDays(9),
    Start.plusDays(10),
    Vector(Terms)
  )
  private val Bars = Sessions.map(s =>
    FuturesRawBar(Key, s.date, 100, 100, 100, 100, 1, Some(FuturesClearingInput(100, 1)))
  )
  private val Market = FuturesMarket(
    FuturesFamily("family"),
    Start,
    Start.plusDays(10),
    "scenario",
    Sessions,
    Vector(Contract),
    Bars
  )
  private val Profile = FuturesProfile(
    "test",
    10000,
    1,
    0,
    0,
    Vector(FuturesReserve(Key, Start, Start.plusDays(10), Published, 100))
  )
  private val HoldId = StrategyId("hold")
  private val EntryId = StrategyId("enter")
  private val Period = "period"
  private val PeriodGrid = Map(Period -> (BigDecimal(1), BigDecimal(2), BigDecimal(1)))
  private val Factory = new FuturesStrategyFactory {
    val id = HoldId
    val version = "1"
    def build(overrides: Map[String, String]): Either[String, FuturesStrategy] = Right(
      new FuturesStrategy {
        val id = HoldId
        val warmupBars = 1
        val parameters = Map(Period -> overrides.getOrElse(Period, "1"))
        val supportsSignedPrices = true
        def decide(context: FuturesDecision): FuturesIntent =
          if (parameters(Period) == "2" && context.quantity == 0) FuturesIntent.Add(1, "enter")
          else FuturesIntent.Hold("hold")
      }
    )
  }
  private val Selector = FuturesSelection.Contract(Key)
  private val Range = FuturesRange(Start, Start.plusDays(4))
  private val SelectionMode = FuturesWalkForwardMode.Selected(PeriodGrid)

  private def marketWithEstimatedClearing: FuturesMarket = {
    val ordinarySettlement = BigDecimal(101)
    val estimatedDates = Set(Start.plusDays(1), Start.plusDays(3), Range.to)
    val estimates = estimatedDates.map { date =>
      date -> FuturesInterimClearing(ordinarySettlement, 1, FuturesTestSessions.lastMinute(date))
    }.toMap
    val sessions = Sessions.map { original =>
      estimates.get(original.date).fold(original) { estimate =>
        FuturesTestSessions.session(original.date, original.date, Some(estimate))
      }
    }
    val bars = Bars.map { bar =>
      val settlement = if (bar.date == Start.plusDays(2)) BigDecimal(103) else ordinarySettlement
      bar.copy(
        high = settlement,
        close = settlement,
        clearing = Some(FuturesClearingInput(settlement, 1, estimates.get(bar.date)))
      )
    }
    Market.copy(sessions = sessions, bars = bars)
  }

  private val EntryFactory = new FuturesStrategyFactory {
    val id = EntryId
    val version = "1"
    def build(overrides: Map[String, String]): Either[String, FuturesStrategy] = Right(
      new FuturesStrategy {
        val id = EntryId
        val warmupBars = 1
        val parameters = Map.empty[String, String]
        val supportsSignedPrices = true
        def decide(context: FuturesDecision): FuturesIntent =
          if (context.quantity == 0) FuturesIntent.Add(1, "enter") else FuturesIntent.Hold("hold")
      }
    )
  }

  "FuturesComparisons" >> {
    "sweep" >> {
      "fails when a candidate needs a missing market risk input on the roll" >> {
        val next = InstrumentKey(Broker.Tinkoff, BrokerInstrumentId("successor"))
        val successor = Contract.copy(
          key = next,
          maturity = YearMonth.of(2024, 6),
          lastTrade = Start.plusDays(20),
          finalPayment = Start.plusDays(21)
        )
        val nextBars = Bars.filterNot(_.date == Start.plusDays(3)).map(_.copy(contract = next))
        val chain = Market.copy(contracts = Vector(Contract, successor), bars = Bars ++ nextBars)
        val profile =
          Profile.copy(reserves = Profile.reserves ++ Profile.reserves.map(_.copy(contract = next)))
        FuturesComparisons.sweep(
          chain,
          FuturesSelection.Chain(Market.family, 5),
          Range,
          profile,
          Factory,
          PeriodGrid
        ) must beLeft[FuturesFailure].like { case FuturesFailure.Input(date, key, field, _) =>
          (date, key, field) must_== ((Start.plusDays(4), next, "risk point value"))
        }
      }

      "rejects a grid larger than the limit before simulation" >> {
        FuturesComparisons.sweep(
          Market,
          Selector,
          Range,
          Profile,
          Factory,
          Map("period" -> (BigDecimal(1), BigDecimal(101), BigDecimal(1)))
        ) must beLeft[FuturesFailure]
      }

      "keeps completed points with undefined Sharpe out of the ranking" >> {
        FuturesComparisons.sweep(Market, Selector, Range, Profile, Factory, PeriodGrid) must
          beRight[FuturesSweepResult].like { case result =>
            result.points must haveSize(2)
            result.ranked must beEmpty
          }
      }
    }

    "walk-forward selection" >> {
      "rejects warmup that relies on a session before coverage" >> {
        val warmupFactory = new FuturesStrategyFactory {
          val id = HoldId
          val version = "1"
          def build(overrides: Map[String, String]): Either[String, FuturesStrategy] =
            Factory.build(overrides).map { strategy =>
              new FuturesStrategy {
                val id = strategy.id
                val warmupBars = 2
                val parameters = strategy.parameters
                val supportsSignedPrices = strategy.supportsSignedPrices
                def decide(context: FuturesDecision): FuturesIntent = strategy.decide(context)
              }
            }
        }
        FuturesComparisons.walkForward(
          Market.copy(coveredFrom = Start.plusDays(1)),
          Selector,
          FuturesRange(Start.plusDays(1), Start.plusDays(5)),
          Profile,
          warmupFactory,
          FuturesWalkForwardMode.Fixed(Map.empty),
          3,
          2
        ) must beLeft[FuturesFailure].like { case FuturesFailure.History(required, available) =>
          (required, available) must_== ((2, 1))
        }
      }

      "reports no winner when training Sharpe is undefined" >> {
        FuturesComparisons.walkForward(
          Market,
          Selector,
          Range,
          Profile,
          Factory,
          SelectionMode,
          3,
          2
        ) must
          beRight[FuturesWalkForwardResult].like { case result =>
            val window = result.windows.head
            (window.status, window.trainingEstimatedMarks, window.testEstimatedMarks) must_==
              ((FuturesWindowStatus.NoWinner, None, None))
            result.summary.definedReturns must_== 0
          }
      }

      "reports estimates from the winning training run and the fresh test" >> {
        FuturesComparisons.walkForward(
          marketWithEstimatedClearing,
          Selector,
          Range,
          Profile,
          Factory,
          SelectionMode,
          3,
          2
        ) must beRight[FuturesWalkForwardResult].like { case result =>
          val window = result.windows.head
          (window.parameters, window.trainingEstimatedMarks, window.testEstimatedMarks) must_==
            ((Map("period" -> "2"), Some(1), Some(1)))
        }
      }

      "retains the winning training count when a test bar is missing" >> {
        val complete = marketWithEstimatedClearing
        val missing = complete.copy(bars = complete.bars.filterNot(_.date == Range.to))
        FuturesComparisons.walkForward(
          missing,
          Selector,
          Range,
          Profile,
          Factory,
          SelectionMode,
          3,
          2
        ) must beRight[FuturesWalkForwardResult].like { case result =>
          val window = result.windows.head
          (window.status, window.trainingEstimatedMarks, window.testEstimatedMarks) must_==
            ((FuturesWindowStatus.Failed(s"${Range.to} future bar - missing"), Some(1), None))
        }
      }
    }

    "fixed walk-forward" >> {
      "counts the first test day's estimate against the inherited position" >> {
        FuturesComparisons.walkForward(
          marketWithEstimatedClearing,
          Selector,
          Range,
          Profile,
          EntryFactory,
          FuturesWalkForwardMode.Fixed(Map.empty),
          3,
          2
        ) must beRight[FuturesWalkForwardResult].like { case result =>
          val window = result.windows.head
          (window.trainingEstimatedMarks, window.testEstimatedMarks) must_==
            ((Some(1), Some(2)))
        }
      }

      "reports missing archive data for a scheduled test interval" >> {
        FuturesComparisons.walkForward(
          Market.copy(coveredTo = Start.plusDays(2)),
          Selector,
          FuturesRange(Start, Start.plusDays(5)),
          Profile,
          Factory,
          FuturesWalkForwardMode.Fixed(Map.empty),
          trainingDays = 3,
          testDays = 3
        ) must beRight[FuturesWalkForwardResult].like { case result =>
          result.windows.head.status must_==
            FuturesWindowStatus.Failed("Scoring range is outside archive coverage")
        }
      }

      "reports training insolvency separately from a test return" >> {
        val prices = Bars.map { bar =>
          if (bar.date == Start.plusDays(1))
            bar.copy(clearing = Some(FuturesClearingInput(1, 10)))
          else if (bar.date.isAfter(Start.plusDays(1)))
            bar.copy(
              open = 1,
              high = 1,
              low = 1,
              close = 1,
              clearing = Some(FuturesClearingInput(1, 10))
            )
          else bar
        }
        FuturesComparisons.walkForward(
          Market.copy(bars = prices),
          Selector,
          Range,
          Profile.copy(initialRub = 500),
          EntryFactory,
          FuturesWalkForwardMode.Fixed(Map.empty),
          3,
          2
        ) must beRight[FuturesWalkForwardResult].like { case result =>
          val test = result.windows.head
          (
            test.status,
            test.baselineRub,
            test.netRub,
            test.totalReturn,
            test.terminalStatus
          ) must_==
            ((
              FuturesWindowStatus.TrainingInsolvent,
              Some(BigDecimal(-490)),
              Some(BigDecimal(0)),
              None,
              Some(FuturesStatus.Insolvent)
            ))
        }
      }

      "carries the training position into the test" >> {
        FuturesComparisons.walkForward(
          Market,
          Selector,
          Range,
          Profile,
          EntryFactory,
          FuturesWalkForwardMode.Fixed(Map.empty),
          3,
          2
        ) must
          beRight[FuturesWalkForwardResult].like { case result =>
            result.windows.head.inherited.map(_.quantity) must beSome(1L)
            result.windows.head.netRub must beSome(BigDecimal(0))
            result.windows.head.testClosedTrips must beSome(0)
            result.windows.head.testWinRate must beNone
            result.windows.head.trainingEstimatedMarks must beSome(0)
            result.windows.head.testEstimatedMarks must beSome(0)
          }
      }

      "excludes an inherited exit while counting a later test trip" >> {
        val holding = FuturesHolding(Key, 1, Start, 100, 1)
        def point(day: Int, open: Boolean): FuturesEquityPoint =
          FuturesEquityPoint(
            Start.plusDays(day.toLong),
            10000,
            10000,
            10000,
            0,
            0,
            0,
            Option.when(open)(holding)
          )
        val curve = Vector(point(1, false), point(2, true), point(3, false))
        FuturesStatistics.testTrips(curve, Vector.empty, 1) must_== Vector(BigInt(0))
      }
    }
  }
}
