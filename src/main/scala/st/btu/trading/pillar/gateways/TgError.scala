package st.btu.trading.pillar.gateways

import sttp.model.StatusCode

/** A Telegram Bot API failure described by its method and a diagnostic safe to log. */
sealed abstract class TgError(message: String) extends Exception(message)

object TgError {

  /** The client could not construct a valid request for this method. */
  final case class InvalidRequest(method: String)
      extends TgError(s"Could not build a request for the Bot API method $method")

  /** The call failed on the way, by a refused connection, a timeout or a dropped connection.
    *
    * @param detail
    *   a fixed reason and the cause's class name, falling back to the failure's class name
    */
  final case class Unreachable(method: String, detail: String)
      extends TgError(s"The Bot API method $method could not be reached: $detail")

  /** Telegram answered with an HTTP status that is not a success, such as 429 when calls come too
    * fast.
    */
  final case class UnexpectedStatus(method: String, status: StatusCode)
      extends TgError(s"The Bot API method $method answered with HTTP status ${status.code}")

  /** Telegram answered successfully with invalid JSON or an invalid response field. */
  final case class UnexpectedResponse(method: String, detail: String)
      extends TgError(s"The Bot API method $method answered something unreadable: $detail")
}
