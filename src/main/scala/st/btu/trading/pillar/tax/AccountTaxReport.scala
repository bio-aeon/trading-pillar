package st.btu.trading.pillar.tax

import st.btu.trading.pillar.models.domain.{AccountId, Currency, InstrumentKey, OperationRef}

import java.time.{Instant, LocalDate}

/** Selects the currency and the applicable rules for an account's annual report. */
enum TaxReportProfile {

  /** Reports the ledger figures in the given currency. */
  case Summary(target: Currency)

  /** Includes an estimate when the ledger and rates support it. */
  case ConfiguredEstimate(config: TaxConfig)

  /** The currency of the report's figures. */
  def currency: Currency = this match {
    case Summary(target) => target
    case ConfiguredEstimate(config) => config.baseCurrency
  }
}

/** A figure reported in both annual summaries and configured estimates. */
enum TaxFigure(val label: String) {

  /** Net proceeds less the cost of the FIFO lots sold. */
  case RealizedGains extends TaxFigure("Realized gains")

  /** Variation margin and fees charged on futures. */
  case FuturesResult extends TaxFigure("Futures result")

  /** Cash dividends and the recorded market value of stock dividends. */
  case DividendIncome extends TaxFigure("Dividend income")

  /** Cash coupons. */
  case CouponIncome extends TaxFigure("Coupon income")

  /** Cash rewards and the recorded market value of rewards received in units. */
  case RewardIncome extends TaxFigure("Reward income")

  /** Tax withheld by the broker, reduced by refunds. */
  case TaxesWithheld extends TaxFigure("Taxes withheld")
}

/** The subtotal of included contributions and the counts included and excluded for lack of FX. */
final case class TaxFigureTotal(amount: BigDecimal, included: Int, excluded: Int)

/** A ledger limitation visible separately from historical FX coverage. */
enum TaxLedgerIssue {

  /** Units whose cost remains unmatched after replaying the retained operations. */
  case Unmatched(instrument: InstrumentKey, quantity: BigDecimal)

  /** An in-kind dividend or reward had no recorded market price. */
  case UnpricedIncome(ref: OperationRef, date: LocalDate)
}

/** The result of applying an account's liability policy to the available inputs. */
enum TaxEstimate {

  /** The account is configured to report a summary. */
  case NoPolicy

  /** The account has a policy, but an estimate would lack material inputs. */
  case Withheld

  /** The configured rules were applied to the available annual figures. */
  case Available(
    exemptGains: Option[BigDecimal],
    taxableGains: BigDecimal,
    estimatedTax: BigDecimal
  )
}

/** Evidence for one dated FX requirement, including the figures that depend on it. */
final case class TaxFxCoverage(
  request: TaxFxRequest,
  figures: Set[TaxFigure],
  requiredSeries: Vector[TaxFxSeries],
  rate: Either[TaxFxFailure, TaxFxRate]
)

/** One account's annual figures with liability outcome, data cut-off and dated FX evidence. */
final case class AccountTaxReport(
  accountId: AccountId,
  year: Int,
  profile: TaxReportProfile,
  cutoff: Instant,
  earliestOperation: Option[LocalDate],
  hasActivity: Boolean,
  figures: Map[TaxFigure, TaxFigureTotal],
  estimate: TaxEstimate,
  fx: Vector[TaxFxCoverage],
  ledgerIssues: Vector[TaxLedgerIssue]
)
