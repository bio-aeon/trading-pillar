package st.btu.trading.pillar.strategy.backtest.futures

import st.btu.trading.pillar.analytics.{DaysPerYear, ReportScale, Risk}
import st.btu.trading.pillar.strategy.backtest.futures.FuturesEventDetail.*
import st.btu.trading.pillar.strategy.backtest.futures.FuturesMoney.{kopecks, rub}
import st.btu.trading.pillar.strategy.indicators.Indicators.divide

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import scala.math.BigDecimal.RoundingMode

private[futures] object FuturesStatistics {
  private enum InheritedTrip {
    case Include, Exclude
  }

  def compute(
    baseline: BigDecimal,
    from: LocalDate,
    to: LocalDate,
    curve: Vector[FuturesEquityPoint],
    events: Vector[FuturesEvent],
    initialQuantity: Long,
    estimatedMarks: Int
  ): FuturesMetrics = {
    val equities = baseline +: curve.map(_.equityRub)
    val finalEquity = equities.last
    val net = finalEquity - baseline
    val endReturns = Option.when(baseline > 0)(divide(net, baseline))
    val duration = ChronoUnit.DAYS.between(from, to)
    val cagr = Option
      .when(baseline > 0 && finalEquity > 0 && duration > 0)(
        math
          .pow(divide(finalEquity, baseline).toDouble, DaysPerYear.toDouble / duration.toDouble) - 1
      )
      .filter(_.isFinite)
      .map(value => BigDecimal(value).setScale(ReportScale, RoundingMode.HALF_UP))
    val returns = equities.zip(equities.drop(1)).collect {
      case (a, b) if a > 0 => divide(b - a, a)
    }
    val sharpe = Option.when(
      returns.size >= 2 && returns.size == equities.size - 1 &&
        returns.map(_.toDouble).distinct.size > 1
    )(Risk.sharpe(returns))
    val details = events.map(_.detail)
    val fills = details.collect { case Fill(fill) => fill }
    val clears = details.collect { case Clearing(flow, _, _) => flow }
    val fees = rub(fills.map(fill => kopecks(fill.feeRub)).sum)
    val ordersByRoll = fills.flatMap(fill => fill.roll.map(_ -> fill.side)).groupMap(_._1)(_._2)
    val rolls = ordersByRoll.valuesIterator.count(sides =>
      sides.contains(FuturesSide.Sell) && sides.contains(FuturesSide.Buy)
    )
    val skips = details.collect { case skip: Skip => skip }
    val tripPnls = closedTrips(curve, events, initialQuantity, InheritedTrip.Include)
    FuturesMetrics(
      net,
      endReturns,
      cagr,
      sharpe,
      Option.when(baseline > 0)(Risk.maxDrawdown(equities)),
      rub(clears.map(flow => kopecks(flow.amountRub)).sum),
      fees,
      curve.map(_.reservedRub).maxOption.getOrElse(BigDecimal(0)),
      fills.size,
      details.count(_.isInstanceOf[Switch]),
      rolls,
      skips.size,
      details.count(_.isInstanceOf[MarginCall]),
      fills.count(_.cause == FuturesFillCause.MarginLiquidation),
      skips.count(_.reason == FuturesSkipReason.RollMarginShortfall),
      Option.when(tripPnls.nonEmpty)(
        divide(BigDecimal(tripPnls.count(_ > 0)), BigDecimal(tripPnls.size))
      ),
      estimatedMarks
    )
  }

  def testTrips(
    curve: Vector[FuturesEquityPoint],
    events: Vector[FuturesEvent],
    initialQuantity: Long
  ): Vector[BigInt] = closedTrips(curve, events, initialQuantity, InheritedTrip.Exclude)

  private def closedTrips(
    curve: Vector[FuturesEquityPoint],
    events: Vector[FuturesEvent],
    initialQuantity: Long,
    inheritedTrip: InheritedTrip
  ): Vector[BigInt] = {
    val byDate = events.groupMap(_.date)(_.detail)
    val start = (
      initialQuantity > 0,
      BigInt(0),
      Vector.empty[BigInt],
      inheritedTrip == InheritedTrip.Exclude && initialQuantity > 0
    )
    curve
      .foldLeft(start) { case ((wasOpen, accumulated, trips, inherited), point) =>
        val open = point.holding.nonEmpty
        val change = byDate
          .getOrElse(point.date, Vector.empty)
          .collect {
            case Clearing(flow, _, _) => kopecks(flow.amountRub)
            case Fill(fill) => -kopecks(fill.feeRub)
          }
          .sum
        if (open) (true, accumulated + change, trips, inherited)
        else if (wasOpen) {
          val completed = if (inherited) trips else trips :+ (accumulated + change)
          (false, BigInt(0), completed, false)
        } else (false, BigInt(0), trips, false)
      }
      ._3
  }
}
