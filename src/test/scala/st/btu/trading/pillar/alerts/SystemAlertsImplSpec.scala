package st.btu.trading.pillar.alerts

import cats.effect.IO
import cats.effect.testing.specs2.CatsEffect
import org.specs2.mutable.Specification
import st.btu.trading.pillar.testkit.AlertFakes.{
  FakeAlertChannelWithOutage,
  FakeAlertHistoryStorageWithOutage
}
import st.btu.trading.pillar.testkit.MarketDataFakes.delayForIO
import st.btu.trading.pillar.testkit.{AlertFakes, VirtualTime}
import tofu.logging.{Logging, Logs}

import java.time.Instant
import scala.concurrent.duration.*

class SystemAlertsImplSpec extends Specification with CatsEffect {

  private implicit val logs: Logs[IO, IO] =
    Logs.const[IO, IO](Logging.Make.plain[IO].forService[SystemAlertsImpl[IO]])

  private val crashed = "process-crashed:tcs-portfolio-sync:1"
  private val crashTitle = "Tcs portfolio sync:1 process crashed"
  private val resolvedTitle = s"Resolved: $crashTitle"

  private final case class Fixture(
    alerts: SystemAlerts[IO],
    dispatcher: AlertDispatcher[IO],
    channel: FakeAlertChannelWithOutage,
    history: FakeAlertHistoryStorageWithOutage
  ) {
    def crash(failure: String = "timeout"): IO[Unit] =
      alerts.raise(crashed, crashTitle, s"Loop failure: $failure")

    def resolve: IO[Unit] = alerts.resolve(crashed)

    def deliveredTitles: IO[List[String]] = channel.sentAlerts.map(_.map(_.title))

    def notices: IO[List[Alert]] =
      channel.sentAlerts.map(_.filter(_.ruleKey == s"system:resolved:$crashed"))
  }

  // On the virtual clock an example starts at the epoch, which the expected instants show.
  private def fixture: IO[Fixture] =
    for {
      channel <- AlertFakes.alertChannelWithOutage()
      history <- AlertFakes.alertHistoryStorageWithOutage()
      dispatcher <- AlertDispatcherImpl.create[IO, IO](List(channel), history)
      alerts <- SystemAlertsImpl.create[IO, IO](dispatcher, List(channel.name))
    } yield Fixture(alerts, dispatcher, channel, history)

  "SystemAlertsImpl" >> {
    "resolve" >> {
      "notices a delivered alert with when it was first raised and when it resolved" >>
        VirtualTime.run {
          for {
            f <- fixture
            _ <- f.crash()
            _ <- IO.sleep(3.minutes + 20.seconds)
            _ <- f.resolve
            notices <- f.notices
          } yield notices.map(notice => (notice.ruleKey, notice.title, notice.body)) must_== List(
            (
              "system:resolved:process-crashed:tcs-portfolio-sync:1",
              resolvedTitle,
              "First raised at 1970-01-01T00:00:00Z and resolved at 1970-01-01T00:03:20Z, " +
                "after 3 minutes."
            )
          )
        }

      "dates the condition from its first raise when only a later one was delivered" >>
        VirtualTime.run {
          for {
            f <- fixture
            _ <- f.dispatcher.mute(Instant.EPOCH.plusSeconds(60))
            _ <- f.crash("timeout")
            _ <- IO.sleep(2.minutes)
            _ <- f.crash("unavailable")
            _ <- IO.sleep(1.hour + 3.minutes)
            _ <- f.resolve
            notices <- f.notices
          } yield notices.map(_.body) must_== List(
            "First raised at 1970-01-01T00:00:00Z and resolved at 1970-01-01T01:05:00Z, " +
              "after 1 hour 5 minutes."
          )
        }

      "notices every delivered alert, however soon after the previous notice" >>
        VirtualTime.run {
          for {
            f <- fixture
            _ <- f.crash()
            _ <- IO.sleep(59.minutes)
            _ <- f.resolve
            _ <- IO.sleep(2.minutes)
            _ <- f.crash()
            _ <- IO.sleep(1.minute)
            _ <- f.resolve
            titles <- f.deliveredTitles
          } yield titles must_== List(crashTitle, resolvedTitle, crashTitle, resolvedTitle)
        }

      "tries a notice no channel could deliver again at the next resolve" >>
        VirtualTime.run {
          for {
            f <- fixture
            _ <- f.crash()
            _ <- IO.sleep(5.minutes)
            _ <- f.channel.startOutage
            _ <- f.resolve
            _ <- f.channel.endOutage
            _ <- IO.sleep(2.minutes)
            _ <- f.resolve
            notices <- f.notices
          } yield notices.map(_.body) must_== List(
            "First raised at 1970-01-01T00:00:00Z and resolved at 1970-01-01T00:07:00Z, " +
              "after 7 minutes."
          )
        }

      "tries a notice again at the next resolve when the alert history was unavailable" >>
        VirtualTime.run {
          for {
            f <- fixture
            _ <- f.crash()
            _ <- IO.sleep(5.minutes)
            _ <- f.history.startOutage
            failed <- f.resolve.attempt
            _ <- f.history.endOutage
            _ <- IO.sleep(2.minutes)
            _ <- f.resolve
            notices <- f.notices
          } yield {
            failed must beLeft[Throwable]
            notices.map(_.body) must_== List(
              "First raised at 1970-01-01T00:00:00Z and resolved at 1970-01-01T00:07:00Z, " +
                "after 7 minutes."
            )
          }
        }

      "sends nothing for an alert the cooldown held back" >>
        VirtualTime.run {
          for {
            f <- fixture
            _ <- f.crash()
            _ <- IO.sleep(1.minute)
            _ <- f.resolve
            _ <- IO.sleep(29.minutes)
            _ <- f.crash()
            _ <- IO.sleep(1.minute)
            _ <- f.resolve
            titles <- f.deliveredTitles
          } yield titles must_== List(crashTitle, resolvedTitle)
        }

      "dates a later alert from its own raise once one the cooldown held back resolved" >>
        VirtualTime.run {
          for {
            f <- fixture
            _ <- f.crash()
            _ <- IO.sleep(1.minute)
            _ <- f.resolve
            _ <- IO.sleep(29.minutes)
            _ <- f.crash()
            _ <- IO.sleep(1.minute)
            _ <- f.resolve
            _ <- IO.sleep(30.minutes)
            _ <- f.crash()
            _ <- IO.sleep(4.minutes)
            _ <- f.resolve
            notices <- f.notices
          } yield notices.map(_.body).lastOption must beSome(
            "First raised at 1970-01-01T01:01:00Z and resolved at 1970-01-01T01:05:00Z, " +
              "after 4 minutes."
          )
        }

      "sends nothing for an alert that was never raised" >> {
        for {
          f <- fixture
          _ <- f.resolve
          titles <- f.deliveredTitles
        } yield titles must beEmpty
      }

      "sends nothing when the alert is resolved again" >>
        VirtualTime.run {
          for {
            f <- fixture
            _ <- f.crash()
            _ <- f.resolve
            _ <- IO.sleep(2.minutes)
            _ <- f.resolve
            titles <- f.deliveredTitles
          } yield titles must_== List(crashTitle, resolvedTitle)
        }
    }
  }
}
