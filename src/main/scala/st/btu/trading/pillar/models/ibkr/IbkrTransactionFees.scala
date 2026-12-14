package st.btu.trading.pillar.models.ibkr

import cats.syntax.traverse.*
import st.btu.trading.pillar.models.ibkr.IbkrAttributes.{Name, value}

import java.time.{LocalDate, LocalDateTime}

// The broker gives separately booked daily charges their own IDs.
private[pillar] object IbkrTransactionFees {

  private val FrenchDailyTradeCharge = "French Daily Trade Charge Tax"
  private val IdPrefix = "transaction-tax:"

  def accepts(attributes: Map[String, String]): Boolean =
    value(attributes, Name.TaxDescription).exists(_.equalsIgnoreCase(FrenchDailyTradeCharge))

  def storageId(id: IbkrTransactionId): IbkrTransactionId =
    IbkrTransactionId(s"$IdPrefix${id.value}")

  def feeId(row: IbkrReportedRow): Option[IbkrTransactionId] =
    Option.when(
      row.section == IbkrSection.CashTransaction && row.transactionId.value.startsWith(IdPrefix)
    )(IbkrTransactionId(row.transactionId.value.stripPrefix(IdPrefix)))

  def otherIds(row: IbkrReportedRow): Iterator[IbkrTransactionId] =
    row.section match {
      case IbkrSection.Trade =>
        Iterator.single(row.transactionId) ++
          value(row.attributes, Name.TradeId).iterator.map(IbkrTransactionId(_))
      case IbkrSection.CashTransaction =>
        Iterator.single(row.transactionId).filter(_ => feeId(row).isEmpty)
      case IbkrSection.Transfer | IbkrSection.CorporateAction => Iterator.empty
    }

  def checkOverlaps(rows: List[IbkrReportedRow]): Either[IbkrStatementError, Unit] = {
    val fees = rows.flatMap(feeId)
    if (fees.isEmpty) Right(())
    else {
      val represented = rows.iterator.flatMap(otherIds).toSet
      fees
        .find(represented)
        .map(id =>
          IbkrStatementError
            .Malformed(s"transaction tax ${id.value} shares an ID with a trade or cash transaction")
        )
        .toLeft(())
    }
  }

  def statementRows(
    rows: List[IbkrReportedRow]
  ): Either[IbkrStatementError, List[IbkrReportedRow]] = {
    val (fees, otherRows) = rows.partition(row => feeId(row).isDefined)
    if (fees.isEmpty) Right(rows)
    else {
      val feesById = fees.groupBy(_.transactionId)
      for {
        _ <- checkOverlaps(rows)
        distinct <- fees.distinctBy(_.transactionId).traverse { fee =>
          if (feesById(fee.transactionId).exists(row => terms(row) != terms(fee)))
            Left(
              IbkrStatementError.Malformed(
                s"conflicting transaction tax rows for ${fee.transactionId.value.stripPrefix(IdPrefix)}"
              )
            )
          else Right(fee)
        }
      } yield otherRows ++ distinct
    }
  }

  private final case class Terms(
    amount: Option[BigDecimal],
    currency: Option[String],
    date: Option[LocalDateTime],
    reportDate: LocalDate
  )

  private def terms(row: IbkrReportedRow): Terms = Terms(
    value(row.attributes, Name.TaxAmount).flatMap(IbkrAttributes.decimal),
    value(row.attributes, Name.Currency),
    value(row.attributes, Name.Date).flatMap(IbkrAttributes.dateTime),
    row.reportDate
  )
}
