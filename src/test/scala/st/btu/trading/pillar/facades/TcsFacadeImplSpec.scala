package st.btu.trading.pillar.facades

import cats.effect.IO
import cats.effect.testing.specs2.CatsEffect
import com.google.protobuf.timestamp.Timestamp
import io.grpc.Metadata
import org.specs2.mutable.Specification
import ru.tinkoff.piapi.contract.v1.common.MoneyValue
import ru.tinkoff.piapi.contract.v1.operations.*
import st.btu.trading.pillar.models.domain.{Currency, Figi}
import st.btu.trading.pillar.models.market.Ticker
import st.btu.trading.pillar.models.tcs
import st.btu.trading.pillar.models.tcs.TcsPosition
import st.btu.trading.pillar.testkit.TcsOperationsFakes

class TcsFacadeImplSpec extends Specification with CatsEffect {

  private val accountNumber = "2000123456"
  private val since = Timestamp(1709251200)
  private val until = Timestamp(1709337600)

  private def item(id: String): OperationItem = OperationItem(id = id)

  private val twoPages = Map(
    "" -> GetOperationsByCursorResponse(
      hasNext = true,
      nextCursor = "page-2",
      items = Seq(item("a"), item("b"))
    ),
    "page-2" -> GetOperationsByCursorResponse(hasNext = false, items = Seq(item("c")))
  )

  private def allOperationsOver(service: TcsOperationsFakes.FakeOperationsService) =
    TcsFacadeImpl.allOperations[IO](
      service,
      () => new Metadata(),
      tcs.BrokerAccountId(accountNumber),
      since,
      until
    )

  "TcsFacadeImpl" >> {
    "allOperations" >> {
      "collects every page, in order" >> {
        for {
          service <- TcsOperationsFakes.operationsService(twoPages)
          operations <- allOperationsOver(service)
        } yield operations.map(_.id) must_== List("a", "b", "c")
      }

      "starts each page at the cursor the previous one returned" >> {
        for {
          service <- TcsOperationsFakes.operationsService(twoPages)
          _ <- allOperationsOver(service)
          requests <- service.cursorRequests
        } yield requests.map(_.cursor) must_== List(None, Some("page-2"))
      }

      "asks for the account's operations in the period, a full page at a time" >> {
        for {
          service <- TcsOperationsFakes.operationsService(twoPages)
          _ <- allOperationsOver(service)
          requests <- service.cursorRequests
        } yield requests.map(r => (r.accountId, r.from, r.to, r.limit)) must_== List.fill(2)(
          (accountNumber, Some(since), Some(until), Some(1000))
        )
      }

      "asks for each page with headers of its own" >> {
        for {
          service <- TcsOperationsFakes.operationsService(twoPages)
          _ <- allOperationsOver(service)
          headers <- service.cursorRequestHeaders
        } yield headers match {
          case List(first, second) => first must not(beTheSameAs(second))
          case other => ko(s"expected two requests, got ${other.size}")
        }
      }
    }

    "positionsOf" >> {
      "counts the units open orders block as held, for securities and futures alike" >> {
        val response = PositionsResponse(
          securities = Seq(
            PositionsSecurities(figi = "BBG004730N88", balance = 7, blocked = 3, ticker = "SBER")
          ),
          futures =
            Seq(PositionsFutures(figi = "FUTSI0326000", balance = 1, blocked = 1, ticker = "SiH6"))
        )
        TcsFacadeImpl.positionsOf(response).instruments must_== List(
          TcsPosition(Figi("BBG004730N88"), Some(Ticker("SBER")), 10),
          TcsPosition(Figi("FUTSI0326000"), Some(Ticker("SiH6")), 2)
        )
      }

      "counts the money open orders block as held, exactly, per currency" >> {
        val response = PositionsResponse(
          money = Seq(MoneyValue("rub", 1000, 500000000), MoneyValue("usd", 1, 470000000)),
          blocked = Seq(MoneyValue("rub", 200, 0))
        )
        TcsFacadeImpl.positionsOf(response).money must_== Map(
          Currency("RUB") -> BigDecimal("1200.5"),
          Currency("USD") -> BigDecimal("1.47")
        )
      }

      "gives no ticker to an instrument Tinkoff names none for" >> {
        val response = PositionsResponse(securities =
          Seq(PositionsSecurities(figi = "TCS00A0JPP37", balance = 4))
        )
        TcsFacadeImpl.positionsOf(response).instruments.map(_.ticker) must_== List(None)
      }
    }
  }
}
