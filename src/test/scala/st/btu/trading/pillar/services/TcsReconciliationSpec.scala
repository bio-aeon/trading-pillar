package st.btu.trading.pillar.services

import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.tcs.{TcsPosition, TcsPositions}
import st.btu.trading.pillar.services.TcsReconciliation.{Difference, Holding}
import st.btu.trading.pillar.testkit.MarketDataFakes.instrumentKey

class TcsReconciliationSpec extends Specification {

  private val sberFigi = "BBG004730N88"
  private val gazpFigi = "BBG004730RP0"
  private val sber = instrumentKey(sberFigi)
  private val gazp = instrumentKey(gazpFigi)
  private val rub = Currency("RUB")

  private def reported(
    instruments: List[(String, BigDecimal)] = Nil,
    money: List[(String, BigDecimal)] = Nil
  ): TcsPositions =
    TcsPositions(
      instruments.map { case (figi, units) => TcsPosition(Figi(figi), None, units) },
      money.map { case (code, amount) => Currency(code) -> amount }.toMap,
      limitsLoading = false
    )

  "TcsReconciliation" >> {
    "differences" >> {
      "are none when every position and every currency matches" >> {
        TcsReconciliation.differences(
          Map(sber -> BigDecimal(10)),
          Map(rub -> BigDecimal(100)),
          reported(List(sberFigi -> 10), List("RUB" -> 100))
        ) must beEmpty
      }

      "name a position whose units differ, with both amounts" >> {
        TcsReconciliation.differences(
          Map(sber -> BigDecimal(10)),
          Map.empty,
          reported(List(sberFigi -> 12))
        ) must_==
          List(Difference(Holding.Position(sber), 10, 12))
      }

      "count a position on one side only as zero on the other, in the order of the instruments" >> {
        TcsReconciliation.differences(
          Map(sber -> BigDecimal(10)),
          Map.empty,
          reported(List(gazpFigi -> 5))
        ) must_==
          List(Difference(Holding.Position(sber), 10, 0), Difference(Holding.Position(gazp), 0, 5))
      }

      "compare the money in each currency, one side only counting as zero, after the positions" >> {
        TcsReconciliation.differences(
          Map(sber -> BigDecimal(10)),
          Map(rub -> BigDecimal("-26283.87"), Currency("USD") -> BigDecimal("-1.47")),
          reported(Nil, List("RUB" -> BigDecimal(1500), "EUR" -> BigDecimal(3)))
        ) must_== List(
          Difference(Holding.Position(sber), 10, 0),
          Difference(Holding.Money(Currency("EUR")), 0, 3),
          Difference(Holding.Money(rub), BigDecimal("-26283.87"), 1500),
          Difference(Holding.Money(Currency("USD")), BigDecimal("-1.47"), 0)
        )
      }

      "leave out a position at another broker" >> {
        val atIb = InstrumentKey(Broker.Ibkr, BrokerInstrumentId("265598"))
        TcsReconciliation.differences(
          Map(atIb -> BigDecimal(3)),
          Map.empty,
          reported()
        ) must beEmpty
      }
    }
  }
}
