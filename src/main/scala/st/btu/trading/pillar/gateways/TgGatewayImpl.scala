package st.btu.trading.pillar.gateways

import cats.syntax.either.*
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import cats.syntax.show.*
import cats.{Functor, Monad}
import io.circe.*
import io.circe.parser.decode
import sttp.client3.*
import sttp.model.{Part, Uri}
import st.btu.trading.pillar.models.tg
import tofu.kernel.types.Throws
import tofu.logging.{Logging, Logs}
import tofu.syntax.logging.*

import java.net.{URI, URLEncoder}
import java.nio.charset.StandardCharsets
import scala.util.control.NonFatal

/** The Telegram Bot API client. Logs identify calls by method and HTTP status. A failed call raises
  * a [[TgError]] with the method and a diagnostic safe to log.
  */
final class TgGatewayImpl[F[_]: Logging](token: tg.Token, backend: SttpBackend[F, Any])(implicit
  F: Monad[F],
  R: Throws[F]
) extends TgGateway[F]
    with GatewayLogging {
  def sendMessage(chatId: tg.ChatId, msg: String): F[Unit] = {
    val queryString =
      s"chat_id=${chatId.show}&parse_mode=${TgGatewayImpl.ParseMode}&text=${URLEncoder
          .encode(msg, StandardCharsets.UTF_8)}"
    sendRequest("sendMessage", queryString, checkStatus)
  }

  def sendMessageWithKeyboard(
    chatId: tg.ChatId,
    msg: String,
    rows: List[List[tg.InlineButton]]
  ): F[Unit] = {
    val replyMarkup = URLEncoder.encode(keyboardJson(rows).noSpaces, StandardCharsets.UTF_8)
    val queryString =
      s"chat_id=${chatId.show}&parse_mode=${TgGatewayImpl.ParseMode}&text=${URLEncoder
          .encode(msg, StandardCharsets.UTF_8)}" +
        s"&reply_markup=$replyMarkup"
    sendRequest("sendMessage", queryString, checkStatus)
  }

  def answerCallbackQuery(callbackQueryId: String): F[Unit] = {
    val queryString =
      s"callback_query_id=${URLEncoder.encode(callbackQueryId, StandardCharsets.UTF_8)}"
    sendRequest("answerCallbackQuery", queryString, checkStatus)
  }

  def getUpdates(offset: Long): F[tg.Result[List[tg.Update]]] = {
    val allowedUpdates =
      URLEncoder.encode("""["message","callback_query"]""", StandardCharsets.UTF_8)
    val queryString = s"offset=${offset + 1}&timeout=0.5&allowed_updates=$allowedUpdates"
    sendRequest("getUpdates", queryString, parseResponse[tg.Result[List[tg.Update]]])
  }

  private def keyboardJson(rows: List[List[tg.InlineButton]]): Json =
    Json.obj(
      "inline_keyboard" -> Json.fromValues(rows.map(row => Json.fromValues(row.map(buttonJson))))
    )

  private def buttonJson(button: tg.InlineButton): Json =
    Json.obj(
      "text" -> Json.fromString(button.text),
      "callback_data" -> Json.fromString(button.callbackData)
    )

  def sendDocument(
    chatId: tg.ChatId,
    filename: String,
    content: Array[Byte],
    mimeType: String,
    caption: Option[String]
  ): F[Unit] = {
    val parts = List(
      multipart("chat_id", chatId.show),
      multipart("document", content).fileName(filename).contentType(mimeType)
    ) ++ caption.map(c => multipart("caption", c)).toList
    sendMultipart("sendDocument", parts)
  }

  def sendPhoto(
    chatId: tg.ChatId,
    filename: String,
    content: Array[Byte],
    caption: Option[String]
  ): F[Unit] = {
    val parts = List(
      multipart("chat_id", chatId.show),
      multipart("photo", content).fileName(filename).contentType(TgGatewayImpl.PngMimeType)
    ) ++ caption.map(c => multipart("caption", c)).toList
    sendMultipart("sendPhoto", parts)
  }

  private def sendMultipart(method: String, parts: Seq[Part[BasicRequestBody]]): F[Unit] =
    send(method) {
      basicRequest
        .post(Uri(URI.create(s"${TgGatewayImpl.ApiBaseUrl}${token.value}/$method")))
        .multipartBody(parts)
    }.flatMap(checkStatus(method, _))

  private[gateways] def parseResponse[A: Decoder](
    method: String,
    response: Response[Either[String, String]]
  ): F[A] = {
    def parseContent(content: String): F[A] =
      decode[A](content)
        .fold(
          error => R.raise(TgError.UnexpectedResponse(method, describeResponseError(error))),
          F.pure
        )

    if (response.isSuccess) {
      response.body match {
        case Right(content) => parseContent(content)
        case Left(_) => R.raise(TgError.UnexpectedResponse(method, "an empty body"))
      }
    } else {
      R.raise(TgError.UnexpectedStatus(method, response.code))
    }
  }

  // Circe failures can include the rejected JSON in their message.
  private def describeResponseError(error: Error): String =
    error match {
      case _: ParsingFailure => "invalid JSON"
      case failure: DecodingFailure =>
        val path = CursorOp.opsToPath(failure.history)
        val location = if (path.isEmpty) "the response" else path
        failure.reason match {
          case DecodingFailure.Reason.MissingField => s"a missing field at $location"
          case DecodingFailure.Reason.WrongTypeExpectation(expected, _) =>
            s"expected $expected at $location"
          case DecodingFailure.Reason.CustomReason(_) => s"an invalid value at $location"
        }
    }

  private[gateways] def checkStatus(
    method: String,
    response: Response[Either[String, String]]
  ): F[Unit] =
    if (response.isSuccess) F.unit
    else R.raise(TgError.UnexpectedStatus(method, response.code))

  private[gateways] def sendRequest[Res](
    method: String,
    queryString: String,
    handleRes: (String, Response[Either[String, String]]) => F[Res]
  ): F[Res] =
    send(method) {
      basicRequest
        .get(Uri(URI.create(s"${TgGatewayImpl.ApiBaseUrl}${token.value}/$method?$queryString")))
    }.flatMap(handleRes(method, _))

  private def send(
    method: String
  )(buildRequest: => Request[Either[String, String], Any]): F[Response[Either[String, String]]] =
    Either.catchNonFatal(buildRequest) match {
      case Left(_) => R.raise(TgError.InvalidRequest(method))
      case Right(request) =>
        val monad = backend.responseMonad
        for {
          _ <- debug"Bot API $method"
          response <- monad.handleError(request.send(backend)) { case NonFatal(failure) =>
            monad.error(unreachable(method, failure))
          }
          _ <- debug"Bot API $method answered ${response.code.code}"
        } yield response
    }

  // Both the failure and its cause can carry a request URL in their messages.
  private def unreachable(method: String, failure: Throwable): TgError.Unreachable = {
    val reason = failure match {
      case _: SttpClientException.ConnectException => "connection failed"
      case _: SttpClientException.TimeoutException => "request timed out"
      case _: SttpClientException.ReadException => "response read failed"
      case _ => "transport failed"
    }
    val causeClass = Option(failure.getCause).getOrElse(failure).getClass.getName
    TgError.Unreachable(method, s"$reason ($causeClass)")
  }
}

object TgGatewayImpl {

  private val ApiBaseUrl = "https://api.telegram.org/bot"
  private val ParseMode = "Markdown"
  private val PngMimeType = "image/png"

  def create[F[_]: Monad: Throws: Logging](
    token: tg.Token,
    backend: SttpBackend[F, Any]
  ): TgGatewayImpl[F] =
    new TgGatewayImpl[F](token, backend)

  def create[I[_]: Functor, F[_]: Monad: Throws](token: tg.Token, backend: SttpBackend[F, Any])(
    implicit logs: Logs[I, F]
  ): I[TgGatewayImpl[F]] =
    logs.forService[TgGateway[F]].map(implicit log => new TgGatewayImpl[F](token, backend))
}
