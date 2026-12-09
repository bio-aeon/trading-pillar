package st.btu.trading.pillar.services

import cats.data.NonEmptyList
import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.models.domain.OperationRef.value
import st.btu.trading.pillar.testkit.MarketDataFakes.instrumentKey

import java.time.Instant

class CorrectionTranslationSpec extends Specification {

  private val accountId = AccountId(1)
  private val effectiveAt = Instant.parse("2022-10-19T00:00:00Z")
  private val rub = Currency("RUB")

  private def entry(change: CorrectionChange): CorrectionEntry =
    CorrectionEntry(CorrectionEntryId(12), accountId, effectiveAt, rub, change)

  private def ofUnits(
    kind: CorrectionKind.OfUnits,
    cash: BigDecimal,
    first: CorrectionLeg,
    rest: CorrectionLeg*
  ): CorrectionEntry =
    entry(CorrectionChange.Units(kind, cash, NonEmptyList(first, rest.toList)))

  private def ofCash(kind: CorrectionKind.OfCash, amount: BigDecimal): CorrectionEntry =
    entry(CorrectionChange.Cash(kind, amount))

  private def leg(id: Long, figi: String, quantity: BigDecimal): CorrectionLeg =
    CorrectionLeg(CorrectionLegId(id), instrumentKey(figi), quantity, None)

  private def refsAndCash(operations: List[AccountOperation]): List[(String, BigDecimal)] =
    operations.map(operation => operation.ref.value -> operation.amount)

  "CorrectionTranslation" >> {
    "translate" >> {
      "turns a conversion into conversion legs of one group, at the entry's instant and in its currency" >> {
        val zy = leg(3, "ZY", -21)
        val dna = CorrectionLeg(CorrectionLegId(4), instrumentKey("DNA"), 1, Some(BigDecimal(9)))

        CorrectionTranslation.translate(
          ofUnits(CorrectionKind.Conversion, 0, zy, dna)
        ) must_== List(
          AccountOperation(
            accountId,
            OperationRef("correction:12/3"),
            OperationKind.Conversion,
            OperationState.Executed,
            effectiveAt,
            Some(instrumentKey("ZY")),
            -21,
            None,
            0,
            rub,
            BrokerOperationType("correction conversion"),
            Some(OperationGroup("correction:12"))
          ),
          AccountOperation(
            accountId,
            OperationRef("correction:12/4"),
            OperationKind.Conversion,
            OperationState.Executed,
            effectiveAt,
            Some(instrumentKey("DNA")),
            1,
            Some(9),
            0,
            rub,
            BrokerOperationType("correction conversion"),
            Some(OperationGroup("correction:12"))
          )
        )
      }

      "puts the cash on the leg with the lowest id that gives units up" >> {
        val entered = ofUnits(
          CorrectionKind.Conversion,
          100,
          leg(1, "NEW", 5),
          leg(5, "OLD1", -3),
          leg(3, "OLD2", -4)
        )

        refsAndCash(CorrectionTranslation.translate(entered)) must_==
          List("correction:12/1" -> 0, "correction:12/5" -> 0, "correction:12/3" -> 100)
      }

      "puts the cash on the leg with the lowest id when no leg gives units up" >> {
        val entered = ofUnits(CorrectionKind.Conversion, -50, leg(4, "A", 2), leg(2, "B", 3))

        refsAndCash(CorrectionTranslation.translate(entered)) must_==
          List("correction:12/4" -> 0, "correction:12/2" -> -50)
      }

      "turns a split, a spin-off and a removal into split, spin-off and transfer-out legs" >> {
        List(CorrectionKind.Split, CorrectionKind.Spinoff, CorrectionKind.Removal).map(kind =>
          CorrectionTranslation.translate(ofUnits(kind, 0, leg(1, "A", -2))).map(_.kind)
        ) must_== List(
          List(OperationKind.Split),
          List(OperationKind.Spinoff),
          List(OperationKind.SecurityOut)
        )
      }

      "turns cash alone into one operation of its cash, with no instrument, units or group" >> {
        val margin = ofCash(CorrectionKind.VariationMargin, BigDecimal("106274.85"))

        CorrectionTranslation.translate(margin) must_== List(
          AccountOperation(
            accountId,
            OperationRef("correction:12"),
            OperationKind.VariationMargin,
            OperationState.Executed,
            effectiveAt,
            None,
            0,
            None,
            BigDecimal("106274.85"),
            rub,
            BrokerOperationType("correction variation_margin"),
            None
          )
        )
      }

      "records withheld tax as a cash debit" >> {
        CorrectionTranslation.translate(ofCash(CorrectionKind.Tax, BigDecimal("-1971"))) must_==
          List(
            AccountOperation(
              accountId,
              OperationRef("correction:12"),
              OperationKind.Tax,
              OperationState.Executed,
              effectiveAt,
              None,
              0,
              None,
              BigDecimal("-1971"),
              rub,
              BrokerOperationType("correction tax"),
              None
            )
          )
      }

      "records REPO income as a cash credit in its currency" >> {
        val usd = Currency("USD")
        val income = ofCash(CorrectionKind.RepoIncome, BigDecimal("0.44")).copy(currency = usd)

        CorrectionTranslation.translate(income) must_==
          List(
            AccountOperation(
              accountId,
              OperationRef("correction:12"),
              OperationKind.RepoIncome,
              OperationState.Executed,
              effectiveAt,
              None,
              0,
              None,
              BigDecimal("0.44"),
              usd,
              BrokerOperationType("correction repo_income"),
              None
            )
          )
      }

      "turns a fee and other cash into a fee and an other operation" >> {
        List(CorrectionKind.Fee, CorrectionKind.Other).map(kind =>
          CorrectionTranslation.translate(ofCash(kind, -5)).map(_.kind)
        ) must_== List(List(OperationKind.Fee), List(OperationKind.Other))
      }
    }
  }
}
