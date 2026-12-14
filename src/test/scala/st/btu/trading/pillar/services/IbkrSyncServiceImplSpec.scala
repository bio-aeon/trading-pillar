package st.btu.trading.pillar.services

import cats.effect.testing.specs2.CatsEffect
import cats.effect.{Clock, IO, Ref}
import org.specs2.mutable.Specification
import st.btu.trading.pillar.alerts.SystemAlerts
import st.btu.trading.pillar.gateways.ibkr.FlexError
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.ibkr.*
import st.btu.trading.pillar.models.market.{ClassCode, Ticker}
import st.btu.trading.pillar.testkit.AlertFakes.{FakeSystemAlerts, RaisedSystemAlert}
import st.btu.trading.pillar.testkit.IbkrFakes.*
import st.btu.trading.pillar.testkit.MarketDataFakes.{FakeBrokerInstrumentStorage, delayForIO}
import st.btu.trading.pillar.testkit.{AlertFakes, IbkrFakes, MarketDataFakes, McpFakes}
import tofu.logging.{Logging, Logs}

import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.{Instant, LocalDate, ZoneId}

class IbkrSyncServiceImplSpec extends Specification with CatsEffect {

  private implicit val logs: Logs[IO, IO] =
    Logs.const[IO, IO](Logging.Make.plain[IO].forService[IbkrSyncService[IO]])

  private val accountId = AccountId(1)
  private val otherAccountId = AccountId(2)
  private val ibkrAccount =
    IbkrAccount(accountId, IbkrAccountId("U1111111"), FlexQueryId("987654"))

  private val newYork = ZoneId.of("America/New_York")

  // 10:00 on 9 November 2026 in New York.
  private val now = Instant.parse("2026-11-09T15:00:00Z")

  // Reads from the first day of this year, in windows of a hundred days.
  private val config = IbkrSyncConfig(
    historyStart = Some(LocalDate.of(2026, 1, 1)),
    rereadDays = 30,
    windowDays = 100,
    statementZone = newYork
  )

  private def day(date: LocalDate): String = DateTimeFormatter.BASIC_ISO_DATE.format(date)

  private def emptyStatement(request: FlexRequest): IO[String] =
    IO.pure(statementXml("U1111111", day(request.from), day(request.to)))

  private val generationFailed =
    FlexError.RetriesExhausted(
      FlexError.StatementNotGenerated,
      "Statement could not be generated.",
      10
    )

  private final case class Fixture(
    storage: FakeIbkrStatementStorage,
    instruments: FakeBrokerInstrumentStorage,
    flex: FakeFlexWebService,
    alerts: FakeSystemAlerts,
    service: IbkrSyncService[IO],
    restart: IO[IbkrSyncService[IO]]
  ) {
    def shared: IO[Vector[AccountOperation]] =
      storage.operations(accountId, Instant.EPOCH, now.plus(1, ChronoUnit.DAYS))

    def windows: IO[List[(LocalDate, LocalDate)]] =
      flex.requests.map(_.map(request => (request.from, request.to)))
  }

  private def fixture(
    config: IbkrSyncConfig = config,
    stored: List[IbkrStatementRow] = Nil,
    translations: List[AccountOperation] = Nil,
    respond: FlexRequest => IO[String] = emptyStatement,
    at: Instant = now,
    alerting: FakeSystemAlerts => SystemAlerts[IO] = identity
  ): IO[Fixture] = {
    implicit val clock: Clock[IO] = McpFakes.clockAt(at)
    for {
      storage <- IbkrFakes.statementStorage(stored, translations)
      instruments <- MarketDataFakes.brokerInstrumentStorage()
      flex <- IbkrFakes.flexWebService(respond)
      alerts <- AlertFakes.systemAlerts()
      create = IbkrSyncServiceImpl
        .create[IO, IO](ibkrAccount, config, flex, storage, instruments, alerting(alerts))
      service <- create
    } yield Fixture(storage, instruments, flex, alerts, service, create)
  }

  private def window(from: String, to: String): (LocalDate, LocalDate) =
    (LocalDate.parse(from), LocalDate.parse(to))

  // A purchase of 10 shares of AAPL for 1502.50 dollars, reported on `reportDate` (yyyyMMdd).
  private def tradeElement(
    id: String,
    reportDate: String = "20261105",
    overrides: (String, String)*
  ): String = {
    val attributes = Map(
      "accountId" -> "U1111111",
      "assetCategory" -> "STK",
      "symbol" -> "AAPL",
      "conid" -> "265598",
      "currency" -> "USD",
      "buySell" -> "BUY",
      "quantity" -> "10",
      "tradePrice" -> "150.25",
      "proceeds" -> "-1502.50",
      "transactionID" -> id,
      "reportDate" -> reportDate,
      "dateTime" -> s"$reportDate;093000",
      "levelOfDetail" -> "EXECUTION"
    ) ++ overrides
    element("Trade", attributes.toSeq*)
  }

  private def cashElement(id: String, reportDate: String = "20261105"): String =
    element(
      "CashTransaction",
      "accountId" -> "U1111111",
      "type" -> "Dividends",
      "amount" -> "12.50",
      "currency" -> "USD",
      "transactionID" -> id,
      "reportDate" -> reportDate,
      "dateTime" -> s"$reportDate;202000",
      "levelOfDetail" -> "DETAIL"
    )

  private def respondWith(elements: String*)(request: FlexRequest): IO[String] =
    IO.pure(statementXml("U1111111", day(request.from), day(request.to), elements*))

  private def storedRow(
    section: IbkrSection,
    id: String,
    reportDate: String,
    attributes: (String, String)*
  ): IbkrStatementRow =
    IbkrFakes.row(accountId, section, id, LocalDate.parse(reportDate), attributes*)

  // The row of a trade as the parser keeps it, to store before a sync.
  private def storedTrade(id: String, reportDate: String, overrides: (String, String)*) =
    storedRow(
      IbkrSection.Trade,
      id,
      reportDate,
      (Map(
        "assetCategory" -> "STK",
        "conid" -> "265598",
        "currency" -> "USD",
        "buySell" -> "BUY",
        "quantity" -> "10",
        "proceeds" -> "-1502.50",
        "transactionID" -> id,
        "reportDate" -> reportDate.replace("-", ""),
        "dateTime" -> s"${reportDate.replace("-", "")};093000"
      ) ++ overrides).toSeq*
    )

  private def translationsOf(row: IbkrStatementRow, canceled: Set[IbkrTransactionId] = Set.empty) =
    IbkrRecords.of(List(row), canceled, Nil, newYork).toOption.get.records.flatMap(_.translations)

  // The leg of a corporate action as the parser keeps it, `quantity` signed, to store before a sync.
  private def storedLeg(
    id: String,
    actionId: String,
    code: String,
    conid: String,
    quantity: String,
    reportDate: String,
    overrides: (String, String)*
  ): IbkrStatementRow =
    storedRow(
      IbkrSection.CorporateAction,
      id,
      reportDate,
      (Map(
        "actionID" -> actionId,
        "type" -> code,
        "conid" -> conid,
        "currency" -> "USD",
        "quantity" -> quantity,
        "reportDate" -> reportDate.replace("-", ""),
        "dateTime" -> s"${reportDate.replace("-", "")};202500"
      ) ++ overrides).toSeq*
    )

  // The leg of a corporate action as a statement lists it, `reportDate` as yyyyMMdd.
  private def legElement(
    id: String,
    actionId: String,
    code: String,
    conid: String,
    quantity: String,
    reportDate: String = "20261105",
    overrides: (String, String)*
  ): String =
    element(
      "CorporateAction",
      (Map(
        "accountId" -> "U1111111",
        "transactionID" -> id,
        "actionID" -> actionId,
        "type" -> code,
        "conid" -> conid,
        "currency" -> "USD",
        "quantity" -> quantity,
        "reportDate" -> reportDate,
        "dateTime" -> s"$reportDate;202500",
        "levelOfDetail" -> "DETAIL"
      ) ++ overrides).toSeq*
    )

  private def translationsOfLegs(rows: List[IbkrStatementRow]): List[AccountOperation] =
    IbkrCorporateActions.interpret(rows, Nil, newYork).toOption.get.records.flatMap(_.translations)

  "IbkrSyncServiceImpl" >> {
    "sync" >> {

      "transaction taxes" >> {
        val feeConfig = config.copy(historyStart = Some(LocalDate.of(2026, 11, 1)))
        val charge = element(
          "TransactionTax",
          "tradeId" -> "9101",
          "reportDate" -> "20261106",
          "date" -> "20261105;123000",
          "taxDescription" -> "French Daily Trade Charge Tax",
          "taxAmount" -> "-2.50",
          "currency" -> "EUR",
          "levelOfDetail" -> "SUMMARY"
        )

        def rejectsCollision(first: String, second: String) = for {
          current <- Ref.of[IO, String](first)
          f <- fixture(
            feeConfig,
            respond = request => current.get.flatMap(body => respondWith(body)(request))
          )
          _ <- f.service.sync
          beforeRows <- f.storage.storedRows
          before <- f.shared
          _ <- current.set(second)
          failure <- f.service.sync.attempt
          afterRows <- f.storage.storedRows
          after <- f.shared
        } yield {
          failure must beLeft[Throwable](
            IbkrStatementError
              .Malformed("transaction tax 9101 shares an ID with a trade or cash transaction")
          )
          beforeRows.size must_== 1
          before.size must_== 1
          afterRows must_== beforeRows
          after must_== before
        }

        "retain a cash-only fee through repeated sync and rebuilding" >> {
          for {
            f <- fixture(
              feeConfig,
              respond = respondWith(s"<TransactionTaxes>$charge</TransactionTaxes>")
            )
            _ <- f.service.sync
            _ <- f.service.sync
            _ <- f.service.rebuildTranslations
            rows <- f.storage.storedRows
            shared <- f.shared
          } yield {
            rows.map(row => (row.section, row.transactionId)) must_==
              List((IbkrSection.CashTransaction, IbkrTransactionId("transaction-tax:9101")))
            shared must beLike[Vector[AccountOperation]] { case Vector(op) =>
              op.ref must_== OperationRef("cash_transaction/transaction-tax:9101")
              op.kind must_== OperationKind.Fee
              op.state must_== OperationState.Executed
              op.occurredAt must_== Instant.parse("2026-11-05T17:30:00Z")
              op.instrument must beNone
              op.quantity must_== BigDecimal(0)
              op.price must beNone
              op.amount must_== BigDecimal("-2.50")
              op.currency must_== Currency("EUR")
              op.brokerType must_== BrokerOperationType("French Daily Trade Charge Tax")
            }
          }
        }

        "retain the positive amount of a credited charge" >> {
          val credit = element(
            "TransactionTax",
            "tradeId" -> "9102",
            "reportDate" -> "20261106",
            "date" -> "20261105;123000",
            "taxDescription" -> "French Daily Trade Charge Tax",
            "taxAmount" -> "1.25",
            "currency" -> "EUR"
          )
          for {
            f <- fixture(
              feeConfig,
              respond = respondWith(s"<TransactionTaxes>$credit</TransactionTaxes>")
            )
            _ <- f.service.sync
            shared <- f.shared
          } yield shared.map(op => (op.ref, op.kind, op.amount)) must_== Vector(
            (
              OperationRef("cash_transaction/transaction-tax:9102"),
              OperationKind.Fee,
              BigDecimal("1.25")
            )
          )
        }

        "reject a cash transaction sharing the id of a stored charge" >> {
          rejectsCollision(charge, cashElement("9101"))
        }

        "reject a charge sharing the id of a stored cash transaction" >> {
          rejectsCollision(cashElement("9101"), charge)
        }

        "reject a charge sharing the execution id of a stored trade" >> {
          val execution = tradeElement("1001", "20261105", "tradeID" -> "9101")

          rejectsCollision(execution, charge)
        }
      }

      "the statements asked for" >> {
        "keep consecutive dates on their own side of the new year" >> {
          for {
            f <- fixture(
              config.copy(historyStart = Some(LocalDate.of(2024, 12, 27)), windowDays = 30),
              at = Instant.parse("2025-01-26T15:00:00Z")
            )
            _ <- f.service.sync
            windows <- f.windows
          } yield windows must_== List(
            window("2024-12-27", "2024-12-31"),
            window("2025-01-01", "2025-01-25")
          )
        }

        "begin on the configured date when nothing is stored, and end the day before today" >> {
          for {
            f <- fixture()
            _ <- f.service.sync
            windows <- f.windows
          } yield windows must_== List(
            window("2026-01-01", "2026-04-10"),
            window("2026-04-11", "2026-07-19"),
            window("2026-07-20", "2026-10-27"),
            window("2026-10-28", "2026-11-08")
          )
        }

        "begin on 1 January four calendar years back when no date is configured" >> {
          for {
            f <- fixture(config.copy(historyStart = None, windowDays = 5000))
            _ <- f.service.sync
            windows <- f.windows
          } yield windows must_== List(
            window("2022-01-01", "2022-12-31"),
            window("2023-01-01", "2023-12-31"),
            window("2024-01-01", "2024-12-30"),
            window("2024-12-31", "2024-12-31"),
            window("2025-01-01", "2025-12-31"),
            window("2026-01-01", "2026-11-08")
          )
        }

        "never begin before the earliest date IB keeps, whatever date is configured" >> {
          for {
            f <- fixture(
              config.copy(historyStart = Some(LocalDate.of(2020, 3, 1)), windowDays = 5000)
            )
            _ <- f.service.sync
            windows <- f.windows
          } yield windows must_== List(
            window("2022-01-01", "2022-12-31"),
            window("2023-01-01", "2023-12-31"),
            window("2024-01-01", "2024-12-30"),
            window("2024-12-31", "2024-12-31"),
            window("2025-01-01", "2025-12-31"),
            window("2026-01-01", "2026-11-08")
          )
        }

        "begin on the earliest date IB keeps of the new year, once the year has turned" >> {
          for {
            f <- fixture(
              config.copy(historyStart = None, windowDays = 5000),
              at = Instant.parse("2027-01-02T15:00:00Z")
            )
            _ <- f.service.sync
            windows <- f.windows
          } yield windows must_== List(
            window("2023-01-01", "2023-12-31"),
            window("2024-01-01", "2024-12-30"),
            window("2024-12-31", "2024-12-31"),
            window("2025-01-01", "2025-12-31"),
            window("2026-01-01", "2026-12-31"),
            window("2027-01-01", "2027-01-01")
          )
        }

        "begin the configured number of days before the latest stored report date" >> {
          val stored = List(storedTrade("1001", "2026-11-01"), storedTrade("0999", "2026-10-15"))
          for {
            f <- fixture(config.copy(rereadDays = 30, windowDays = 20), stored)
            _ <- f.service.sync
            windows <- f.windows
          } yield windows must_== List(
            window("2026-10-02", "2026-10-21"),
            window("2026-10-22", "2026-11-08")
          )
        }

        "do not begin on the configured date once a row is stored" >> {
          val stored = List(storedTrade("1001", "2026-11-01"))
          for {
            f <- fixture(
              config.copy(historyStart = Some(LocalDate.of(2026, 11, 5)), windowDays = 5000),
              stored
            )
            _ <- f.service.sync
            windows <- f.windows
          } yield windows must_== List(window("2026-10-02", "2026-11-08"))
        }

        "ignore the rows stored for another account when they begin" >> {
          val ofOther =
            IbkrFakes.row(otherAccountId, IbkrSection.Trade, "7001", LocalDate.of(2026, 11, 1))
          for {
            f <- fixture(config.copy(windowDays = 5000), List(ofOther))
            _ <- f.service.sync
            windows <- f.windows
          } yield windows must_== List(window("2026-01-01", "2026-11-08"))
        }

        "end the day before today in the statement zone, not in UTC" >> {
          // 03:00 UTC on 9 November is still the evening of the 8th in New York.
          for {
            f <- fixture(config.copy(windowDays = 5000), at = Instant.parse("2026-11-09T03:00:00Z"))
            _ <- f.service.sync
            windows <- f.windows
          } yield windows must_== List(window("2026-01-01", "2026-11-07"))
        }

        "are none when the day to begin on is after the day to end on" >> {
          val stored = List(storedTrade("1001", "2026-11-09"))
          for {
            f <- fixture(config.copy(rereadDays = 0), stored)
            _ <- f.service.sync
            windows <- f.windows
          } yield windows must beEmpty
        }

        "are asked for with the query of the account" >> {
          for {
            f <- fixture(config.copy(windowDays = 5000))
            _ <- f.service.sync
            requests <- f.flex.requests
          } yield requests.map(_.queryId) must_== List(FlexQueryId("987654"))
        }
      }

      "a statement not yet available" >> {
        val sunday = Instant.parse("2026-12-13T15:00:00Z")
        val friday = LocalDate.of(2026, 12, 11)
        val saturday = LocalDate.of(2026, 12, 12)
        val unavailable = FlexError.Permanent(1003, "Statement is not available.")
        val tail = config.copy(rereadDays = 0, windowDays = 100)
        val stored = List(storedTrade("1001", "2026-12-10"))

        def throughFriday(request: FlexRequest): IO[String] =
          if (!request.to.isBefore(saturday)) IO.raiseError(unavailable)
          else emptyStatement(request)

        "returns Friday's statement when Saturday is unavailable, even without Friday rows" >> {
          def respond(request: FlexRequest): IO[String] =
            if (request.to == saturday) IO.raiseError(unavailable) else emptyStatement(request)
          for {
            f <- fixture(tail, stored, respond = respond, at = sunday)
            reported <- f.service.sync
            rows <- f.storage.storedRows
          } yield {
            reported.map(_.day) must beSome(friday)
            rows.map(_.reportDate) must_== List(LocalDate.of(2026, 12, 10))
          }
        }

        "retries the deferred day and records its rows once available" >> {
          for {
            available <- Ref.of[IO, Boolean](false)
            respond = (request: FlexRequest) =>
              available.get.flatMap { ready =>
                if (request.to == saturday && !ready) IO.raiseError(unavailable)
                else if (request.to == saturday)
                  respondWith(cashElement("2001", "20261212"))(request)
                else emptyStatement(request)
              }
            f <- fixture(tail, stored, respond = respond, at = sunday)
            first <- f.service.sync
            _ <- available.set(true)
            second <- f.service.sync
            rows <- f.storage.storedRows
          } yield {
            first.map(_.day) must beSome(friday)
            second.map(_.day) must beSome(saturday)
            rows.map(_.transactionId) must contain(IbkrTransactionId("2001"))
          }
        }

        "fails when the expected weekday is unavailable" >> {
          for {
            f <- fixture(tail, stored, respond = _ => IO.raiseError(unavailable), at = sunday)
            result <- f.service.sync.attempt
          } yield result must beLeft[Throwable](unavailable)
        }

        "accepts Friday before 05:00 Eastern when Monday is unavailable" >> {
          for {
            f <- fixture(
              tail,
              stored,
              respond = throughFriday,
              at = Instant.parse("2026-12-15T09:59:00Z")
            )
            reported <- f.service.sync
          } yield reported.map(_.day) must beSome(friday)
        }

        "requires Monday at 05:00 Eastern" >> {
          for {
            f <- fixture(
              tail,
              stored,
              respond = throughFriday,
              at = Instant.parse("2026-12-15T10:00:00Z")
            )
            result <- f.service.sync.attempt
          } yield result must beLeft[Throwable](unavailable)
        }

        "uses Eastern publication time with a UTC statement zone" >> {
          for {
            f <- fixture(
              tail.copy(statementZone = ZoneId.of("UTC")),
              stored,
              respond = throughFriday,
              at = Instant.parse("2026-12-15T09:59:00Z")
            )
            reported <- f.service.sync
          } yield reported.map(_.day) must beSome(friday)
        }

        "rejects a direct statement ending before the expected weekday" >> {
          def stale(request: FlexRequest): IO[String] =
            IO.pure(statementXml("U1111111", day(request.from), "20261210"))
          for {
            f <- fixture(tail, stored, respond = stale, at = sunday)
            result <- f.service.sync.attempt
          } yield result must beLeft[Throwable]
        }

        "fails on an authentication refusal at the tail" >> {
          val expired = FlexError.Permanent(1012, "Token has expired.")
          for {
            f <- fixture(tail, stored, respond = _ => IO.raiseError(expired), at = sunday)
            result <- f.service.sync.attempt
          } yield result must beLeft[Throwable](expired)
        }

        "fails when an earlier window is unavailable" >> {
          val earlier = config.copy(rereadDays = 0, windowDays = 2)
          for {
            f <- fixture(earlier, stored, respond = _ => IO.raiseError(unavailable), at = sunday)
            result <- f.service.sync.attempt
          } yield result must beLeft[Throwable](unavailable)
        }

        "fails when a due half of the final window is unavailable" >> {
          def respond(request: FlexRequest): IO[String] =
            if (request.to == saturday) IO.raiseError(generationFailed)
            else IO.raiseError(unavailable)
          for {
            f <- fixture(tail, stored, respond = respond, at = sunday)
            result <- f.service.sync.attempt
            windows <- f.windows
          } yield {
            result must beLeft[Throwable](unavailable)
            windows must_== List(
              window("2026-12-10", "2026-12-12"),
              window("2026-12-10", "2026-12-11")
            )
          }
        }

        "keeps the previous Friday report when a final Saturday-only window is unavailable" >> {
          val daily = config.copy(rereadDays = 0, windowDays = 1)
          def respond(request: FlexRequest): IO[String] =
            if (request.to == saturday) IO.raiseError(unavailable) else emptyStatement(request)
          for {
            f <- fixture(
              daily,
              List(storedTrade("1001", "2026-12-11")),
              respond = respond,
              at = sunday
            )
            reported <- f.service.sync
          } yield reported.map(_.day) must beSome(friday)
        }

        "does not read Sunday after an unavailable Saturday" >> {
          val daily = config.copy(rereadDays = 0, windowDays = 1)
          for {
            f <- fixture(
              daily,
              List(storedTrade("1001", "2026-12-11")),
              respond = throughFriday,
              at = Instant.parse("2026-12-14T15:00:00Z")
            )
            reported <- f.service.sync
            windows <- f.windows
          } yield {
            reported.map(_.day) must beSome(friday)
            windows must not(contain(window("2026-12-13", "2026-12-13")))
          }
        }

        "keeps Friday when a bisected weekend window is unavailable" >> {
          val monday = Instant.parse("2026-12-14T15:00:00Z")
          val twoDays = config.copy(rereadDays = 0, windowDays = 2)
          def respond(request: FlexRequest): IO[String] =
            if (request.from == saturday && request.to != saturday) IO.raiseError(generationFailed)
            else if (request.from == saturday) IO.raiseError(unavailable)
            else emptyStatement(request)
          for {
            f <- fixture(
              twoDays,
              List(storedTrade("1001", "2026-12-10")),
              respond = respond,
              at = monday
            )
            reported <- f.service.sync
            windows <- f.windows
          } yield {
            reported.map(_.day) must beSome(friday)
            windows must contain(window("2026-12-12", "2026-12-12"))
            windows must not(contain(window("2026-12-13", "2026-12-13")))
          }
        }

        "fails when the shorter statement ends before the expected weekday" >> {
          def respond(request: FlexRequest): IO[String] =
            if (request.to == saturday) IO.raiseError(unavailable)
            else IO.pure(statementXml("U1111111", day(request.from), "20261210"))
          for {
            f <- fixture(tail, stored, respond = respond, at = sunday)
            result <- f.service.sync.attempt
          } yield result must beLeft[Throwable]
        }
      }

      "a window that IB cannot generate" >> {
        // Five days, 4 to 8 November.
        val fiveDays = config.copy(rereadDays = 0, windowDays = 5)
        val stored = List(storedTrade("1001", "2026-11-04"))

        def generatesUpTo(days: Long)(request: FlexRequest): IO[String] =
          if (ChronoUnit.DAYS.between(request.from, request.to) + 1 > days)
            IO.raiseError(generationFailed)
          else emptyStatement(request)

        "is read as two halves, again halved while IB still cannot generate them" >> {
          for {
            f <- fixture(fiveDays, stored, respond = generatesUpTo(2))
            _ <- f.service.sync
            windows <- f.windows
          } yield windows must_== List(
            window("2026-11-04", "2026-11-08"),
            window("2026-11-04", "2026-11-06"),
            window("2026-11-04", "2026-11-05"),
            window("2026-11-06", "2026-11-06"),
            window("2026-11-07", "2026-11-08")
          )
        }

        "fails the sync when a window of a single day cannot be generated either" >> {
          for {
            f <- fixture(fiveDays, stored, respond = generatesUpTo(0))
            failure <- f.service.sync.attempt
            windows <- f.windows
          } yield {
            failure must beLeft[Throwable](generationFailed)
            windows must_== List(
              window("2026-11-04", "2026-11-08"),
              window("2026-11-04", "2026-11-06"),
              window("2026-11-04", "2026-11-05"),
              window("2026-11-04", "2026-11-04")
            )
          }
        }

        "is not read in halves for a failure other than 1001" >> {
          val expired = FlexError.Permanent(1012, "Token has expired.")
          for {
            f <- fixture(fiveDays, stored, respond = _ => IO.raiseError(expired))
            failure <- f.service.sync.attempt
            windows <- f.windows
          } yield {
            failure must beLeft[Throwable](expired)
            windows must_== List(window("2026-11-04", "2026-11-08"))
          }
        }

        "keeps what the windows read before it recorded" >> {
          val twoWindows = config.copy(rereadDays = 0, windowDays = 2)
          def respond(request: FlexRequest): IO[String] =
            if (request.from == LocalDate.of(2026, 11, 6)) IO.raiseError(generationFailed)
            else respondWith(cashElement("2001", "20261104"))(request)
          for {
            f <- fixture(twoWindows, stored, respond = respond)
            failure <- f.service.sync.attempt
            rows <- f.storage.storedRows
          } yield {
            failure must beLeft[Throwable]
            rows.map(_.transactionId) must contain(IbkrTransactionId("2001"))
          }
        }
      }

      "the statement of the account" >> {
        "is picked among those a response holds for several accounts" >> {
          val twoAccounts = (_: FlexRequest) =>
            IO.pure(s"""<FlexQueryResponse queryName="Activity" type="AF"><FlexStatements count="2">
                 |<FlexStatement accountId="U2222222" fromDate="20260101" toDate="20261108">
                 |${tradeElement("9001")}</FlexStatement>
                 |<FlexStatement accountId="U1111111" fromDate="20260101" toDate="20261108">
                 |${tradeElement("1001")}</FlexStatement>
                 |</FlexStatements></FlexQueryResponse>""".stripMargin)
          for {
            f <- fixture(config.copy(windowDays = 5000), respond = twoAccounts)
            _ <- f.service.sync
            rows <- f.storage.storedRows
          } yield rows.map(_.transactionId) must_== List(IbkrTransactionId("1001"))
        }

        "must be for the configured IB account" >> {
          val anotherAccount = (request: FlexRequest) =>
            IO.pure(
              statementXml("U9999999", day(request.from), day(request.to), tradeElement("1001"))
            )
          for {
            f <- fixture(config.copy(windowDays = 5000), respond = anotherAccount)
            failure <- f.service.sync.attempt
            rows <- f.storage.storedRows
          } yield {
            failure must beLeft[Throwable](
              IbkrStatementError
                .AccountNotInStatement(IbkrAccountId("U1111111"), List(IbkrAccountId("U9999999")))
            )
            rows must beEmpty
          }
        }

        "must be there at all" >> {
          val noStatements = (_: FlexRequest) =>
            IO.pure("""<FlexQueryResponse><FlexStatements count="0"/></FlexQueryResponse>""")
          for {
            f <- fixture(config.copy(windowDays = 5000), respond = noStatements)
            failure <- f.service.sync.attempt
          } yield failure must beLeft[Throwable](
            IbkrStatementError.AccountNotInStatement(IbkrAccountId("U1111111"), Nil)
          )
        }

        "must be XML of an Activity Flex Query" >> {
          for {
            f <- fixture(respond = _ => IO.pure("not xml"))
            failure <- f.service.sync.attempt
          } yield failure must beLeft[Throwable].like { case _: IbkrStatementError.Malformed => ok }
        }
      }

      "the open positions it returns" >> {
        val oneWindow = config.copy(windowDays = 5000)

        def openPosition(quantity: String): String =
          element(
            "OpenPosition",
            "assetCategory" -> "STK",
            "symbol" -> "AAPL",
            "conid" -> "265598",
            "position" -> quantity,
            "levelOfDetail" -> "SUMMARY"
          )

        def apple(quantity: BigDecimal): IbkrOpenPosition =
          IbkrOpenPosition(
            BrokerInstrumentId("265598"),
            Some(Ticker("AAPL")),
            Some("STK"),
            quantity
          )

        // The statement of a window holds a position of the number of shares given for the day the
        // window begins on.
        def respondByStart(shares: Map[String, String])(request: FlexRequest): IO[String] =
          respondWith(openPosition(shares(day(request.from))))(request)

        "are dated by the last day the statement says it covers, when IB ends it before the window" >> {
          // The window asks up to 8 November, and IB's statement ends on the 6th.
          def endingEarly(request: FlexRequest): IO[String] =
            IO.pure(statementXml("U1111111", day(request.from), "20261106", openPosition("10")))
          for {
            f <- fixture(oneWindow, respond = endingEarly)
            reported <- f.service.sync
          } yield reported must beSome(
            IbkrOpenPositions(LocalDate.of(2026, 11, 6), newYork, List(apple(10)))
          )
        }

        "are those of the statement, as of the last day it covers, in the statement zone" >> {
          for {
            f <- fixture(oneWindow, respond = respondWith(openPosition("10")))
            reported <- f.service.sync
          } yield reported must beSome(
            IbkrOpenPositions(LocalDate.of(2026, 11, 8), newYork, List(apple(10)))
          )
        }

        "are those of the last of several windows" >> {
          val shares =
            Map("20260101" -> "1", "20260411" -> "2", "20260720" -> "3", "20261028" -> "4")
          for {
            f <- fixture(respond = respondByStart(shares))
            reported <- f.service.sync
          } yield reported must beSome(
            IbkrOpenPositions(LocalDate.of(2026, 11, 8), newYork, List(apple(4)))
          )
        }

        "are those of the second half when the last window is read in halves" >> {
          // Five days, 4 to 8 November, which IB generates in pieces of two days at most.
          val fiveDays = config.copy(rereadDays = 0, windowDays = 5)
          val shares = Map("20261104" -> "1", "20261106" -> "2", "20261107" -> "3")
          def respond(request: FlexRequest): IO[String] =
            if (ChronoUnit.DAYS.between(request.from, request.to) + 1 > 2)
              IO.raiseError(generationFailed)
            else respondByStart(shares)(request)
          for {
            f <- fixture(fiveDays, List(storedTrade("1001", "2026-11-04")), respond = respond)
            reported <- f.service.sync
          } yield reported must beSome(
            IbkrOpenPositions(LocalDate.of(2026, 11, 8), newYork, List(apple(3)))
          )
        }

        "are none when no window was read" >> {
          for {
            f <- fixture(config.copy(rereadDays = 0), List(storedTrade("1001", "2026-11-09")))
            reported <- f.service.sync
          } yield reported must beNone
        }
      }

      "recording" >> {
        val oneWindow = config.copy(windowDays = 5000)

        "stores each row of the statement together with its translation" >> {
          val elements = List(tradeElement("1001"), cashElement("2001"))
          for {
            f <- fixture(oneWindow, respond = respondWith(elements*))
            _ <- f.service.sync
            rows <- f.storage.storedRows
            shared <- f.shared
          } yield {
            rows.map(row => (row.accountId, row.section, row.transactionId, row.reportDate)) must_==
              List(
                (
                  accountId,
                  IbkrSection.Trade,
                  IbkrTransactionId("1001"),
                  LocalDate.of(2026, 11, 5)
                ),
                (
                  accountId,
                  IbkrSection.CashTransaction,
                  IbkrTransactionId("2001"),
                  LocalDate.of(2026, 11, 5)
                )
              )
            shared.map(op => (op.ref, op.kind, op.state)) must_== Vector(
              (OperationRef("trade/1001"), OperationKind.Buy, OperationState.Executed),
              (
                OperationRef("cash_transaction/2001"),
                OperationKind.Dividend,
                OperationState.Executed
              )
            )
          }
        }

        "keeps every attribute of a stored row as IB sent it" >> {
          for {
            f <- fixture(
              oneWindow,
              respond = respondWith(tradeElement("1001", "20261105", "extra" -> "kept"))
            )
            _ <- f.service.sync
            rows <- f.storage.storedRows
          } yield rows.map(_.attributes.get("extra")) must_== List(Some("kept"))
        }

        "stores a row that the statement lists twice once" >> {
          for {
            f <- fixture(
              oneWindow,
              respond = respondWith(tradeElement("1001"), tradeElement("1001"))
            )
            _ <- f.service.sync
            sizes <- f.storage.recordedBatchSizes
            rows <- f.storage.storedRows
          } yield {
            sizes must_== List(1)
            rows.size must_== 1
          }
        }

        "replaces a stored row that IB reports again, and its translation" >> {
          val stale = storedTrade("1001", "2026-11-05", "quantity" -> "8")
          for {
            f <- fixture(
              oneWindow,
              List(stale),
              translationsOf(stale),
              respondWith(tradeElement("1001"))
            )
            _ <- f.service.sync
            rows <- f.storage.storedRows
            shared <- f.shared
          } yield {
            rows.map(_.attribute("quantity")) must_== List(Some("10"))
            shared.map(_.quantity) must_== Vector(BigDecimal(10))
          }
        }

        "replaces the translations of a row that IB reports again as a whole, dropping one it no longer has" >> {
          val charged = storedTrade("1001", "2026-11-05", "ibCommission" -> "-1")
          for {
            f <- fixture(
              oneWindow,
              List(charged),
              translationsOf(charged),
              respondWith(tradeElement("1001"))
            )
            before <- f.shared
            _ <- f.service.sync
            after <- f.shared
          } yield {
            before.map(_.ref) must_== Vector(
              OperationRef("trade/1001"),
              OperationRef("trade/1001/commission")
            )
            after.map(_.ref) must_== Vector(OperationRef("trade/1001"))
          }
        }

        "stores at most 500 rows in one call" >> {
          val many = (1 to 1001).map(n => cashElement(s"c$n")).toList
          for {
            f <- fixture(oneWindow, respond = respondWith(many*))
            _ <- f.service.sync
            sizes <- f.storage.recordedBatchSizes
          } yield sizes must_== List(500, 500, 1)
        }

        "stores nothing of a window with a row that cannot be translated" >> {
          val noProceeds = tradeElement("1001", "20261105", "proceeds" -> "-")
          for {
            f <- fixture(oneWindow, respond = respondWith(cashElement("2001"), noProceeds))
            failure <- f.service.sync.attempt
            rows <- f.storage.storedRows
          } yield {
            failure must beLeft[Throwable](
              IbkrStatementError
                .MissingAttribute(IbkrSection.Trade, Some(IbkrTransactionId("1001")), "proceeds")
            )
            rows must beEmpty
          }
        }

        "dates the operations of a row by the time in the statement zone" >> {
          for {
            f <- fixture(oneWindow, respond = respondWith(tradeElement("1001", "20261105")))
            _ <- f.service.sync
            shared <- f.shared
          } yield shared.map(_.occurredAt) must_== Vector(Instant.parse("2026-11-05T14:30:00Z"))
        }
      }

      "cancellations" >> {
        val oneWindow = config.copy(windowDays = 5000)
        val cancel = tradeElement(
          "1002",
          "20261106",
          "transactionType" -> "TradeCancel",
          "notes" -> "Ca",
          "origTransactionID" -> "1001",
          "buySell" -> "SELL (Ca.)",
          "quantity" -> "-10",
          "proceeds" -> "1502.50"
        )

        "cancel both the trade and the cancelling row when one statement holds them" >> {
          for {
            f <- fixture(oneWindow, respond = respondWith(tradeElement("1001"), cancel))
            _ <- f.service.sync
            shared <- f.shared
          } yield shared.map(op => (op.ref, op.state)) must_== Vector(
            (OperationRef("trade/1001"), OperationState.Canceled),
            (OperationRef("trade/1002"), OperationState.Canceled)
          )
        }

        "record a trade again, canceled, when the cancelling row arrives in a later statement" >> {
          val original = storedTrade("1001", "2026-11-05", "ibCommission" -> "-1")
          for {
            f <- fixture(oneWindow, List(original), translationsOf(original), respondWith(cancel))
            before <- f.shared
            _ <- f.service.sync
            after <- f.shared
            rows <- f.storage.storedRows
          } yield {
            before.map(_.state).distinct must_== Vector(OperationState.Executed)
            after.map(op => (op.ref, op.state)) must_== Vector(
              (OperationRef("trade/1001"), OperationState.Canceled),
              (OperationRef("trade/1001/commission"), OperationState.Canceled),
              (OperationRef("trade/1002"), OperationState.Canceled)
            )
            rows.find(_.transactionId == IbkrTransactionId("1001")) must beSome(original)
          }
        }

        "leave a trade the cancelling row does not name as it is" >> {
          val bystander = storedTrade("1003", "2026-11-05")
          for {
            f <- fixture(oneWindow, List(bystander), translationsOf(bystander), respondWith(cancel))
            _ <- f.service.sync
            shared <- f.shared
          } yield shared.filter(_.ref == OperationRef("trade/1003")).map(_.state) must_==
            Vector(OperationState.Executed)
        }
      }

      "corporate actions" >> {
        val oneWindow = config.copy(windowDays = 5000)
        val parentIsin = "KYG875721634"
        val spinoffDescription =
          s"NNND($parentIsin) SPINOFF 1 FOR 10 (NND.SPO, NNN SPINOFF, KYG875721000)"
        // An action of a type IB does not document, which the sync can only tell of.
        val unknown =
          legElement(
            "5001",
            "A5",
            "XX",
            "265598",
            "5",
            "20261105",
            "description" -> "SOMETHING NEW"
          )

        "a window with a cancelling leg records the leg stored earlier again, as canceled" >> {
          val earlier = storedLeg("4001", "A1", "RS", "222", "5", "2026-11-03")
          val cancel = legElement("4002", "A2", "RS", "222", "-5", "20261105", "code" -> "Ca")
          for {
            f <- fixture(
              oneWindow,
              List(earlier),
              translationsOfLegs(List(earlier)),
              respondWith(cancel)
            )
            before <- f.shared
            _ <- f.service.sync
            after <- f.shared
            rows <- f.storage.storedRows
          } yield {
            before.map(op => (op.kind, op.state)) must_==
              Vector((OperationKind.Split, OperationState.Executed))
            after.map(op => (op.ref, op.kind, op.state)) must_== Vector(
              (
                OperationRef("corporate_action/4001"),
                OperationKind.SecurityIn,
                OperationState.Canceled
              ),
              (
                OperationRef("corporate_action/4002"),
                OperationKind.SecurityOut,
                OperationState.Canceled
              )
            )
            rows.find(_.transactionId == IbkrTransactionId("4001")) must beSome(earlier)
          }
        }

        "a window reads the legs of an action together with those stored earlier" >> {
          // Alone, the stored leg that gave up units is a sale; with the leg that received units, a
          // conversion.
          val gaveUp = storedLeg("4001", "A1", "TC", "111", "-100", "2026-11-03")
          val received = legElement("4002", "A1", "TC", "222", "50", "20261105")
          for {
            f <- fixture(
              oneWindow,
              List(gaveUp),
              translationsOfLegs(List(gaveUp)),
              respondWith(received)
            )
            _ <- f.service.sync
            shared <- f.shared
          } yield shared.map(op => (op.ref, op.kind)) must_== Vector(
            (OperationRef("corporate_action/4001"), OperationKind.Conversion),
            (OperationRef("corporate_action/4002"), OperationKind.Conversion)
          )
        }

        "a leg the window reports again stands in place of the stored one" >> {
          val stale = storedLeg("4001", "A1", "FS", "222", "5", "2026-11-05")
          val corrected = legElement("4001", "A1", "FS", "222", "6", "20261105")
          for {
            f <- fixture(
              oneWindow,
              List(stale),
              translationsOfLegs(List(stale)),
              respondWith(corrected)
            )
            _ <- f.service.sync
            shared <- f.shared
          } yield shared.map(_.quantity) must_== Vector(BigDecimal(6))
        }

        "the parent of a spin-off is found among the stored rows by its ISIN" >> {
          val parentTrade =
            storedTrade("1001", "2026-10-15", "isin" -> parentIsin, "conid" -> "111")
          val child =
            legElement(
              "4001",
              "A1",
              "SO",
              "444",
              "5",
              "20261105",
              "description" -> spinoffDescription
            )
          for {
            f <- fixture(
              oneWindow,
              List(parentTrade),
              translationsOf(parentTrade),
              respondWith(child)
            )
            _ <- f.service.sync
            shared <- f.shared
            raised <- f.alerts.raised
          } yield {
            shared
              .filter(_.ref.value.startsWith("corporate_action"))
              .map(op => (op.ref, op.kind, op.quantity, op.instrument)) must_== Vector(
              (
                OperationRef("corporate_action/4001"),
                OperationKind.Spinoff,
                BigDecimal(5),
                Some(instrumentKey("444"))
              ),
              (
                OperationRef("corporate_action/4001/parent"),
                OperationKind.Spinoff,
                BigDecimal(0),
                Some(instrumentKey("111"))
              )
            )
            raised must beEmpty
          }
        }

        "a window without corporate action legs loads no stored rows to read them with" >> {
          for {
            f <- fixture(
              oneWindow,
              respond = respondWith(tradeElement("1001"), cashElement("2001"))
            )
            _ <- f.service.sync
            lookups <- f.storage.lookups
          } yield lookups must_== 0
        }

        "an action that is not read for certain is told of in the system alert ibkr-corporate-actions:<account id>" >> {
          for {
            f <- fixture(oneWindow, respond = respondWith(unknown))
            _ <- f.service.sync
            raised <- f.alerts.raised
          } yield raised must_== List(
            RaisedSystemAlert(
              "ibkr-corporate-actions:1",
              "IB corporate actions need a look: account 1",
              "Corporate actions of account 1 that the bot did not read for certain:\n" +
                "Action A5 (XX) of 2026-11-05, \"SOMETHING NEW\": not interpreted, so its legs are " +
                "recorded as shares in and out, which keeps the positions but carries no cost over"
            )
          )
        }

        "the alert never names the IB account" >> {
          for {
            f <- fixture(oneWindow, respond = respondWith(unknown))
            _ <- f.service.sync
            raised <- f.alerts.raised
          } yield raised.flatMap(alert => List(alert.name, alert.title, alert.body)) must
            not(contain(contain("U1111111")))
        }

        "an action is told of once, not again at the next sync" >> {
          for {
            f <- fixture(oneWindow, respond = respondWith(unknown))
            _ <- f.service.sync
            _ <- f.service.sync
            raised <- f.alerts.raised
          } yield raised.map(_.name) must_== List("ibkr-corporate-actions:1")
        }

        "an action that comes later is told of on its own" >> {
          val another =
            legElement("5002", "A6", "XX", "265599", "7", "20261106", "description" -> "ANOTHER")
          for {
            elements <- Ref.of[IO, List[String]](List(unknown))
            f <- fixture(
              oneWindow,
              respond = request => elements.get.flatMap(es => respondWith(es*)(request))
            )
            _ <- f.service.sync
            _ <- elements.set(List(unknown, another))
            _ <- f.service.sync
            raised <- f.alerts.raised
          } yield {
            raised.size must_== 2
            raised.last.body must contain("A6")
            raised.last.body must not(contain("A5"))
          }
        }

        "an action that could not be told of is tried again at the next sync" >> {
          for {
            attempts <- Ref.of[IO, Int](0)
            flaky = (recorded: FakeSystemAlerts) =>
              new SystemAlerts[IO] {
                def raise(name: String, title: String, body: String): IO[Unit] =
                  attempts
                    .getAndUpdate(_ + 1)
                    .flatMap(n =>
                      if (n == 0) IO.raiseError(new RuntimeException("alert channel down"))
                      else recorded.raise(name, title, body)
                    )

                def resolve(name: String): IO[Unit] = recorded.resolve(name)
              }
            f <- fixture(oneWindow, respond = respondWith(unknown), alerting = flaky)
            first <- f.service.sync.attempt
            _ <- f.service.sync
            raised <- f.alerts.raised
          } yield {
            first must beLeft[Throwable]
            raised.map(_.name) must_== List("ibkr-corporate-actions:1")
          }
        }

        "an action is told of again by a service that starts again" >> {
          for {
            f <- fixture(oneWindow, respond = respondWith(unknown))
            _ <- f.service.sync
            restarted <- f.restart
            _ <- restarted.sync
            raised <- f.alerts.raised
          } yield raised.map(_.name) must_==
            List("ibkr-corporate-actions:1", "ibkr-corporate-actions:1")
        }

        "a window with a leg that cannot be read records nothing of the window" >> {
          val noCurrency = legElement("4001", "A1", "FS", "222", "5", "20261105", "currency" -> "-")
          for {
            f <- fixture(oneWindow, respond = respondWith(cashElement("2001"), noCurrency))
            failure <- f.service.sync.attempt
            rows <- f.storage.storedRows
          } yield {
            failure must beLeft[Throwable](
              IbkrStatementError.MissingAttribute(
                IbkrSection.CorporateAction,
                Some(IbkrTransactionId("4001")),
                "currency"
              )
            )
            rows must beEmpty
          }
        }
      }

      "instruments" >> {
        val oneWindow = config.copy(windowDays = 5000)

        "are recorded from the Financial Instrument Information of the statement" >> {
          val security = element(
            "SecurityInfo",
            "assetCategory" -> "STK",
            "symbol" -> "AAPL",
            "description" -> "APPLE INC",
            "conid" -> "265598",
            "listingExchange" -> "NASDAQ",
            "currency" -> "USD"
          )
          for {
            f <- fixture(oneWindow, respond = respondWith(security))
            _ <- f.service.sync
            stored <- f.instruments.all
          } yield stored.map(i => (i.instrument, i.ticker, i.classCode, i.name, i.currency)) must_==
            List(
              (
                IbkrFakes.instrumentKey("265598"),
                Ticker("AAPL"),
                Some(ClassCode("NASDAQ")),
                "APPLE INC",
                Currency("USD")
              )
            )
        }

        "take what an entry lacks from the trades of the statement" >> {
          val security = element(
            "SecurityInfo",
            "assetCategory" -> "STK",
            "symbol" -> "AAPL",
            "conid" -> "265598",
            "currency" -> "-"
          )
          for {
            f <- fixture(oneWindow, respond = respondWith(security, tradeElement("1001")))
            _ <- f.service.sync
            stored <- f.instruments.all
          } yield stored.map(i => (i.instrument, i.currency)) must_==
            List((IbkrFakes.instrumentKey("265598"), Currency("USD")))
        }

        "are dated by the time of the sync" >> {
          for {
            f <- fixture(oneWindow, respond = respondWith(tradeElement("1001")))
            _ <- f.service.sync
            stored <- f.instruments.all
          } yield stored.map(_.updatedAt.toInstant) must_== List(now)
        }
      }
    }

    "rebuildTranslations" >> {
      val tax = storedRow(
        IbkrSection.CashTransaction,
        "transaction-tax:9103",
        "2026-11-06",
        "tradeId" -> "9103",
        "taxDescription" -> "French Daily Trade Charge Tax",
        "taxAmount" -> "-2.50",
        "currency" -> "EUR",
        "date" -> "20261105;123000"
      )
      val deposit = storedRow(
        IbkrSection.CashTransaction,
        "2001",
        "2026-11-05",
        "type" -> "Deposits/Withdrawals",
        "amount" -> "1000",
        "currency" -> "USD",
        "dateTime" -> "20261105;100000"
      )

      "rejects a stored charge without its transaction date" >> {
        val noDate = tax.copy(attributes = tax.attributes - "date")
        for {
          f <- fixture(stored = List(noDate))
          failure <- f.service.rebuildTranslations.attempt
          shared <- f.shared
        } yield {
          failure must beLeft[Throwable](
            IbkrStatementError.MissingAttribute(
              IbkrSection.CashTransaction,
              Some(IbkrTransactionId("transaction-tax:9103")),
              "date"
            )
          )
          shared must beEmpty
        }
      }

      "rejects a stored charge and cash transaction sharing an id" >> {
        val cash = storedRow(
          IbkrSection.CashTransaction,
          "9103",
          "2026-11-05",
          "type" -> "Dividends",
          "amount" -> "12.50",
          "currency" -> "USD"
        )
        for {
          f <- fixture(stored = List(tax, cash))
          failure <- f.service.rebuildTranslations.attempt
          shared <- f.shared
        } yield {
          failure must beLeft[Throwable](
            IbkrStatementError
              .Malformed("transaction tax 9103 shares an ID with a trade or cash transaction")
          )
          shared must beEmpty
        }
      }

      "records the translation of every row stored for the account" >> {
        val trade = storedTrade("1001", "2026-11-05")
        val ofOther = IbkrFakes.row(
          otherAccountId,
          IbkrSection.CashTransaction,
          "7001",
          LocalDate.of(2026, 11, 5),
          "type" -> "Dividends",
          "amount" -> "5",
          "currency" -> "USD"
        )
        for {
          f <- fixture(stored = List(trade, deposit, ofOther))
          _ <- f.service.rebuildTranslations
          shared <- f.shared
          ofOtherAccount <- f.storage.operations(otherAccountId, Instant.EPOCH, now)
        } yield {
          shared.map(_.ref) must_== Vector(
            OperationRef("trade/1001"),
            OperationRef("cash_transaction/2001")
          )
          ofOtherAccount must beEmpty
        }
      }

      "replaces a stored translation that no longer matches its row" >> {
        val stale = translationsOf(deposit).map(_.copy(kind = OperationKind.Other))
        for {
          f <- fixture(stored = List(deposit), translations = stale)
          _ <- f.service.rebuildTranslations
          shared <- f.shared
        } yield shared.map(_.kind) must_== Vector(OperationKind.Deposit)
      }

      "cancels a trade that a stored cancelling row names, whenever each arrived" >> {
        val original = storedTrade("1001", "2026-11-05")
        val cancel = storedTrade(
          "1002",
          "2026-11-06",
          "transactionType" -> "TradeCancel",
          "origTransactionID" -> "1001",
          "quantity" -> "-10",
          "proceeds" -> "1502.50"
        )
        for {
          f <- fixture(stored = List(original, cancel), translations = translationsOf(original))
          _ <- f.service.rebuildTranslations
          shared <- f.shared
        } yield shared.map(op => (op.ref, op.state)) must_== Vector(
          (OperationRef("trade/1001"), OperationState.Canceled),
          (OperationRef("trade/1002"), OperationState.Canceled)
        )
      }

      "removes a translation that its row no longer produces" >> {
        val bare = storedTrade("1001", "2026-11-05")
        val stale = translationsOf(storedTrade("1001", "2026-11-05", "ibCommission" -> "-1"))
        for {
          f <- fixture(stored = List(bare), translations = stale)
          _ <- f.service.rebuildTranslations
          shared <- f.shared
        } yield shared.map(_.ref) must_== Vector(OperationRef("trade/1001"))
      }

      "reads the stored legs of a corporate action together" >> {
        val gaveUp = storedLeg("4001", "A1", "TC", "111", "-100", "2026-11-05")
        val received = storedLeg("4002", "A1", "TC", "222", "50", "2026-11-05")
        for {
          f <- fixture(stored = List(gaveUp, received))
          _ <- f.service.rebuildTranslations
          shared <- f.shared
        } yield shared.map(op => (op.ref, op.kind)) must_== Vector(
          (OperationRef("corporate_action/4001"), OperationKind.Conversion),
          (OperationRef("corporate_action/4002"), OperationKind.Conversion)
        )
      }

      "cancels a leg that a stored cancelling leg names, whenever each arrived" >> {
        val original = storedLeg("4001", "A1", "RS", "222", "5", "2026-11-03")
        val cancel = storedLeg("4002", "A2", "RS", "222", "-5", "2026-11-05", "code" -> "Ca")
        for {
          f <- fixture(
            stored = List(original, cancel),
            translations = translationsOfLegs(List(original))
          )
          _ <- f.service.rebuildTranslations
          shared <- f.shared
        } yield shared.map(op => (op.ref, op.state)) must_== Vector(
          (OperationRef("corporate_action/4001"), OperationState.Canceled),
          (OperationRef("corporate_action/4002"), OperationState.Canceled)
        )
      }

      "finds the parent of a stored spin-off among all the stored rows" >> {
        val parentIsin = "KYG875721634"
        val parentTrade = storedTrade("1001", "2026-10-15", "isin" -> parentIsin, "conid" -> "111")
        val child = storedLeg(
          "4001",
          "A1",
          "SO",
          "444",
          "5",
          "2026-11-05",
          "description" -> s"NNND($parentIsin) SPINOFF 1 FOR 10 (NND.SPO, NNN SPINOFF, KYG875721000)"
        )
        for {
          f <- fixture(stored = List(parentTrade, child))
          _ <- f.service.rebuildTranslations
          shared <- f.shared
        } yield shared
          .filter(_.ref == OperationRef("corporate_action/4001/parent"))
          .flatMap(_.instrument) must_==
          Vector(instrumentKey("111"))
      }

      "tells of the actions it could not read for certain" >> {
        val unknown = storedLeg("5001", "A5", "XX", "265598", "5", "2026-11-05")
        for {
          f <- fixture(stored = List(unknown))
          _ <- f.service.rebuildTranslations
          raised <- f.alerts.raised
        } yield raised.map(_.name) must_== List("ibkr-corporate-actions:1")
      }

      "tells of an action once, however many times it rebuilds" >> {
        val unknown = storedLeg("5001", "A5", "XX", "265598", "5", "2026-11-05")
        for {
          f <- fixture(stored = List(unknown))
          _ <- f.service.rebuildTranslations
          _ <- f.service.rebuildTranslations
          raised <- f.alerts.raised
        } yield raised.map(_.name) must_== List("ibkr-corporate-actions:1")
      }

      "leaves the stored rows as they are" >> {
        for {
          f <- fixture(stored = List(deposit))
          before <- f.storage.storedRows
          _ <- f.service.rebuildTranslations
          after <- f.storage.storedRows
        } yield after must_== before
      }

      "records the stored rows 500 at a time" >> {
        val rows = (1 to 1001).toList.map(n =>
          storedRow(
            IbkrSection.CashTransaction,
            s"c$n",
            "2026-11-05",
            "type" -> "Dividends",
            "amount" -> "1",
            "currency" -> "USD"
          )
        )
        for {
          f <- fixture(stored = rows)
          _ <- f.service.rebuildTranslations
          sizes <- f.storage.recordedBatchSizes
        } yield sizes must_== List(500, 500, 1)
      }

      "fails, recording nothing, when a stored row cannot be translated" >> {
        val broken =
          storedRow(IbkrSection.CashTransaction, "2002", "2026-11-05", "type" -> "Dividends")
        for {
          f <- fixture(stored = List(deposit, broken))
          failure <- f.service.rebuildTranslations.attempt
          shared <- f.shared
        } yield {
          failure must beLeft[Throwable].like { case _: IbkrStatementError.MissingAttribute => ok }
          shared must beEmpty
        }
      }
    }
  }
}
