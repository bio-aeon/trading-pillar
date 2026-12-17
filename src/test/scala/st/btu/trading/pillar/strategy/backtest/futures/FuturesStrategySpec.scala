package st.btu.trading.pillar.strategy.backtest.futures

import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.{Broker, BrokerInstrumentId, InstrumentKey}
import st.btu.trading.pillar.strategy.StrategyId

import java.time.LocalDate

class FuturesStrategySpec extends Specification {
  private val Contract = InstrumentKey(Broker.Tinkoff, BrokerInstrumentId("future"))
  private val Start = LocalDate.of(2024, 1, 1)
  private val Factory =
    new FuturesMovingAverageCrossoverFactory(StrategyId("ma-cross-50-200"), 50, 200)

  private def context(closes: Vector[Int], quantity: Long): FuturesDecision = {
    val bars = closes.zipWithIndex.map { case (close, i) =>
      val price = BigDecimal(close)
      FuturesSignalBar(Start.plusDays(i.toLong), Contract, price, price, price, price, 0, 0)
    }
    FuturesDecision("family", Contract, bars, quantity, None, 10000, 10000)
  }

  "FuturesMovingAverageCrossoverFactory" >> {
    "parameter overrides" >> {
      "retain the requested identifier while selecting new periods" >> {
        Factory.build(Map("fast" -> "2", "slow" -> "3")) must beRight[FuturesStrategy].like {
          case strategy =>
            strategy.id must_== Factory.id
            strategy.warmupBars must_== 4
            strategy.parameters must_== Map("fast" -> "2", "slow" -> "3")
        }
      }

      "reject invalid periods and unknown keys" >> {
        Factory.build(Map("fast" -> "50", "slow" -> "50")) must beLeft[String]
        Factory.build(Map("fast" -> "bad")) must beLeft[String]
        Factory.build(Map("unknown" -> "1")) must beLeft[String]
        Factory.build(Map("slow" -> Int.MaxValue.toString)) must beLeft[String]
      }
    }

    "crossover decisions" >> {
      val strategy = Factory.build(Map("fast" -> "2", "slow" -> "3")).toOption.get

      "request available capacity on an upward crossing with signed prices" >> {
        strategy
          .decide(context(Vector(0, -1, -2, 2), 0)) must beAnInstanceOf[FuturesIntent.Capacity]
      }

      "exit a holding on a downward crossing" >> {
        strategy.decide(context(Vector(0, 1, 2, -2), 1)) must beAnInstanceOf[FuturesIntent.Exit]
      }

      "hold when history is insufficient" >> {
        strategy.decide(context(Vector(1, 2), 0)) must beAnInstanceOf[FuturesIntent.Hold]
      }
    }
  }
}
