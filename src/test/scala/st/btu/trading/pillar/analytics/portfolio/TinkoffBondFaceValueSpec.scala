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
        TinkoffBondFaceValue.validateSchedule(Vector(valid.copy(faceValue = 0))) must
          beLeft(TinkoffBondFaceValue.ScheduleError.NonPositiveFaceValue(figi))
        TinkoffBondFaceValue.validateSchedule(Vector(valid.copy(faceValue = -1))) must
          beLeft(TinkoffBondFaceValue.ScheduleError.NonPositiveFaceValue(figi))
      }

      "rejects reversed dates" >> {
        TinkoffBondFaceValue.validateSchedule(
          Vector(valid.copy(from = last, through = first))
        ) must beLeft(TinkoffBondFaceValue.ScheduleError.ReversedDates(figi))
      }

      "rejects intervals that share an inclusive endpoint" >> {
        val next = valid.copy(from = last, through = last.plusDays(1))
        TinkoffBondFaceValue.validateSchedule(Vector(valid, next)) must
          beLeft(TinkoffBondFaceValue.ScheduleError.OverlappingIntervals(figi))
      }

      "rejects a missing FIGI" >> {
        TinkoffBondFaceValue.validateSchedule(
          Vector(valid.copy(figi = BrokerInstrumentId("")))
        ) must
          beLeft(TinkoffBondFaceValue.ScheduleError.MissingFigi)
      }

      "rejects an invalid face-value currency" >> {
        TinkoffBondFaceValue.validateSchedule(Vector(valid.copy(currency = Currency("RU")))) must
          beLeft(TinkoffBondFaceValue.ScheduleError.InvalidCurrency(figi))
      }

      "indexes valid terms by FIGI" >> {
        val other = valid.copy(figi = BrokerInstrumentId("BOND2"))
        val schedule =
          TinkoffBondFaceValue
            .validateSchedule(Vector(valid, other))
            .fold(error => throw error, identity)
        schedule.forFigi(figi) must_== Vector(valid)
        schedule.forFigi(other.figi) must_== Vector(other)
      }
    }
  }
}
