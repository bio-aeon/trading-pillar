package st.btu.trading.pillar.analytics.portfolio

import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.{BrokerInstrumentId, Currency}

import java.time.LocalDate

class TinkoffBondFaceValueSpec extends Specification {
  private val figi = BrokerInstrumentId("BOND1")
  private val rub = Currency("RUB")
  private val first = LocalDate.of(2026, 1, 1)
  private val last = first.plusDays(2)
  private val valid = TinkoffBondFaceValue(figi, rub, BigDecimal(1000), first, last)

  "TinkoffBondFaceValue" >> {
    "schedule validation" >> {
      "rejects zero and negative face values" >> {
        TinkoffBondFaceValue.validateSchedule(Vector(valid.copy(faceValue = 0))) must beLeft
        TinkoffBondFaceValue.validateSchedule(Vector(valid.copy(faceValue = -1))) must beLeft
      }

      "rejects reversed dates" >> {
        TinkoffBondFaceValue.validateSchedule(
          Vector(valid.copy(from = last, through = first))
        ) must beLeft
      }

      "rejects intervals that share an inclusive endpoint" >> {
        val next = valid.copy(from = last, through = last.plusDays(1))
        TinkoffBondFaceValue.validateSchedule(Vector(valid, next)) must beLeft
      }
    }
  }
}
