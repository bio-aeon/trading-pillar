package st.btu.trading.pillar.processes

import cats.effect.{IO, Ref}
import cats.effect.testing.specs2.CatsEffect
import org.specs2.mutable.Specification
import st.btu.trading.pillar.testkit.AlertFakes
import st.btu.trading.pillar.testkit.MarketDataFakes.delayForIO
import tofu.logging.Logging

import scala.concurrent.duration.*

class ProcessLoopSpec extends Specification with CatsEffect {

  private implicit val logging: Logging[IO] =
    Logging.Make.plain[IO].forService[ProcessLoopSpec]

  private val Backoff = 1.millisecond

  "ProcessLoop" >> {
    "restarting" >> {
      "resolves the crash alert once a run succeeds after a crash" >> {
        for {
          alerts <- AlertFakes.systemAlerts()
          runs <- Ref.of[IO, Int](0)
          body = runs
            .getAndUpdate(_ + 1)
            .flatMap(run => if (run == 0) IO.raiseError(new RuntimeException("boom")) else IO.unit)
          _ <- ProcessLoop.restarting("sync", Backoff, alerts)(body).take(1).compile.drain
          raised <- alerts.raised
          resolved <- alerts.resolved
        } yield {
          raised.map(_.name) must_== List("process-crashed:sync")
          resolved must_== List("process-crashed:sync")
        }
      }
    }
  }
}
