package st.btu.trading.pillar.tax

import cats.data.NonEmptyList
import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.tax.MovingWeightedAverageCostBasis.{Position, Report}

import java.time.{LocalDate, ZoneOffset}

class MovingWeightedAverageCostBasisSpec extends Specification {
  private val Start = LocalDate.of(2025, 1, 1)
  private val Account = AccountId(2)
  private val Stock = InstrumentKey(Broker.Ibkr, BrokerInstrumentId("MSFT"))
  private val Child = InstrumentKey(Broker.Ibkr, BrokerInstrumentId("CHILD"))
  private val Usd = Currency("USD")
  private val Eur = Currency("EUR")
  private val Gbp = Currency("GBP")
  private val Chf = Currency("CHF")

  private def day(offset: Int): LocalDate = Start.plusDays(offset.toLong)

  private def operation(
    kind: OperationKind,
    offset: Int,
    quantity: BigDecimal,
    amount: BigDecimal = 0,
    currency: Currency = Usd,
    instrument: InstrumentKey = Stock,
    price: Option[BigDecimal] = None,
    group: Option[OperationGroup] = None
  ): AccountOperation =
    AccountOperation(
      accountId = Account,
      ref = OperationRef(s"$kind/$offset/$instrument"),
      kind = kind,
      state = OperationState.Executed,
      occurredAt = day(offset).atStartOfDay(ZoneOffset.UTC).toInstant,
      instrument = Some(instrument),
      quantity = quantity,
      price = price,
      amount = amount,
      currency = currency,
      brokerType = BrokerOperationType("test"),
      group = group
    )

  private def replay(
    operations: List[AccountOperation],
    dates: Set[LocalDate],
    currencyOf: InstrumentKey => Option[Currency] = _ => Some(Usd),
    fx: (Currency, Currency, LocalDate) => Option[BigDecimal] = (_, _, _) => None,
    allocations: List[CorporateActionAllocation] = Nil,
    overrides: List[TransferLotOverride] = Nil
  ): Either[TransferLotOverrideError, Report] =
    MovingWeightedAverageCostBasis.replay(
      operations,
      currencyOf,
      fx,
      dates.maxBy(_.toEpochDay),
      dates,
      allocations = allocations,
      transferLotOverrides = overrides
    )

  "Moving weighted-average cost basis" >> {
    "purchases and disposals" >> {
      "assigns the pooled cost to a sale and keeps the remaining unit cost for the next purchase" >> {
        val operations = List(
          operation(OperationKind.Buy, 0, 2, -800),
          operation(OperationKind.Buy, 1, 2, -600),
          operation(OperationKind.Buy, 2, 4, -1000),
          operation(OperationKind.Sell, 3, -1, 320),
          operation(OperationKind.Buy, 4, 1, -380)
        )
        replay(operations, Set(day(2), day(3), day(4))) must beRight[Report].like { case report =>
          (report.positions(day(2))(Stock) mustEqual Position(8, Some(BigDecimal(300)), Usd)) and
            (report.positions(day(3))(Stock) mustEqual Position(7, Some(BigDecimal(300)), Usd)) and
            (report.positions(day(4))(Stock) mustEqual Position(8, Some(BigDecimal(310)), Usd)) and
            (report.disposals.map(_.costBasis) mustEqual List(Some(BigDecimal(300)))) and
            (report.disposals.map(_.realizedGain) mustEqual List(Some(BigDecimal(20))))
        }
      }

      "converts acquisition fees and sale fees in the instrument currency on their own dates" >> {
        val operations = List(
          operation(OperationKind.Buy, 0, 2, -200),
          operation(OperationKind.Fee, 0, 0, -10, Chf),
          operation(OperationKind.Buy, 1, 2, -200),
          operation(OperationKind.Sell, 2, -1, 130),
          operation(OperationKind.Fee, 2, 0, -5, Chf)
        )
        val rates = Map(
          (Usd, Eur, day(0)) -> BigDecimal("0.9"),
          (Chf, Eur, day(0)) -> BigDecimal(1),
          (Usd, Eur, day(1)) -> BigDecimal("0.8"),
          (Usd, Eur, day(2)) -> BigDecimal("0.95"),
          (Chf, Eur, day(2)) -> BigDecimal("1.2")
        )
        replay(
          operations,
          Set(day(2)),
          _ => Some(Eur),
          (from, to, on) => rates.get((from, to, on))
        ) must
          beRight[Report].like { case report =>
            (report
              .positions(day(2))(Stock) mustEqual Position(3, Some(BigDecimal("87.5")), Eur)) and
              (report.disposals.map(_.proceeds) mustEqual List(Some(BigDecimal("117.5")))) and
              (report.disposals.map(_.realizedGain) mustEqual List(Some(BigDecimal(30))))
          }
      }

      "keeps gains incomplete when a sale exceeds the available units" >> {
        val operations = List(
          operation(OperationKind.Buy, 0, BigDecimal("0.5"), -50),
          operation(OperationKind.Sell, 1, -1, 120)
        )
        replay(operations, Set(day(1))) must beRight[Report].like { case report =>
          val disposal = report.disposals.head
          (disposal.matchedQuantity mustEqual BigDecimal("0.5")) and
            (disposal.costBasis must beSome(BigDecimal(50))) and
            (disposal.realizedGain must beNone) and
            (report.positions(day(1)) must beEmpty)
        }
      }

      "opens a new long pool only after a short position has been covered" >> {
        val operations = List(
          operation(OperationKind.Sell, 0, -1, 50),
          operation(OperationKind.Buy, 1, 1, -60),
          operation(OperationKind.Buy, 2, 1, -42)
        )
        replay(operations, Set(day(0), day(1), day(2))) must beRight[Report].like { case report =>
          (report.positions(day(0)) must beEmpty) and
            (report.positions(day(1)) must beEmpty) and
            (report.positions(day(2))(Stock) mustEqual Position(1, Some(BigDecimal(42)), Usd))
        }
      }
    }

    "transfers and corporate actions" >> {
      "opens reviewed lots together and moves a dated share of their cost through a spin-off" >> {
        val first = operation(OperationKind.SecurityIn, 2, 2)
        val last = operation(OperationKind.SecurityIn, 4, 2)
        val group = OperationGroup("spin-off")
        val operations = List(
          first,
          last,
          operation(OperationKind.Spinoff, 5, 0, group = Some(group)),
          operation(OperationKind.Spinoff, 5, 1, instrument = Child, group = Some(group))
        )
        val overrideLots = TransferLotOverride(
          Stock,
          NonEmptyList
            .of(first, last)
            .map(op => TransferLotMember(op.ref, op.quantity, op.occurredAt)),
          NonEmptyList.of(
            TransferAcquisitionLot(2, 120, Usd, day(0)),
            TransferAcquisitionLot(2, 160, Usd, day(1))
          )
        )
        val rates = Map(
          (Usd, Eur, day(0)) -> BigDecimal("0.9"),
          (Usd, Eur, day(1)) -> BigDecimal("0.8"),
          (Eur, Gbp, day(5)) -> BigDecimal("0.85")
        )
        val beforeLastTransfer = replay(operations, Set(day(2)), overrides = List(overrideLots))
        val afterLastTransfer = replay(
          operations,
          Set(day(2), day(4), day(5)),
          key => Some(if (key == Child) Gbp else Eur),
          (from, to, on) => rates.get((from, to, on)),
          allocations = List(CorporateActionAllocation(group, Child, BigDecimal("0.25"))),
          overrides = List(overrideLots)
        )
        (beforeLastTransfer must beRight[Report].like { case report =>
          report.positions(day(2))(Stock) mustEqual Position(2, None, Usd)
        }) and (afterLastTransfer must beRight[Report].like { case report =>
          (report.positions(day(2))(Stock) mustEqual Position(2, None, Eur)) and
            (report.positions(day(4))(Stock) mustEqual Position(4, Some(BigDecimal(59)), Eur)) and
            (report
              .positions(day(5))(Stock) mustEqual Position(4, Some(BigDecimal("44.25")), Eur)) and
            (report.positions(day(5))(Child) mustEqual Position(1, Some(BigDecimal("50.15")), Gbp))
        })
      }

      "compares cash and received securities in one currency before allocating merger cost" >> {
        val group = OperationGroup("merger")
        val outgoing = operation(OperationKind.Conversion, 1, -1, 50, group = Some(group))
        val incoming = operation(
          OperationKind.Conversion,
          1,
          1,
          currency = Eur,
          instrument = Child,
          price = Some(40),
          group = Some(group)
        )
        val operations = List(operation(OperationKind.Buy, 0, 1, -80), outgoing, incoming)
        val rates =
          Map((Usd, Eur, day(1)) -> BigDecimal("0.8"), (Eur, Usd, day(1)) -> BigDecimal("1.25"))
        replay(
          operations,
          Set(day(1)),
          key => Some(if (key == Child) Eur else Usd),
          (from, to, on) => rates.get((from, to, on))
        ) must beRight[Report].like { case report =>
          (report.positions(day(1))(Child) mustEqual Position(1, Some(BigDecimal(32)), Eur)) and
            (report.disposals.map(_.costBasis) mustEqual List(Some(BigDecimal(40)))) and
            (report.disposals.map(_.realizedGain) mustEqual List(Some(BigDecimal(10))))
        }
      }

      "marks a merger allocation unavailable when the currencies cannot be compared" >> {
        val group = OperationGroup("merger")
        val outgoing = operation(OperationKind.Conversion, 1, -1, 50, group = Some(group))
        val incoming = operation(
          OperationKind.Conversion,
          1,
          1,
          currency = Eur,
          instrument = Child,
          price = Some(40),
          group = Some(group)
        )
        val operations = List(operation(OperationKind.Buy, 0, 1, -80), outgoing, incoming)
        replay(operations, Set(day(1)), key => Some(if (key == Child) Eur else Usd)) must
          beRight[Report].like { case report =>
            (report.positions(day(1))(Child) mustEqual Position(1, None, Eur)) and
              (report.disposals must beEmpty) and
              (report.unallocatedDisposals mustEqual Set(outgoing.ref))
          }
      }

      "keeps an unknown acquisition cost unavailable until the pool exits" >> {
        val operations = List(
          operation(OperationKind.SecurityIn, 0, 2),
          operation(OperationKind.Buy, 1, 1, -40),
          operation(OperationKind.Sell, 2, -1, 50),
          operation(OperationKind.Sell, 3, -2, 100),
          operation(OperationKind.Buy, 4, 1, -42)
        )
        replay(operations, Set(day(2), day(4))) must beRight[Report].like { case report =>
          (report.positions(day(2))(Stock) mustEqual Position(2, None, Usd)) and
            (report.disposals.map(_.costBasis) mustEqual List(None, None)) and
            (report.positions(day(4))(Stock) mustEqual Position(1, Some(BigDecimal(42)), Usd))
        }
      }

      "uses explicit zero cost without requiring a historical rate" >> {
        val transfer = operation(OperationKind.SecurityIn, 0, 2, currency = Eur, price = Some(0))
        replay(List(transfer), Set(day(0))) must beRight[Report].like { case report =>
          report.positions(day(0))(Stock) mustEqual Position(2, Some(BigDecimal(0)), Usd)
        }
      }
    }
  }
}
