package st.btu.trading.pillar.services

import st.btu.trading.pillar.models.domain.{Broker, BrokerInstrumentId, Currency, InstrumentKey}
import st.btu.trading.pillar.models.tcs.TcsPositions

// The comparison of what a Tinkoff account recorded with what Tinkoff reports it holds. Pure:
// `TcsReconciler` reads what was recorded and acts on the differences.
private[services] object TcsReconciliation {

  private val Zero = BigDecimal(0)

  /** What a difference concerns: the position in an instrument, or the money in a currency. */
  enum Holding {
    case Position(instrument: InstrumentKey)
    case Money(currency: Currency)
  }

  /** A holding whose recorded amount is not the one Tinkoff reports.
    *
    * @param recorded
    *   what the account's operations leave; zero when they leave none
    * @param reported
    *   what Tinkoff reports, the part blocked by open orders included; zero when it reports none
    */
  final case class Difference(holding: Holding, recorded: BigDecimal, reported: BigDecimal)

  /** The holdings whose amount in `positions` or `cash` is not the one in `reported`: the positions
    * ordered by instrument, then the money ordered by currency. A holding on one side only counts
    * as zero on the other, and a position at another broker is not compared.
    */
  def differences(
    positions: Map[InstrumentKey, BigDecimal],
    cash: Map[Currency, BigDecimal],
    reported: TcsPositions
  ): List[Difference] = {
    val held = positions.filter { case (instrument, _) => instrument.broker == Broker.Tinkoff }
    val units = reported.instruments.groupMapReduce(position =>
      InstrumentKey(Broker.Tinkoff, BrokerInstrumentId(position.figi.value))
    )(_.quantity)(_ + _)
    val positionDifferences = (held.keySet ++ units.keySet).toList.sorted.flatMap { instrument =>
      differenceOf(
        Holding.Position(instrument),
        held.getOrElse(instrument, Zero),
        units.getOrElse(instrument, Zero)
      )
    }
    val moneyDifferences =
      (cash.keySet ++ reported.money.keySet).toList.sortBy(_.value).flatMap { currency =>
        differenceOf(
          Holding.Money(currency),
          cash.getOrElse(currency, Zero),
          reported.money.getOrElse(currency, Zero)
        )
      }
    positionDifferences ++ moneyDifferences
  }

  private def differenceOf(
    holding: Holding,
    recorded: BigDecimal,
    reported: BigDecimal
  ): Option[Difference] =
    Option.when(recorded != reported)(Difference(holding, recorded, reported))
}
