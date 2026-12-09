package st.btu.trading.pillar.services

import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.tcs.FuturesInstrumentType

/** Translates Tinkoff operations into `AccountOperation`s. Pure: the translation of an operation
  * depends on nothing but the operation and the currency instruments the translation knows.
  */
final class TcsOperationTranslation private (currencyInstruments: Map[Figi, Currency]) {
  import TcsOperationTranslation.*

  /** The translations of `operation`: one, or the two legs of a currency conversion.
    *
    * The kind comes from the operation's type, and is `OperationKind.Other` for a type this library
    * does not name. The state is executed or canceled as Tinkoff reports it and pending otherwise.
    * The quantity is the executed units, `quantity` less `quantityRest`, signed by the kind. The
    * `ref` is the operation's own, `TcsPortfolioOperation.ref`.
    *
    * The amount is the operation's payment, except for futures and transfers of securities. A
    * variation margin is positive when credited and negative when debited, whichever sign Tinkoff
    * gives it, and its quantity is zero. The buy or sale of a futures contract, and an expiration,
    * have an amount of zero, and so does a transfer of securities in or out, whose payment is the
    * value of the units transferred.
    *
    * The buy or sale of a currency instrument whose currency the translation knows is a conversion:
    * two `exchange` legs with no instrument, price or quantity. One carries the payment in its
    * currency, the other the executed units in the instrument's currency, positive for a buy and
    * negative for a sale, and each leg's `ref` is the operation's with the leg's currency as the
    * suffix. An instrument paid for in its own currency is translated as a holding.
    */
  def translate(operation: TcsPortfolioOperation): List[AccountOperation] = {
    val kind = kindOf(operation.operationTypeEnum)
    conversionCurrency(operation, kind).fold(List(single(operation, kind)))(
      conversion(operation, kind, _)
    )
  }

  /** `operation` paired with its translations. */
  def recordOf(operation: TcsPortfolioOperation): TcsOperationRecord =
    TcsOperationRecord(operation, translate(operation))

  private def conversionCurrency(
    operation: TcsPortfolioOperation,
    kind: OperationKind
  ): Option[Currency] =
    if (isTrade(kind))
      operation.figi.flatMap(currencyInstruments.get).filter(_ != operation.currency)
    else None
}

object TcsOperationTranslation {

  /** A translation that takes the buy or sale of an instrument in `currencyInstruments` for a
    * conversion into that instrument's currency.
    */
  def apply(currencyInstruments: Map[Figi, Currency]): TcsOperationTranslation =
    new TcsOperationTranslation(currencyInstruments)

  private def single(operation: TcsPortfolioOperation, kind: OperationKind): AccountOperation =
    AccountOperation(
      accountId = operation.accountId,
      ref = operation.ref,
      kind = kind,
      state = stateOf(operation.statusEnum),
      occurredAt = operation.createdAt.toInstant,
      instrument =
        operation.figi.map(figi => InstrumentKey(Broker.Tinkoff, BrokerInstrumentId(figi.value))),
      quantity = signedQuantity(kind, executedUnits(operation)),
      price = Some(operation.price).filter(_.signum != 0),
      amount = amountOf(operation, kind),
      currency = operation.currency,
      brokerType = BrokerOperationType(operation.operationType.value)
    )

  private def conversion(
    operation: TcsPortfolioOperation,
    kind: OperationKind,
    currency: Currency
  ): List[AccountOperation] =
    List(
      leg(operation, operation.amount, operation.currency),
      leg(operation, signedQuantity(kind, executedUnits(operation)), currency)
    )

  private def leg(
    operation: TcsPortfolioOperation,
    amount: BigDecimal,
    currency: Currency
  ): AccountOperation =
    AccountOperation(
      accountId = operation.accountId,
      ref = operation.refWith(currency.value),
      kind = OperationKind.Exchange,
      state = stateOf(operation.statusEnum),
      occurredAt = operation.createdAt.toInstant,
      instrument = None,
      quantity = BigDecimal(0),
      price = None,
      amount = amount,
      currency = currency,
      brokerType = BrokerOperationType(operation.operationType.value)
    )

  private def kindOf(operationType: OperationType): OperationKind = {
    import OperationType.*
    operationType match {
      case Buy | BuyCard | BuyMargin | DeliveryBuy =>
        OperationKind.Buy
      case Sell | SellCard | SellMargin | DeliverySell | BondRepaymentFull =>
        OperationKind.Sell
      case InputSecurities =>
        OperationKind.SecurityIn
      case OutputSecurities =>
        OperationKind.SecurityOut
      case Input | InputSwift | InputAcquiring | InpMulti =>
        OperationKind.Deposit
      case Output | OutputSwift | OutputAcquiring | OutMulti =>
        OperationKind.Withdrawal
      case Dividend | DivExt =>
        OperationKind.Dividend
      case Coupon =>
        OperationKind.Coupon
      case Overnight | OverIncome =>
        OperationKind.Interest
      case BrokerFee | ServiceFee | MarginFee | SuccessFee | TrackMfee | TrackPfee | CashFee |
          OutFee | AdviceFee | OtherFee | OutStampDuty | OutputPenalty | OverCom | Funding =>
        OperationKind.Fee
      case Tax | TaxProgressive | BondTax | BondTaxProgressive | DividendTax |
          DividendTaxProgressive | BenefitTax | BenefitTaxProgressive | TaxCorrection |
          TaxCorrectionProgressive | TaxCorrectionCoupon | TaxRepo | TaxRepoProgressive |
          TaxRepoHold | TaxRepoHoldProgressive | TaxRepoRefund | TaxRepoRefundProgressive =>
        OperationKind.Tax
      case AccruingVarmargin | WritingOffVarmargin =>
        OperationKind.VariationMargin
      case FutureExpiration | Unknown(_) =>
        OperationKind.Other
    }
  }

  private def amountOf(operation: TcsPortfolioOperation, kind: OperationKind): BigDecimal =
    operation.operationTypeEnum match {
      case OperationType.AccruingVarmargin => operation.amount.abs
      case OperationType.WritingOffVarmargin => -operation.amount.abs
      case OperationType.FutureExpiration | OperationType.InputSecurities |
          OperationType.OutputSecurities =>
        BigDecimal(0)
      case _ if isFuturesTrade(operation, kind) => BigDecimal(0)
      case _ => operation.amount
    }

  private def isTrade(kind: OperationKind): Boolean =
    kind == OperationKind.Buy || kind == OperationKind.Sell

  private def isFuturesTrade(operation: TcsPortfolioOperation, kind: OperationKind): Boolean =
    operation.instrumentType.exists(_.value == FuturesInstrumentType) && isTrade(kind)

  private def executedUnits(operation: TcsPortfolioOperation): Int =
    operation.quantity - operation.quantityRest

  private def stateOf(status: OperationStatus): OperationState =
    status match {
      case OperationStatus.Executed => OperationState.Executed
      case OperationStatus.Canceled => OperationState.Canceled
      case OperationStatus.Progress | OperationStatus.Unknown(_) => OperationState.Pending
    }

  private def signedQuantity(kind: OperationKind, executedUnits: Int): BigDecimal =
    kind match {
      case OperationKind.Buy | OperationKind.SecurityIn => BigDecimal(executedUnits)
      case OperationKind.Sell | OperationKind.SecurityOut => BigDecimal(-executedUnits)
      case OperationKind.Deposit | OperationKind.Withdrawal | OperationKind.Dividend |
          OperationKind.Coupon | OperationKind.Interest | OperationKind.Fee | OperationKind.Tax |
          OperationKind.Exchange | OperationKind.Split | OperationKind.Conversion |
          OperationKind.Spinoff | OperationKind.StockDividend | OperationKind.Reward |
          OperationKind.VariationMargin | OperationKind.RepoIncome | OperationKind.Other =>
        BigDecimal(0)
    }
}
