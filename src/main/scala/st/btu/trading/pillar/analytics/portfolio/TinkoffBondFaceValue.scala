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

  /** Checks that the positive face values have currency codes and unambiguous date intervals. */
  def validateSchedule(terms: Vector[TinkoffBondFaceValue]): Either[String, Unit] =
    terms.iterator
      .collectFirst {
        case term if term.figi.value.isBlank =>
          "A Tinkoff bond face value requires a FIGI"
        case term if !CurrencyCode.matches(term.currency.value) =>
          s"Invalid face-value currency for Tinkoff bond ${term.figi.value}"
        case term if term.faceValue.signum <= 0 =>
          s"Face value must be positive for Tinkoff bond ${term.figi.value}"
        case term if term.from.isAfter(term.through) =>
          s"Face-value dates are reversed for Tinkoff bond ${term.figi.value}"
      }
      .orElse {
        terms.groupBy(_.figi).iterator.collectFirst {
          case (figi, periods) if overlaps(periods.sortBy(_.from)) =>
            s"Face-value intervals overlap for Tinkoff bond ${figi.value}"
        }
      }
      .toLeft(())

  private def overlaps(periods: Vector[TinkoffBondFaceValue]): Boolean =
    periods.iterator.zip(periods.iterator.drop(1)).exists { case (earlier, later) =>
      !later.from.isAfter(earlier.through)
    }
}
