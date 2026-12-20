package st.btu.trading.pillar.tax

import cats.syntax.functor.*
import cats.syntax.traverse.*
import st.btu.trading.pillar.models.domain.*

import java.time.{Instant, LocalDate}

/** Builds one year's [[AnnualTaxReport]] from a FIFO ledger plus the operations it was built from.
  * `operations` supplies what the ledger alone cannot: the dividend, coupon and withheld-tax
  * amounts, which never open or close a lot, the cash received as rewards, the market value of the
  * shares received as stock dividends and of the units received as rewards, which is income as well
  * as a new lot, and the variation margin and fees of futures, which have no lots. This is an
  * estimate for personal reference, not tax advice: it does not know about loss carry-forward, IIS
  * deductions, or any rule beyond the ones implemented here.
  */
object TaxReport {

  private val Zero = BigDecimal(0)

  /** Days in each year of `TaxConfig.longTermYears`. */
  val DaysPerYear = 365L

  /** Whether a lot held `holdingDays` counts as long-term under `config`; never under a regime
    * without a long-term exemption.
    */
  def isLongTerm(holdingDays: Long, config: TaxConfig): Boolean =
    config.longTermYears.exists(years => holdingDays >= years * DaysPerYear)

  /** Builds `year`'s tax report from `ledger` and the same `operations` it was computed from,
    * converting every monetary figure to `config.baseCurrency`.
    *
    * A realized gain is converted on the day of its sale: its proceeds less the cost in the
    * currency of the sale are converted together in that currency, and the cost in every other
    * currency is converted in its own and taken off. A gain with an amount that cannot be converted
    * is left out and counted once in `unconverted`.
    *
    * The year's variation margin and the fees charged on futures make the futures result, each
    * converted on its day. It is set against the gains in one base, so a loss on futures lowers the
    * taxable gains, to no less than zero.
    *
    * @param fxRate
    *   approximates a currency's conversion rate on or before a date, e.g. from the latest stored
    *   FX close
    * @param futures
    *   the instruments that are futures, whose fees count in the futures result
    */
  def annual(
    year: Int,
    ledger: LotLedger,
    operations: List[AccountOperation],
    fxRate: (Currency, LocalDate) => Option[BigDecimal],
    config: TaxConfig = TaxConfig(),
    futures: Set[InstrumentKey] = Set.empty
  ): AnnualTaxReport = {
    val inputs = prepare(year, ledger, operations, futures)
    val converted = inputs.value(config.baseCurrency, r => fxRate(r.source, r.date))
    val figures = totals(converted)
    val result = estimate(converted, figures, config)
    import TaxFigure.*
    AnnualTaxReport(
      year,
      figures(RealizedGains).amount,
      result.exemptGains,
      figures(FuturesResult).amount,
      result.taxableGains,
      figures(DividendIncome).amount,
      figures(CouponIncome).amount,
      figures(RewardIncome).amount,
      figures(TaxesWithheld).amount,
      result.estimatedTax,
      figures.valuesIterator.map(_.excluded).sum,
      config.baseCurrency
    )
  }

  private[tax] def prepare(
    year: Int,
    ledger: LotLedger,
    operations: List[AccountOperation],
    futures: Set[InstrumentKey]
  ): TaxYear = {
    val executed = operations.filter(_.state == OperationState.Executed)
    val withinYear = executed.filter(_.occurredOn.getYear == year)
    val sales = ledger.realized.iterator.filter(_.sellDate.getYear == year).map { gain =>
      TaxContribution(
        TaxFigure.RealizedGains,
        gain.sellDate,
        TaxAmount(gain.currency, gain.proceeds - gain.costBasis.getOrElse(gain.currency, Zero)),
        gain.costBasis.removed(gain.currency).toList.map { case (currency, amount) =>
          TaxAmount(currency, amount)
        },
        Some(gain.holdingDays)
      )
    }
    val unmatched = ledger.unmatched.toVector.sortBy(_._1).map { case (instrument, quantity) =>
      TaxLedgerIssue.Unmatched(instrument, quantity)
    }
    val unpriced = withinYear.iterator
      .filter { op =>
        op.price.isEmpty && op.quantity != Zero &&
        (op.kind == OperationKind.StockDividend ||
          (op.kind == OperationKind.Reward && op.instrument.isDefined))
      }
      .map(op => TaxLedgerIssue.UnpricedIncome(op.ref, op.occurredOn))
    val contributions =
      (sales ++ withinYear.iterator.flatMap(cashContribution(_, futures))).toVector
    TaxYear(
      contributions,
      executed.iterator.map(_.occurredOn).minOption,
      withinYear.nonEmpty || contributions.nonEmpty,
      unmatched ++ unpriced
    )
  }

  private def cashContribution(
    op: AccountOperation,
    futures: Set[InstrumentKey]
  ): Option[TaxContribution] = {
    def at(figure: TaxFigure, amount: BigDecimal): TaxContribution =
      TaxContribution(figure, op.occurredOn, TaxAmount(op.currency, amount), Nil, None)

    import TaxFigure.*
    op.kind match {
      case OperationKind.VariationMargin => Some(at(FuturesResult, op.amount))
      case OperationKind.Fee if op.instrument.exists(futures) => Some(at(FuturesResult, op.amount))
      case OperationKind.Dividend => Some(at(DividendIncome, op.amount))
      case OperationKind.StockDividend => op.price.map(p => at(DividendIncome, p * op.quantity))
      case OperationKind.Coupon => Some(at(CouponIncome, op.amount))
      case OperationKind.Reward if op.instrument.isEmpty => Some(at(RewardIncome, op.amount))
      case OperationKind.Reward => op.price.map(p => at(RewardIncome, p * op.quantity))
      case OperationKind.Tax => Some(at(TaxesWithheld, -op.amount))
      case OperationKind.Buy | OperationKind.Sell | OperationKind.SecurityIn |
          OperationKind.SecurityOut | OperationKind.Deposit | OperationKind.Withdrawal |
          OperationKind.Fee | OperationKind.Interest | OperationKind.RepoIncome |
          OperationKind.Exchange | OperationKind.Split | OperationKind.Conversion |
          OperationKind.Spinoff | OperationKind.Other =>
        None
    }
  }

  private[tax] def forAccount(
    accountId: AccountId,
    year: Int,
    cutoff: Instant,
    inputs: TaxYear,
    profile: TaxReportProfile,
    plan: TaxFxPlan,
    requirements: Map[TaxFxRequest, Set[TaxFigure]],
    rates: Map[TaxFxRequest, Either[TaxFxFailure, TaxFxRate]]
  ): AccountTaxReport = {
    val converted = inputs.value(profile.currency, rates.get(_).flatMap(_.toOption).map(_.value))
    val figures = totals(converted)
    val coverage = requirements.toVector
      .sortBy { case (request, _) => (request.date.toEpochDay, request.source.value) }
      .map { case (request, affected) =>
        TaxFxCoverage(
          request,
          affected,
          plan.seriesFor(request.source).getOrElse(Vector.empty),
          rates(request)
        )
      }
    val outcome = profile match {
      case TaxReportProfile.Summary(_) => TaxEstimate.NoPolicy
      case TaxReportProfile.ConfiguredEstimate(config) =>
        if (
          inputs.hasActivity && inputs.issues.isEmpty && figures.valuesIterator.forall(
            _.excluded == 0
          )
        )
          estimate(converted, figures, config)
        else TaxEstimate.Withheld
    }
    AccountTaxReport(
      accountId,
      year,
      profile,
      cutoff,
      inputs.earliestOperation,
      inputs.hasActivity,
      figures,
      outcome,
      coverage,
      inputs.issues
    )
  }

  private def totals(
    converted: Vector[(TaxContribution, Option[BigDecimal])]
  ): Map[TaxFigure, TaxFigureTotal] =
    TaxFigure.values.iterator.map(_ -> TaxFigureTotal(Zero, 0, 0)).toMap ++
      converted.groupMapReduce(_._1.figure) {
        case (_, Some(value)) => TaxFigureTotal(value, 1, 0)
        case (_, None) => TaxFigureTotal(Zero, 0, 1)
      } { (a, b) =>
        TaxFigureTotal(a.amount + b.amount, a.included + b.included, a.excluded + b.excluded)
      }

  private def estimate(
    converted: Vector[(TaxContribution, Option[BigDecimal])],
    figures: Map[TaxFigure, TaxFigureTotal],
    config: TaxConfig
  ): TaxEstimate.Available = {
    val exempt = converted.iterator.collect {
      case (contribution, Some(gain))
          if gain > Zero &&
            contribution.holdingDays.exists(isLongTerm(_, config)) =>
        gain
    }.sum
    val taxable =
      (figures(TaxFigure.RealizedGains).amount - exempt + figures(TaxFigure.FuturesResult).amount)
        .max(Zero)
    TaxEstimate.Available(config.longTermYears.as(exempt), taxable, progressiveTax(taxable, config))
  }

  private def progressiveTax(taxableGains: BigDecimal, config: TaxConfig): BigDecimal =
    if (taxableGains <= config.progressiveThreshold) taxableGains * config.lowerRate
    else
      config.progressiveThreshold * config.lowerRate +
        (taxableGains - config.progressiveThreshold) * config.upperRate
}

private[tax] final case class TaxAmount(currency: Currency, amount: BigDecimal)

private[tax] final case class TaxContribution(
  figure: TaxFigure,
  date: LocalDate,
  payment: TaxAmount,
  costs: List[TaxAmount],
  holdingDays: Option[Long]
) {
  def requests(target: Currency): Iterator[TaxFxRequest] =
    (Iterator.single(payment) ++ costs.iterator)
      .filter(amount => amount.amount.signum != 0 && amount.currency != target)
      .map(amount => TaxFxRequest(amount.currency, date))

  def value(target: Currency, rate: TaxFxRequest => Option[BigDecimal]): Option[BigDecimal] = {
    def convert(amount: TaxAmount): Option[BigDecimal] =
      if (amount.amount.signum == 0 || amount.currency == target) Some(amount.amount)
      else rate(TaxFxRequest(amount.currency, date)).map(amount.amount * _)

    for {
      proceeds <- convert(payment)
      convertedCosts <- costs.traverse(convert)
    } yield proceeds - convertedCosts.sum
  }
}

private[tax] final case class TaxYear(
  contributions: Vector[TaxContribution],
  earliestOperation: Option[LocalDate],
  hasActivity: Boolean,
  issues: Vector[TaxLedgerIssue]
) {
  def requirements(target: Currency): Map[TaxFxRequest, Set[TaxFigure]] =
    contributions.iterator
      .flatMap(c => c.requests(target).map(_ -> Set(c.figure)))
      .toVector
      .groupMapReduce(_._1)(_._2)(_ ++ _)

  def value(
    target: Currency,
    rate: TaxFxRequest => Option[BigDecimal]
  ): Vector[(TaxContribution, Option[BigDecimal])] =
    contributions.map(c => c -> c.value(target, rate))
}
