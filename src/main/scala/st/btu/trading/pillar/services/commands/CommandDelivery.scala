package st.btu.trading.pillar.services.commands

/** Identifies the transport delivery of a command for retry-safe processing. */
enum CommandDelivery {

  /** A Telegram update ID, scoped to the bot that received it. */
  case Telegram(updateId: Long)
}
