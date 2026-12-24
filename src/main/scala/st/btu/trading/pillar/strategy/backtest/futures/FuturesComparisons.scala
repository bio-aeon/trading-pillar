package st.btu.trading.pillar.strategy.backtest.futures

import cats.syntax.traverse.*
import st.btu.trading.pillar.strategy.backtest.Grid
import st.btu.trading.pillar.strategy.indicators.Indicators.divide

import java.time.LocalDate

/** A parameter combination and its result or the error that prevented its evaluation. */
final case class FuturesSweepPoint(
  parameters: Map[String, String],
  result: Either[String, FuturesResult]
)

/** Every evaluated combination, with eligible results ordered by their performance. */
final case class FuturesSweepResult(
  points: Vector[FuturesSweepPoint],
  ranked: Vector[FuturesSweepPoint]
)

/** Fixed parameters carry training state; selected parameters start the test flat. */
enum FuturesWalkForwardMode {
  case Fixed(parameters: Map[String, String])
  case Selected(axes: Map[String, (BigDecimal, BigDecimal, BigDecimal)])
}

/** Why a walk-forward window could or could not be evaluated. */
enum FuturesWindowStatus {
  case Completed, ExitPending, Insolvent, NoWinner, Empty, Truncated, TrainingInsolvent,
    NonpositiveBaseline
  case Failed(reason: String)
}

/** Training and test bounds, selected parameters and test-only performance.
  *
  * @param trainingEstimatedMarks
  *   estimated prices used during fixed training or by the winning candidate, absent if neither
  *   result is available
  * @param testEstimatedMarks
  *   estimated prices used during the test, including marks on inherited positions, absent when the
  *   test could not be evaluated
  */
final case class FuturesWindow(
  trainingFrom: LocalDate,
  trainingTo: LocalDate,
  testFrom: LocalDate,
  testTo: LocalDate,
  status: FuturesWindowStatus,
  parameters: Map[String, String],
  baselineRub: Option[BigDecimal],
  netRub: Option[BigDecimal],
  totalReturn: Option[BigDecimal],
  inherited: Option[FuturesHolding],
  testClosedTrips: Option[Int],
  testWinRate: Option[BigDecimal],
  terminalStatus: Option[FuturesStatus] = None,
  trainingEstimatedMarks: Option[Int] = None,
  testEstimatedMarks: Option[Int] = None
)

/** Aggregate over windows with a defined test return. */
final case class FuturesWalkForwardSummary(
  windows: Int,
  definedReturns: Int,
  meanReturn: Option[BigDecimal],
  worstReturn: Option[BigDecimal],
  positiveFraction: Option[BigDecimal]
)

/** Complete walk-forward report, including excluded and failed windows. */
final case class FuturesWalkForwardResult(
  anchor: LocalDate,
  windows: Vector[FuturesWindow],
  summary: FuturesWalkForwardSummary
)

/** Offline comparisons over one immutable market revision and execution scenario. */
object FuturesComparisons {

  /** Evaluates a bounded grid with one common signal anchor and ranks eligible runs. */
  def sweep(
    market: FuturesMarket,
    selection: FuturesSelection,
    range: FuturesRange,
    profile: FuturesProfile,
    factory: FuturesStrategyFactory,
    axes: Map[String, (BigDecimal, BigDecimal, BigDecimal)]
  ): Either[FuturesFailure, FuturesSweepResult] = {
    val defaults = factory.build(Map.empty).left.map(FuturesFailure.Invalid.apply)
    for {
      base <- defaults
      grid <- expand(axes, base.parameters.keySet)
      candidates = grid.map(p => p -> factory.build(p))
      valid = candidates.collect { case (_, Right(strategy)) => strategy }
      result <-
        if (valid.isEmpty)
          Right(
            FuturesSweepResult(
              candidates.map { case (p, value) =>
                FuturesSweepPoint(p, value.fold(Left(_), _ => Left("No valid strategy")))
              },
              Vector.empty
            )
          )
        else
          FuturesSeries
            .prepare(market, selection, range, profile, valid.map(_.warmupBars).max)
            .flatMap(plan => evaluateGrid(plan, candidates))
    } yield result
  }

  private def evaluateGrid(
    plan: FuturesPlan,
    candidates: Vector[(Map[String, String], Either[String, FuturesStrategy])]
  ): Either[FuturesFailure, FuturesSweepResult] = {
    val evaluated = candidates.map { case (parameters, candidate) =>
      parameters -> candidate.left
        .map(FuturesFailure.Invalid.apply)
        .flatMap(FuturesBacktestEngine.run(plan, _))
    }
    evaluated.collectFirst { case (_, Left(input: FuturesFailure.Input)) => input } match {
      case Some(input) => Left(input)
      case None =>
        val points = evaluated.map { case (parameters, value) =>
          FuturesSweepPoint(parameters, value.left.map(_.getMessage))
        }
        val ranked = points
          .flatMap { point =>
            for {
              run <- point.result.toOption if run.status == FuturesStatus.Completed
              sharpe <- run.metrics.sharpe
            } yield {
              val returns = run.metrics.totalReturn.getOrElse(BigDecimal(0))
              (-sharpe, -returns, canonical(point.parameters)) -> point
            }
          }
          .sortBy(_._1)
          .map(_._2)
        Right(FuturesSweepResult(points, ranked))
    }
  }

  /** Evaluates consecutive calendar windows with a frozen signal anchor. */
  def walkForward(
    market: FuturesMarket,
    selection: FuturesSelection,
    range: FuturesRange,
    profile: FuturesProfile,
    factory: FuturesStrategyFactory,
    mode: FuturesWalkForwardMode,
    trainingDays: Int,
    testDays: Int
  ): Either[FuturesFailure, FuturesWalkForwardResult] =
    if (trainingDays <= 0 || testDays <= 0 || range.from.isAfter(range.to))
      Left(FuturesFailure.Invalid("Walk-forward intervals must be positive and ordered"))
    else {
      val strategies = mode match {
        case FuturesWalkForwardMode.Fixed(parameters) =>
          factory.build(parameters).left.map(FuturesFailure.Invalid.apply).map(Vector(_))
        case FuturesWalkForwardMode.Selected(axes) =>
          for {
            base <- factory.build(Map.empty).left.map(FuturesFailure.Invalid.apply)
            grid <- expand(axes, base.parameters.keySet)
          } yield grid.flatMap(p => factory.build(p).toOption)
      }
      strategies.flatMap { candidates =>
        val warmup = candidates.map(_.warmupBars).maxOption.getOrElse(1)
        val dates = market.sessions.map(_.date)
        val covered = FuturesSeries.coveredSignalDates(market)
        FuturesSeries.historyAnchor(covered, range, warmup).map { anchor =>
          val windows = Vector.newBuilder[FuturesWindow]
          var start = range.from
          while (!start.isAfter(range.to)) {
            val trainingEnd = start.plusDays(trainingDays.toLong - 1)
            val testStart = trainingEnd.plusDays(1)
            val testEnd = testStart.plusDays(testDays.toLong - 1)
            val window = FuturesWindow(
              start,
              trainingEnd,
              testStart,
              testEnd,
              FuturesWindowStatus.Empty,
              Map.empty,
              None,
              None,
              None,
              None,
              None,
              None
            )
            if (testEnd.isAfter(range.to))
              windows += window.copy(status = FuturesWindowStatus.Truncated)
            else if (
              !dates.exists(d => !d.isBefore(start) && !d.isAfter(trainingEnd)) ||
              !dates.exists(d => !d.isBefore(testStart) && !d.isAfter(testEnd))
            ) windows += window
            else
              windows += evaluateWindow(market, selection, profile, factory, mode, window, anchor)
            start = start.plusDays(testDays.toLong)
          }
          val result = windows.result()
          val returns = result.flatMap(_.totalReturn)
          val summary = FuturesWalkForwardSummary(
            result.size,
            returns.size,
            Option.when(returns.nonEmpty)(divide(returns.sum, BigDecimal(returns.size))),
            returns.minOption,
            Option.when(returns.nonEmpty)(
              divide(BigDecimal(returns.count(_ > 0)), BigDecimal(returns.size))
            )
          )
          FuturesWalkForwardResult(anchor, result, summary)
        }
      }
    }

  private def evaluateWindow(
    market: FuturesMarket,
    selection: FuturesSelection,
    profile: FuturesProfile,
    factory: FuturesStrategyFactory,
    mode: FuturesWalkForwardMode,
    window: FuturesWindow,
    anchor: LocalDate
  ): FuturesWindow = {
    val selected: Either[String, Option[FuturesWindow]] = mode match {
      case FuturesWalkForwardMode.Fixed(parameters) =>
        Right(Some(window.copy(parameters = parameters)))
      case FuturesWalkForwardMode.Selected(axes) =>
        sweep(
          market,
          selection,
          FuturesRange(window.trainingFrom, window.trainingTo, Some(anchor)),
          profile,
          factory,
          axes
        ).left.map(_.getMessage).flatMap { grid =>
          grid.ranked.headOption.traverse { winner =>
            winner.result.map(run =>
              window.copy(
                parameters = winner.parameters,
                trainingEstimatedMarks = Some(run.metrics.estimatedMarks)
              )
            )
          }
        }
    }
    selected match {
      case Left(message) => window.copy(status = FuturesWindowStatus.Failed(message))
      case Right(None) => window.copy(status = FuturesWindowStatus.NoWinner)
      case Right(Some(chosen)) =>
        def failed(message: String): FuturesWindow =
          chosen.copy(status = FuturesWindowStatus.Failed(message))
        val from = mode match {
          case FuturesWalkForwardMode.Fixed(_) => window.trainingFrom
          case FuturesWalkForwardMode.Selected(_) => window.testFrom
        }
        val result = for {
          strategy <- factory.build(chosen.parameters)
          plan <- FuturesSeries
            .prepare(
              market,
              selection,
              FuturesRange(from, window.testTo, Some(anchor)),
              profile,
              strategy.warmupBars
            )
            .left
            .map(_.getMessage)
          run <- FuturesBacktestEngine.run(plan, strategy).left.map(_.getMessage)
        } yield run
        result match {
          case Left(message) => failed(message)
          case Right(run) =>
            val boundary = mode match {
              case FuturesWalkForwardMode.Fixed(_) =>
                run.curve.filter(p => !p.date.isAfter(window.trainingTo)).lastOption
              case FuturesWalkForwardMode.Selected(_) => None
            }
            val baseline = boundary.map(_.equityRub).getOrElse(profile.initialRub)
            val test = run.curve.filter(p => !p.date.isBefore(window.testFrom))
            if (mode.isInstanceOf[FuturesWalkForwardMode.Fixed] && boundary.isEmpty || test.isEmpty)
              failed("Simulation did not cover the expected window")
            else {
              val net = test.last.equityRub - baseline
              val inherited = boundary.flatMap(_.holding)
              val testEvents = run.events.filter(event => !event.date.isBefore(window.testFrom))
              val trips =
                FuturesStatistics.testTrips(test, testEvents, inherited.fold(0L)(_.quantity))
              val status =
                if (boundary.exists(p => p.equityRub <= 0 && p.holding.isEmpty))
                  FuturesWindowStatus.TrainingInsolvent
                else if (baseline <= 0) FuturesWindowStatus.NonpositiveBaseline
                else
                  run.status match {
                    case FuturesStatus.Completed => FuturesWindowStatus.Completed
                    case FuturesStatus.ExitPending => FuturesWindowStatus.ExitPending
                    case FuturesStatus.Insolvent => FuturesWindowStatus.Insolvent
                  }
              val (trainingMarks, testMarks) =
                run.estimatedSettlements.span(_.date.isBefore(window.testFrom))
              chosen.copy(
                status = status,
                baselineRub = Some(baseline),
                netRub = Some(net),
                totalReturn = Option.when(baseline > 0)(divide(net, baseline)),
                inherited = inherited,
                testClosedTrips = Some(trips.size),
                testWinRate = Option.when(trips.nonEmpty)(
                  divide(BigDecimal(trips.count(_ > 0)), BigDecimal(trips.size))
                ),
                terminalStatus = Some(run.status),
                trainingEstimatedMarks =
                  Some(chosen.trainingEstimatedMarks.getOrElse(trainingMarks.size)),
                testEstimatedMarks = Some(testMarks.size)
              )
            }
        }
    }
  }

  private def canonical(parameters: Map[String, String]): String =
    parameters.toVector.sortBy(_._1).map { case (key, value) => s"$key=$value" }.mkString(",")

  private def expand(
    axes: Map[String, (BigDecimal, BigDecimal, BigDecimal)],
    allowed: Set[String]
  ): Either[FuturesFailure, Vector[Map[String, String]]] =
    if (axes.isEmpty || !axes.keySet.subsetOf(allowed))
      Left(FuturesFailure.Invalid("Grid must name supported parameter axes"))
    else if (axes.values.exists { case (from, to, step) => step <= 0 || from > to })
      Left(FuturesFailure.Invalid("Invalid grid bounds or step"))
    else {
      val values = axes.toList.sortBy(_._1).map { case (name, (from, to, step)) =>
        name -> Grid.values(from, to, step).map(_.bigDecimal.stripTrailingZeros.toPlainString)
      }
      val count = Grid.combinationCount(values)
      if (count > Grid.MaxCombinations)
        Left(FuturesFailure.Invalid(s"Grid exceeds ${Grid.MaxCombinations} combinations"))
      else Right(Grid.cartesian(values).toVector)
    }
}
