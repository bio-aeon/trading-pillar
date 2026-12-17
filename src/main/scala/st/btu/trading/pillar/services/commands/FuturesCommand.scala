package st.btu.trading.pillar.services.commands

private[commands] object FuturesCommand {
  private val ContractPrefix = "fut:"
  private val ChainPrefix = "chain:"
  val Unavailable = "Futures backtesting is unavailable."

  def hasSelector(args: List[String]): Boolean =
    args.drop(1).flatMap(_.split(",").toList).exists { token =>
      val trimmed = token.trim
      trimmed.regionMatches(true, 0, ContractPrefix, 0, ContractPrefix.length) ||
      trimmed.regionMatches(true, 0, ChainPrefix, 0, ChainPrefix.length)
    }
}
