package st.btu.trading.pillar.facades

import cats.Monad
import cats.effect.{Async, Resource, Sync}
import cats.syntax.functor.*
import cats.syntax.option.*
import cats.syntax.show.*
import com.google.protobuf.timestamp.Timestamp
import io.grpc.Metadata
import ru.tinkoff.piapi.contract.v1.operations.*
import st.btu.trading.pillar.models.domain.{Currency, Figi}
import st.btu.trading.pillar.models.market.{Prices, Ticker}
import st.btu.trading.pillar.models.{HttpProxy, tcs}
import tofu.lift.Lift
import tofu.logging.{Logging, Logs}

import java.time.ZonedDateTime

final class TcsFacadeImpl[F[_]: Monad: Logging] private (
  brokerAccountId: tcs.BrokerAccountId,
  token: tcs.Token,
  operationsGrpc: OperationsServiceFs2Grpc[F, Metadata]
) extends TcsFacade[F] {

  def operations(since: ZonedDateTime, until: ZonedDateTime): F[List[OperationItem]] =
    TcsFacadeImpl.allOperations(
      operationsGrpc,
      () => TcsGrpc.bearerMetadata(token),
      brokerAccountId,
      zonedDtToTimestamp(since),
      zonedDtToTimestamp(until)
    )

  def positions: F[tcs.TcsPositions] =
    operationsGrpc
      .getPositions(
        PositionsRequest(accountId = brokerAccountId.show),
        TcsGrpc.bearerMetadata(token)
      )
      .map(TcsFacadeImpl.positionsOf)

  private def zonedDtToTimestamp(dt: ZonedDateTime): Timestamp = {
    val i = dt.toInstant
    Timestamp.of(i.getEpochSecond, i.getNano)
  }
}

object TcsFacadeImpl {

  // The most operations GetOperationsByCursor returns per page.
  private val OperationsPageLimit = 1000

  // Every page is asked for with headers of its own, for the reason `TcsGrpc.callHeaders` gives.
  private[facades] def allOperations[F[_]: Monad](
    operationsGrpc: OperationsServiceFs2Grpc[F, Metadata],
    headers: () => Metadata,
    brokerAccountId: tcs.BrokerAccountId,
    since: Timestamp,
    until: Timestamp
  ): F[List[OperationItem]] =
    Monad[F].tailRecM((Option.empty[String], Vector.empty[OperationItem])) {
      case (cursor, fetched) =>
        val request = GetOperationsByCursorRequest(
          accountId = brokerAccountId.show,
          from = since.some,
          to = until.some,
          cursor = cursor,
          limit = OperationsPageLimit.some,
          withoutTrades = true.some
        )
        operationsGrpc.getOperationsByCursor(request, headers()).map { page =>
          val all = fetched ++ page.items
          Either.cond(!page.hasNext, all.toList, (page.nextCursor.some, all))
        }
    }

  // What open orders block is still held, in units and in money alike.
  private[facades] def positionsOf(response: PositionsResponse): tcs.TcsPositions =
    tcs.TcsPositions(
      instruments = response.securities
        .map(held => position(held.figi, held.ticker, held.balance + held.blocked))
        .toList ++
        response.futures
          .map(held => position(held.figi, held.ticker, held.balance + held.blocked))
          .toList,
      money = (response.money ++ response.blocked)
        .groupMapReduce(money => Currency(money.currency))(money =>
          Prices.fromUnitsNano(money.units, money.nano)
        )(_ + _),
      limitsLoading = response.limitsLoadingInProgress
    )

  private def position(figi: String, ticker: String, units: Long): tcs.TcsPosition =
    tcs.TcsPosition(Figi(figi), Option(ticker).filter(_.nonEmpty).map(Ticker(_)), BigDecimal(units))

  /** Wires a `TcsFacade` authenticated as `brokerAccountId`, holding the gRPC channel open for the
    * resource's lifetime. The channel goes through `proxy` when one is given, directly otherwise.
    */
  def resource[I[_]: Sync, F[_]: Async](
    brokerAccountId: tcs.BrokerAccountId,
    token: tcs.Token,
    proxy: Option[HttpProxy]
  )(implicit logs: Logs[I, F], liftFI: Lift[F, I]): Resource[I, TcsFacadeImpl[F]] =
    for {
      channel <- TcsGrpc.channel[I](proxy)
      operationsGrpc <- OperationsServiceFs2Grpc
        .stubResource[F](channel, TcsGrpc.clientOptions())
        .mapK(liftFI.liftF)
      facade <- Resource.eval(
        logs
          .forService[TcsFacade[F]]
          .map(implicit log => new TcsFacadeImpl[F](brokerAccountId, token, operationsGrpc))
      )
    } yield facade
}
