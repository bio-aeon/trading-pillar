package st.btu.trading.pillar.alerts

import cats.effect.{Clock, Ref, Sync}
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import cats.{Applicative, Monad}
import st.btu.trading.pillar.data.UtcClock
import tofu.logging.{Logging, Logs}

import java.time.temporal.ChronoUnit
import java.time.{Duration as JDuration, Instant, ZonedDateTime}
import scala.concurrent.duration.{Duration, FiniteDuration}

/** Infrastructure-level alerts (a sync failure, a crashed process loop, ...), as opposed to the
  * per-symbol or per-strategy alerts raised directly through `AlertDispatcher`. `raise`'s rule key
  * is `"system:<name>"`, its kind is always `AlertKind.System`, and it is delivered through the
  * same dispatcher (so the usual guard chain still applies, minus quiet hours) to every channel the
  * caller configured.
  *
  * An alert that tells of a condition, such as a crashed loop, is open from its first raise until
  * `resolve` tells that the condition has cleared.
  */
trait SystemAlerts[F[_]] {

  /** Raises a system alert named `name` with the given `title` and `body`. */
  def raise(name: String, title: String, body: String): F[Unit]

  /** Tells that the condition the alert `name` told of has cleared. If a raise of the alert was
    * delivered since the condition began, the notice `resolved:<name>` follows, titled `Resolved:
    * <the alert's title>`, with the instant the alert was first raised, the instant it resolved and
    * the time between; otherwise nothing is sent.
    */
  def resolve(name: String): F[Unit]
}

object SystemAlerts {

  /** A [[SystemAlerts]] that discards every call; for tests and optional wiring. */
  def noop[F[_]: Applicative]: SystemAlerts[F] = new SystemAlerts[F] {
    def raise(name: String, title: String, body: String): F[Unit] = Applicative[F].unit
    def resolve(name: String): F[Unit] = Applicative[F].unit
  }
}

/** Delivers system alerts through an [[AlertDispatcher]] and keeps the open ones in memory, so a
  * restart forgets them and no notice follows an alert raised before it. A notice goes out without
  * a cooldown, since each follows an alert that was delivered. A notice that no channel could
  * deliver, or whose dispatch failed, leaves its alert open, so the next `resolve` tries again.
  */
final class SystemAlertsImpl[F[_]: Logging] private (
  dispatcher: AlertDispatcher[F],
  channels: List[String],
  policy: DeliveryPolicy,
  open: Ref[F, Map[String, SystemAlertsImpl.OpenAlert]]
)(implicit F: Monad[F], clock: Clock[F])
    extends SystemAlerts[F] {
  import SystemAlertsImpl.*

  private val noticePolicy = policy.copy(cooldown = NoCooldown)

  def raise(name: String, title: String, body: String): F[Unit] =
    for {
      now <- UtcClock.nowUtc[F]
      outcome <- dispatcher.dispatch(systemAlert(name, title, body, now), policy, channels)
      delivered = isDelivered(outcome)
      _ <- open.update(alerts =>
        alerts.updated(
          name,
          alerts.get(name).fold(OpenAlert(title, now.toInstant, delivered))(_.raised(delivered))
        )
      )
    } yield ()

  def resolve(name: String): F[Unit] =
    open.get.map(_.get(name)).flatMap {
      case Some(alert) if alert.delivered => notice(name, alert)
      case Some(_) => open.update(_ - name)
      case None => F.unit
    }

  private def notice(name: String, alert: OpenAlert): F[Unit] =
    for {
      now <- UtcClock.nowUtc[F]
      text = resolvedText(alert.since, now.toInstant)
      notice = systemAlert(s"$ResolvedPrefix$name", s"Resolved: ${alert.title}", text, now)
      outcome <- dispatcher.dispatch(notice, noticePolicy, channels)
      _ <- F.unlessA(
        outcome == DispatchOutcome.Suppressed(AlertDispatcherImpl.Reason.DeliveryFailed)
      )(open.update(_ - name))
    } yield ()
}

object SystemAlertsImpl {

  private val RuleKeyPrefix = "system:"
  private val ResolvedPrefix = "resolved:"
  private val NoCooldown: FiniteDuration = Duration.Zero

  /** An alert from its first raise since its condition last cleared. */
  private[alerts] final case class OpenAlert(title: String, since: Instant, delivered: Boolean) {
    def raised(deliveredNow: Boolean): OpenAlert = copy(delivered = delivered || deliveredNow)
  }

  private def systemAlert(name: String, title: String, body: String, at: ZonedDateTime): Alert =
    Alert(s"$RuleKeyPrefix$name", None, AlertKind.System, title, body, None, at)

  private def isDelivered(outcome: DispatchOutcome): Boolean =
    outcome match {
      case DispatchOutcome.Delivered(_) => true
      case DispatchOutcome.Suppressed(_) => false
    }

  private def resolvedText(since: Instant, at: Instant): String =
    s"First raised at ${since.truncatedTo(ChronoUnit.SECONDS)} and resolved at " +
      s"${at.truncatedTo(ChronoUnit.SECONDS)}, after ${spanText(JDuration.between(since, at))}."

  // The days, hours and minutes of the span that are not zero. A clock set back reads as no time.
  private def spanText(span: JDuration): String = {
    val parts = List(
      span.toDays -> "day",
      span.toHoursPart.toLong -> "hour",
      span.toMinutesPart.toLong -> "minute"
    ).collect { case (count, unit) if count > 0 => s"$count $unit${if (count == 1) "" else "s"}" }
    if (parts.isEmpty) "less than a minute" else parts.mkString(" ")
  }

  /** Wires a [[SystemAlerts]] that delivers through `dispatcher` to `channels` under `policy`
    * (default: 1 hour cooldown, no quiet hours - irrelevant here since the dispatcher bypasses that
    * guard for `AlertKind.System` regardless), with no alert open.
    */
  def create[I[_]: Sync, F[_]: Sync](
    dispatcher: AlertDispatcher[F],
    channels: List[String],
    policy: DeliveryPolicy = DeliveryPolicy()
  )(implicit logs: Logs[I, F]): I[SystemAlerts[F]] =
    for {
      open <- Ref.in[I, F, Map[String, OpenAlert]](Map.empty)
      alerts <- logs
        .forService[SystemAlerts[F]]
        .map(implicit log => new SystemAlertsImpl[F](dispatcher, channels, policy, open))
    } yield alerts
}
