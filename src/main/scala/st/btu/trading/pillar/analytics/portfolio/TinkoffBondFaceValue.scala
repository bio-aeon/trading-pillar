package st.btu.trading.pillar.analytics.portfolio

import st.btu.trading.pillar.models.domain.{BrokerInstrumentId, Currency}

import java.time.LocalDate

/** The remaining face value of one Tinkoff bond on an inclusive date interval. */
final case class TinkoffBondFaceValue(
  figi: BrokerInstrumentId,
  currency: Currency,
  faceValue: BigDecimal,
  from: LocalDate,
  through: LocalDate
) {
  private[portfolio] def covers(date: LocalDate): Boolean =
    !date.isBefore(from) && !date.isAfter(through)
}

object TinkoffBondFaceValue {
  private val CurrencyCode = "[A-Z]{3}".r

  /** Validated face values for distinct inclusive date intervals for each FIGI. */
  final class Schedule private[TinkoffBondFaceValue] (
    val terms: Vector[TinkoffBondFaceValue],
    byFigi: Map[BrokerInstrumentId, Vector[TinkoffBondFaceValue]]
  ) {
    private[pillar] def forFigi(id: BrokerInstrumentId): Vector[TinkoffBondFaceValue] =
      byFigi.getOrElse(id, Vector.empty)
  }

  object Schedule {

    /** A schedule with no face values. */
    val empty: Schedule = new Schedule(Vector.empty, Map.empty)
  }

  /** A reason a face-value schedule is invalid. */
  sealed abstract class ScheduleError(message: String) extends Exception(message)
  object ScheduleError {

    /** A face value has no FIGI. */
    case object MissingFigi extends ScheduleError("A Tinkoff bond face value requires a FIGI")

    /** A face value has an invalid currency code. */
    final case class InvalidCurrency(figi: BrokerInstrumentId)
        extends ScheduleError(s"Invalid face-value currency for Tinkoff bond ${figi.value}")

    /** A face value is not positive. */
    final case class NonPositiveFaceValue(figi: BrokerInstrumentId)
        extends ScheduleError(s"Face value must be positive for Tinkoff bond ${figi.value}")

    /** A face-value interval has reversed dates. */
    final case class ReversedDates(figi: BrokerInstrumentId)
        extends ScheduleError(s"Face-value dates are reversed for Tinkoff bond ${figi.value}")

    /** Face-value intervals for a FIGI overlap. */
    final case class OverlappingIntervals(figi: BrokerInstrumentId)
        extends ScheduleError(s"Face-value intervals overlap for Tinkoff bond ${figi.value}")
  }

  /** Builds a schedule or identifies an invalid term or overlapping interval. */
  def validateSchedule(terms: Vector[TinkoffBondFaceValue]): Either[ScheduleError, Schedule] = {
    val byFigi = terms.groupBy(_.figi)
    terms.iterator
      .collectFirst {
        case term if term.figi.value.isBlank =>
          ScheduleError.MissingFigi
        case term if !CurrencyCode.matches(term.currency.value) =>
          ScheduleError.InvalidCurrency(term.figi)
        case term if term.faceValue.signum <= 0 =>
          ScheduleError.NonPositiveFaceValue(term.figi)
        case term if term.from.isAfter(term.through) =>
          ScheduleError.ReversedDates(term.figi)
      }
      .orElse {
        byFigi.iterator.collectFirst {
          case (figi, periods) if overlaps(periods.sortBy(_.from)) =>
            ScheduleError.OverlappingIntervals(figi)
        }
      }
      .toLeft(new Schedule(terms, byFigi))
  }

  private def overlaps(periods: Vector[TinkoffBondFaceValue]): Boolean =
    periods.iterator.zip(periods.iterator.drop(1)).exists { case (earlier, later) =>
      !later.from.isAfter(earlier.through)
    }
}
