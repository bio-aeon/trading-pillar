package st.btu.trading.pillar.strategy.backtest.futures

import cats.syntax.functor.*

import java.time.{Duration, Instant, LocalDate, ZoneOffset}

private[futures] object FuturesTestSessions {
  val Minute: Duration = Duration.ofMinutes(1)
  private val InterimDelay = Duration.ofMinutes(30)
  private val PaymentDelay = Duration.ofHours(1)
  private val DecisionDelay = Duration.ofHours(2)
  private val SourceDigest = "ab" * 32

  private def open(date: LocalDate): Instant = date.atStartOfDay(ZoneOffset.UTC).toInstant

  def session(
    date: LocalDate,
    due: LocalDate,
    interim: Option[FuturesInterimClearing] = None
  ): FuturesSession = {
    val start = open(date)
    FuturesSession(
      date,
      start,
      start.plus(PaymentDelay),
      start.plus(DecisionDelay),
      due,
      interimAt = interim.as(start.plus(InterimDelay))
    )
  }

  def minuteAt(start: Instant): FuturesSettlementOrigin.EstimatedMinuteClose =
    FuturesSettlementOrigin.EstimatedMinuteClose(start, 1, SourceDigest)

  def lastMinute(date: LocalDate): FuturesSettlementOrigin.EstimatedMinuteClose =
    minuteAt(open(date).plus(InterimDelay).minus(Minute))
}
