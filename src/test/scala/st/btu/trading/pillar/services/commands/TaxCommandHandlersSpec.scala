package st.btu.trading.pillar.services.commands

import cats.effect.{Clock, IO, Ref}
import cats.effect.testing.specs2.CatsEffect
import cats.syntax.all.*
import org.specs2.mutable.Specification
import st.btu.trading.pillar.gateways.TgGateway
import st.btu.trading.pillar.models.domain.{AccountId, Currency}
import st.btu.trading.pillar.models.domain.AccountId.value
import st.btu.trading.pillar.models.market.Ticker
import st.btu.trading.pillar.models.market.Ticker.value
import st.btu.trading.pillar.models.tg.{ChatId, InlineButton, Result, Update}
import st.btu.trading.pillar.tax.*
import st.btu.trading.pillar.testkit.{Fakes, LogFakes, McpFakes, TaxFakes}

import java.time.{Instant, LocalDate}
import tofu.logging.{LoggedValue, Logging}

class TaxCommandHandlersSpec extends Specification with CatsEffect {
  private val DefaultAccount = AccountId(1)
  private val OtherAccount = AccountId(2)
  private val Chat = ChatId(42L)
  private val Summary = TaxReportProfile.Summary(Currency("EUR"))
  private val Estimate = TaxReportProfile.ConfiguredEstimate(TaxConfig())
  private val Year = 2024
  private given Logging[IO] = new Logging[IO] {
    def write(level: Logging.Level, message: String, values: LoggedValue*): IO[Unit] = IO.unit
  }
  private given Clock[IO] = McpFakes.clockAt(Instant.parse("2025-06-01T00:00:00Z"))

  private def service(
    calls: Ref[IO, List[String]],
    outcome: TaxEstimate,
    fx: Vector[TaxFxCoverage] = Vector.empty,
    failure: Option[Throwable] = None
  ): AccountTaxService[IO] =
    new AccountTaxService[IO] {
      def profileFor(accountId: AccountId): Option[TaxReportProfile] =
        Map(DefaultAccount -> Estimate, OtherAccount -> Summary).get(accountId)

      def annualReport(accountId: AccountId, year: Int, cutoff: Instant): IO[AccountTaxReport] =
        failure.fold(
          calls
            .update(_ :+ s"tax:${accountId.value}:$year")
            .as(
              AccountTaxReport(
                accountId,
                year,
                profileFor(accountId).get,
                cutoff,
                None,
                true,
                TaxFigure.values.map { figure =>
                  figure -> (if (figure == TaxFigure.RealizedGains)
                               TaxFigureTotal(600, 1, if (fx.isEmpty) 0 else 1)
                             else TaxFigureTotal(0, 0, 0))
                }.toMap,
                outcome,
                fx,
                Vector.empty
              )
            )
        )(IO.raiseError)

      def openLots(accountId: AccountId, ticker: Ticker, cutoff: Instant): IO[List[Lot]] =
        calls.update(_ :+ s"lots:${accountId.value}:${ticker.value}").as(Nil)
    }

  "TaxCommandHandlers" >> {
    "account selection" >> {
      "routes default and granted requests to the selected account and year" >> {
        for {
          gateway <- Fakes.tgGateway()
          legacy <- TaxFakes.taxService()
          calls <- Ref.of[IO, List[String]](Nil)
          handlers = TaxCommandHandlers.create[IO](
            gateway,
            legacy,
            Some(service(calls, TaxEstimate.NoPolicy)),
            DefaultAccount,
            _ => Set(OtherAccount)
          )
          _ <- handlers.tax.handle(Chat, List(Year.toString))
          _ <- handlers.tax.handle(Chat, List("account=2", Year.toString))
          _ <- handlers.lots.handle(Chat, List("MSFT", "account=2"))
          actual <- calls.get
        } yield actual must_== List("tax:1:2024", "tax:2:2024", "lots:2:MSFT")
      }

      "denies ungranted and unknown account selectors before reading reports or lots" >> {
        for {
          gateway <- Fakes.tgGateway()
          legacy <- TaxFakes.taxService()
          calls <- Ref.of[IO, List[String]](Nil)
          handlers = TaxCommandHandlers.create[IO](
            gateway,
            legacy,
            Some(service(calls, TaxEstimate.NoPolicy)),
            DefaultAccount,
            _ => Set(AccountId(3))
          )
          _ <- handlers.tax.handle(Chat, List("account=2"))
          _ <- handlers.tax.handle(Chat, List("account=3"))
          _ <- handlers.lots.handle(Chat, List("MSFT", "account=2"))
          actual <- calls.get
          messages <- gateway.sentMessages
        } yield (actual must beEmpty) and
          (messages.map(_.message) must_== List.fill(3)(
            "Tax reporting is unavailable for this account."
          ))
      }

      "denies non-default selectors in legacy mode even when granted" >> {
        for {
          gateway <- Fakes.tgGateway()
          legacy <- TaxFakes.taxService()
          handlers = TaxCommandHandlers
            .create[IO](gateway, legacy, None, DefaultAccount, _ => Set(OtherAccount))
          _ <- handlers.tax.handle(Chat, List("account=2"))
          _ <- handlers.lots.handle(Chat, List("MSFT", "account=2"))
          messages <- gateway.sentMessages
        } yield messages.map(_.message) must_== List.fill(2)(
          "Tax reporting is unavailable for this account."
        )
      }

      "rejects malformed, duplicate, future and extra arguments before reading reports" >> {
        val future = "2026"
        val invalid = List(
          List("0000"),
          List(future),
          List("2024", "2023"),
          List("account=2", "account=1"),
          List("2024", "extra"),
          List("account=0"),
          List("account=2x")
        )
        for {
          gateway <- Fakes.tgGateway()
          legacy <- TaxFakes.taxService()
          calls <- Ref.of[IO, List[String]](Nil)
          handlers = TaxCommandHandlers.create[IO](
            gateway,
            legacy,
            Some(service(calls, TaxEstimate.NoPolicy)),
            DefaultAccount,
            _ => Set(OtherAccount)
          )
          _ <- invalid.foldLeft(IO.unit)((effect, args) =>
            effect *> handlers.tax.handle(Chat, args)
          )
          actual <- calls.get
          messages <- gateway.sentMessages
        } yield (actual must beEmpty) and (messages.size must_== invalid.size) and
          (messages.forall(_.message.startsWith("Usage")) must beTrue)
      }
    }

    "failures" >> {
      "reports calculation failures without exposing their message" >> {
        val failure = new IllegalStateException("private failure detail")
        for {
          gateway <- Fakes.tgGateway()
          legacy <- TaxFakes.taxService()
          calls <- Ref.of[IO, List[String]](Nil)
          logging <- LogFakes.recordingLogging
          handlers = {
            given Logging[IO] = logging
            TaxCommandHandlers.create[IO](
              gateway,
              legacy,
              Some(service(calls, TaxEstimate.NoPolicy, failure = Some(failure))),
              DefaultAccount,
              _ => Set.empty
            )
          }
          _ <- handlers.tax.handle(Chat, List("2024"))
          messages <- gateway.sentMessages
          entries <- logging.entries
        } yield {
          val logged = entries.mkString(" ")
          messages.map(_.message) must_== List(
            "Tax reporting could not read or calculate the requested figures."
          )
          logged must contain("tax")
          logged must contain("1")
          logged must contain("IllegalStateException")
          logged must not(contain("private failure detail"))
        }
      }

      "propagates a failed legacy reply without sending again" >> {
        val failure = new IllegalStateException("delivery failed")
        for {
          attempts <- Ref.of[IO, Int](0)
          legacy <- TaxFakes.taxService()
          gateway = new TgGateway[IO] {
            def sendMessage(chat: ChatId, msg: String): IO[Unit] =
              attempts.update(_ + 1) *> IO.raiseError(failure)
            def sendMessageWithKeyboard(
              chat: ChatId,
              msg: String,
              rows: List[List[InlineButton]]
            ): IO[Unit] = IO.unit
            def answerCallbackQuery(id: String): IO[Unit] = IO.unit
            def sendDocument(
              chat: ChatId,
              filename: String,
              content: Array[Byte],
              mimeType: String,
              caption: Option[String]
            ): IO[Unit] = IO.unit
            def sendPhoto(
              chat: ChatId,
              filename: String,
              content: Array[Byte],
              caption: Option[String]
            ): IO[Unit] = IO.unit
            def getUpdates(offset: Long): IO[Result[List[Update]]] =
              IO.raiseError(new UnsupportedOperationException)
          }
          handlers = TaxCommandHandlers
            .create[IO](gateway, legacy, None, DefaultAccount, _ => Set.empty)
          result <- handlers.tax.handle(Chat, List("2024")).attempt
          count <- attempts.get
        } yield {
          result must beLeft(failure)
          count must_== 1
        }
      }
    }

    "report presentation" >> {
      "distinguishes a summary from a configured estimate" >> {
        for {
          gateway <- Fakes.tgGateway()
          legacy <- TaxFakes.taxService()
          calls <- Ref.of[IO, List[String]](Nil)
          summary = TaxCommandHandlers.create[IO](
            gateway,
            legacy,
            Some(service(calls, TaxEstimate.NoPolicy)),
            DefaultAccount,
            _ => Set(OtherAccount)
          )
          estimate = TaxCommandHandlers.create[IO](
            gateway,
            legacy,
            Some(service(calls, TaxEstimate.Available(None, 600, 78))),
            DefaultAccount,
            _ => Set.empty
          )
          _ <- summary.tax.handle(Chat, List("2024", "account=2"))
          _ <- estimate.tax.handle(Chat, List("2024"))
          messages <- gateway.sentMessages
        } yield {
          val summaryLines = messages.head.message.linesIterator.toList
          val estimateLines = messages.last.message.linesIterator.toList
          val liabilityLabels = List("Long-term exempt", "Taxable gains", "Estimated tax")
          (summaryLines must contain(s"Tax summary $Year (EUR), account ${OtherAccount.value}")) and
            (summaryLines must contain("No liability rules configured.")) and
            (summaryLines.exists(line =>
              liabilityLabels.exists(label => line.startsWith(label))
            ) must beFalse) and
            (estimateLines must contain("Estimated tax - 78.00"))
        }
      }

      "explains why an estimate was withheld for missing FX" >> {
        val missing = TaxFxCoverage(
          TaxFxRequest(Currency("USD"), LocalDate.of(2024, 6, 1)),
          Set(TaxFigure.RealizedGains),
          Vector.empty,
          Left(TaxFxFailure.Missing)
        )
        for {
          gateway <- Fakes.tgGateway()
          legacy <- TaxFakes.taxService()
          calls <- Ref.of[IO, List[String]](Nil)
          handlers = TaxCommandHandlers.create[IO](
            gateway,
            legacy,
            Some(service(calls, TaxEstimate.Withheld, Vector(missing))),
            DefaultAccount,
            _ => Set.empty
          )
          _ <- handlers.tax.handle(Chat, List("2024"))
          messages <- gateway.sentMessages
        } yield {
          val reply = messages.head.message.toLowerCase
          (reply must contain("fx")) and (reply must contain("estimate withheld")) and
            (reply must not(contain("estimated tax -")))
        }
      }
    }
  }
}
