package st.btu.trading.pillar.strategy.backtest.futures

import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.{Broker, BrokerInstrumentId, InstrumentKey}
import st.btu.trading.pillar.models.market.Ticker
import st.btu.trading.pillar.strategy.StrategyId

import java.time.{Instant, LocalDate, YearMonth, ZoneOffset}

class FuturesComparisonsSpec extends Specification {
  private val Start = LocalDate.of(2024, 1, 1)
  private val Key = InstrumentKey(Broker.Tinkoff, BrokerInstrumentId("future"))
  private val Published = Instant.parse("2023-12-01T00:00:00Z")
  private val Sessions = (0 to 10).toVector.map { i =>
    val date = Start.plusDays(i.toLong)
    val open = date.atStartOfDay(ZoneOffset.UTC).toInstant
    FuturesSession(date, open, open.plusSeconds(3600), open.plusSeconds(7200), date.plusDays(1))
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
  private val Factory = new FuturesStrategyFactory {
    val id = HoldId
    val version = "1"
    def build(overrides: Map[String, String]): Either[String, FuturesStrategy] = Right(
      new FuturesStrategy {
        val id = HoldId
        val warmupBars = 1
        val parameters = Map("period" -> overrides.getOrElse("period", "1"))
        val supportsSignedPrices = true
        def decide(context: FuturesDecision): FuturesIntent =
          if (parameters("period") == "2" && context.quantity == 0) FuturesIntent.Add(1, "enter")
          else FuturesIntent.Hold("hold")
      }
    )
  }
  private val Selector = FuturesSelection.Contract(Key)
  private val Range = FuturesRange(Start, Start.plusDays(4))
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
          Map("period" -> (BigDecimal(1), BigDecimal(2), BigDecimal(1)))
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
        FuturesComparisons.sweep(
          Market,
          Selector,
          Range,
          Profile,
          Factory,
          Map("period" -> (BigDecimal(1), BigDecimal(2), BigDecimal(1)))
        ) must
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
        val mode = FuturesWalkForwardMode.Selected(
          Map("period" -> (BigDecimal(1), BigDecimal(2), BigDecimal(1)))
        )
        FuturesComparisons.walkForward(Market, Selector, Range, Profile, Factory, mode, 3, 2) must
          beRight[FuturesWalkForwardResult].like { case result =>
            result.windows.head.status must_== FuturesWindowStatus.NoWinner
            result.summary.definedReturns must_== 0
          }
      }
    }

    "fixed walk-forward" >> {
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
