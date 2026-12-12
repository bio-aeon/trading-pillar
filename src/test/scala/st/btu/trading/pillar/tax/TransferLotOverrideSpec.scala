package st.btu.trading.pillar.tax

import cats.data.NonEmptyList
import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.testkit.AnalyticsFakes
import st.btu.trading.pillar.testkit.MarketDataFakes.instrumentKey
import st.btu.trading.pillar.testkit.TaxFakes.lot

import java.time.{Instant, LocalDate}

class TransferLotOverrideSpec extends Specification {

  private val Account = AccountId(1)
  private val ParentSymbol = "FUND"
  private val Parent = instrumentKey(ParentSymbol)
  private val Usd = Currency("USD")
  private val FirstAcquisition = LocalDate.of(2024, 1, 2)
  private val FirstOccurrence = Instant.parse("2024-08-30T23:30:00Z")
  private val SecondOccurrence = Instant.parse("2024-08-31T00:30:00Z")
  private val SaleOccurrence = Instant.parse("2024-09-10T12:00:00Z")
  private val CorporateAction = OperationGroup("fund-spinoff")

  private def operation(
    kind: OperationKind,
    quantity: BigDecimal,
    at: Instant,
    symbol: String = ParentSymbol,
    amount: BigDecimal = 0
  ): AccountOperation =
    AnalyticsFakes.accountOperation(
      Account,
      kind,
      amount,
      at,
      Some(symbol),
      quantity,
      currency = "USD"
    )

  private def transfer(quantity: BigDecimal, at: Instant = FirstOccurrence): AccountOperation =
    operation(OperationKind.SecurityIn, quantity, at)

  private def sale(quantity: BigDecimal, at: Instant = SaleOccurrence): AccountOperation =
    operation(OperationKind.Sell, -quantity, at, amount = 200)

  private def member(op: AccountOperation): TransferLotMember =
    TransferLotMember(op.ref, op.quantity, op.occurredAt)

  private def acquisition(
    quantity: BigDecimal,
    cost: BigDecimal,
    acquiredOn: LocalDate = FirstAcquisition
  ): TransferAcquisitionLot =
    TransferAcquisitionLot(quantity, cost, Usd, acquiredOn)

  private def grouped(first: AccountOperation, second: AccountOperation): TransferLotOverride =
    TransferLotOverride(
      Parent,
      NonEmptyList.of(member(first), member(second)),
      NonEmptyList.of(
        acquisition(4, 40),
        acquisition(4, 80, FirstAcquisition.plusDays(1)),
        acquisition(4, 120, FirstAcquisition.plusDays(2)),
        acquisition(4, 160, FirstAcquisition.plusDays(3)),
        acquisition(4, 200, FirstAcquisition.plusDays(4)),
        acquisition(4, 240, FirstAcquisition.plusDays(5))
      )
    )

  private final case class GroupedTransfer(
    first: AccountOperation,
    second: AccountOperation,
    entered: TransferLotOverride
  )

  private def groupedTransfer: GroupedTransfer = {
    val first = transfer(4)
    val second = transfer(20, SecondOccurrence)
    GroupedTransfer(first, second, grouped(first, second))
  }

  "TaxLots" >> {
    "reviewed acquisitions" >> {
      "consumes the earlier lot of a single incoming transfer first" >> {
        val incoming = transfer(4)
        val later = FirstAcquisition.plusMonths(2)
        val entered = TransferLotOverride(
          Parent,
          NonEmptyList.one(member(incoming)),
          NonEmptyList.of(acquisition(2, 80, later), acquisition(2, 40))
        )
        val legacy = TransferCost(incoming.ref, 1000, Usd, None)

        TaxLots.fifoWithTransferLots(
          List(sale(2), incoming),
          _ => None,
          List(entered),
          transferCosts = List(legacy)
        ) must beRight[LotLedger].like { ledger =>
          ledger.realized.map(_.costBasis) must_== List(Map(Usd -> BigDecimal(40)))
          ledger.open(Parent) must_== List(lot(Parent, 2, 40, later, Usd))
        }
      }

      "applies all lots of a transfer spanning UTC midnight once" >> {
        val GroupedTransfer(first, second, entered) = groupedTransfer
        val dividend =
          operation(OperationKind.Dividend, 0, Instant.parse("2024-08-31T00:00:00Z"), amount = 3)

        TaxLots.fifoWithTransferLots(
          List(second, dividend, first, sale(5)),
          _ => None,
          List(entered)
        ) must beRight[LotLedger].like { ledger =>
          ledger.realized.map(gain => (gain.quantity, gain.costBasis)) must_==
            List((BigDecimal(5), Map(Usd -> BigDecimal(60))))
          ledger.open(Parent).map(_.quantity) must_== List(3, 4, 4, 4, 4).map(BigDecimal(_))
          ledger.open(Parent).map(_.acquiredOn) must_==
            (1L to 5L).map(FirstAcquisition.plusDays).toList
        }
      }

      "allows a zero-unit buy between linked transfer rows" >> {
        val GroupedTransfer(first, second, entered) = groupedTransfer
        val emptyBuy = operation(OperationKind.Buy, 0, FirstOccurrence.plusSeconds(60))

        TaxLots.fifoWithTransferLots(
          List(first, emptyBuy, second),
          _ => None,
          List(entered)
        ) must beRight[LotLedger].like { ledger =>
          ledger.open(Parent).map(_.quantity) must_== List(4, 4, 4, 4, 4, 4).map(BigDecimal(_))
          ledger.unmatched must beEmpty
        }
      }

      "keeps the entered order for lots acquired on the same day" >> {
        val incoming = transfer(4)
        val entered = TransferLotOverride(
          Parent,
          NonEmptyList.one(member(incoming)),
          NonEmptyList.of(acquisition(2, 80), acquisition(2, 40))
        )

        TaxLots.fifoWithTransferLots(
          List(incoming, sale(2)),
          _ => None,
          List(entered)
        ) must beRight[LotLedger].like { ledger =>
          ledger.realized.map(_.costBasis) must_== List(Map(Usd -> BigDecimal(80)))
        }
      }

      "keeps an earlier unmatched sale separate from a later transfer" >> {
        val incoming = transfer(2)
        val entered = TransferLotOverride(
          Parent,
          NonEmptyList.one(member(incoming)),
          NonEmptyList.one(acquisition(2, 40))
        )

        TaxLots.fifoWithTransferLots(
          List(incoming, sale(1, FirstOccurrence.minusSeconds(1))),
          _ => None,
          List(entered)
        ) must beRight[LotLedger].like { ledger =>
          ledger.unmatched must_== Map(Parent -> BigDecimal(1))
          ledger.open(Parent) must_== List(lot(Parent, 2, 20, FirstAcquisition, Usd))
        }
      }

      "invalid allocations" >> {
        "rejects revised members even when their total quantity matches" >> {
          val GroupedTransfer(first, second, entered) = groupedTransfer

          TaxLots.fifoWithTransferLots(
            List(first.copy(quantity = 5), second.copy(quantity = 19)),
            _ => None,
            List(entered)
          ) must beLeft(TransferLotOverrideError.ChangedMember(first.ref))
        }

        "rejects a ledger missing part of the transfer" >> {
          val GroupedTransfer(first, second, entered) = groupedTransfer

          TaxLots.fifoWithTransferLots(List(first), _ => None, List(entered)) must beLeft(
            TransferLotOverrideError.IneligibleMember(second.ref)
          )
        }

        "rejects a transfer assigned in two overrides" >> {
          val GroupedTransfer(first, second, entered) = groupedTransfer

          TaxLots.fifoWithTransferLots(
            List(first, second),
            _ => None,
            List(entered, entered)
          ) must beLeft(TransferLotOverrideError.RepeatedMember(first.ref))
        }

        "rejects an acquisition after the first transfer row" >> {
          val GroupedTransfer(first, second, entered) = groupedTransfer
          val laterAcquisition =
            entered.copy(lots = NonEmptyList.one(acquisition(24, 840, second.occurredOn)))

          TaxLots.fifoWithTransferLots(
            List(first, second),
            _ => None,
            List(laterAcquisition)
          ) must beLeft(TransferLotOverrideError.InvalidLot(first.ref))
        }

        "rejects an allocation that omits some transferred units" >> {
          val incoming = transfer(4)
          val entered = TransferLotOverride(
            Parent,
            NonEmptyList.one(member(incoming)),
            NonEmptyList.one(acquisition(3, 40))
          )

          TaxLots.fifoWithTransferLots(List(incoming), _ => None, List(entered)) must beLeft(
            TransferLotOverrideError.QuantityMismatch(incoming.ref)
          )
        }

        "rejects a sale between linked transfer rows" >> {
          val GroupedTransfer(first, second, entered) = groupedTransfer
          val interimSale = sale(1, FirstOccurrence.plusSeconds(60))

          TaxLots.fifoWithTransferLots(
            List(first, interimSale, second),
            _ => None,
            List(entered)
          ) must beLeft(TransferLotOverrideError.InterveningOperation(first.ref))
        }

        "detects a missing fractional unit at full ledger precision" >> {
          val largeQuantity = BigDecimal("12345678901234567890.123456789012345678")
          val first = transfer(largeQuantity)
          val second = transfer(BigDecimal("0.000000000000000001"), SecondOccurrence)
          val entered =
            grouped(first, second).copy(lots = NonEmptyList.one(acquisition(largeQuantity, 840)))

          TaxLots.fifoWithTransferLots(List(first, second), _ => None, List(entered)) must beLeft(
            TransferLotOverrideError.QuantityMismatch(first.ref)
          )
        }

        "rejects a grouped spin-off touching the transfer before its parent row is reached" >> {
          val GroupedTransfer(first, second, entered) = groupedTransfer
          val child =
            operation(OperationKind.Spinoff, 1, FirstOccurrence.plusSeconds(60), symbol = "CHILD")
              .copy(group = Some(CorporateAction))
          val parent = operation(OperationKind.Spinoff, 0, SaleOccurrence)
            .copy(group = Some(CorporateAction))

          TaxLots.fifoWithTransferLots(
            List(first, child, second, parent),
            _ => None,
            List(entered)
          ) must beLeft(TransferLotOverrideError.InterveningOperation(first.ref))
        }
      }
    }
  }
}
