package st.btu.trading.pillar.services

import org.specs2.mutable.Specification
import org.specs2.specification.core.Fragments
import ru.tinkoff.piapi.contract.v1.operations.OperationType as ContractOperationType
import st.btu.trading.pillar.models.domain.*
import st.btu.trading.pillar.testkit.AnalyticsFakes

import java.time.{Instant, ZoneOffset, ZonedDateTime}

class TcsOperationTranslationSpec extends Specification {

  private val accountId = AccountId(7)
  private val occurredAt = Instant.parse("2026-03-02T09:30:00Z")
  private val executed = "OPERATION_STATE_EXECUTED"

  // Every operation type of the Tinkoff contract, by the kind it is translated to.
  private val typeNamesByKind: List[(OperationKind, List[String])] = List(
    OperationKind.Buy -> List("BUY", "BUY_CARD", "BUY_MARGIN", "DELIVERY_BUY"),
    OperationKind.Sell ->
      List("SELL", "SELL_CARD", "SELL_MARGIN", "DELIVERY_SELL", "BOND_REPAYMENT_FULL"),
    OperationKind.SecurityIn -> List("INPUT_SECURITIES"),
    OperationKind.SecurityOut -> List("OUTPUT_SECURITIES"),
    OperationKind.Deposit -> List("INPUT", "INPUT_SWIFT", "INPUT_ACQUIRING", "INP_MULTI"),
    OperationKind.Withdrawal -> List("OUTPUT", "OUTPUT_SWIFT", "OUTPUT_ACQUIRING", "OUT_MULTI"),
    OperationKind.Dividend -> List("DIVIDEND", "DIV_EXT"),
    OperationKind.Coupon -> List("COUPON"),
    OperationKind.Interest -> List("OVERNIGHT", "OVER_INCOME"),
    OperationKind.Fee -> List(
      "BROKER_FEE",
      "SERVICE_FEE",
      "MARGIN_FEE",
      "SUCCESS_FEE",
      "TRACK_MFEE",
      "TRACK_PFEE",
      "CASH_FEE",
      "OUT_FEE",
      "ADVICE_FEE",
      "OTHER_FEE",
      "OUT_STAMP_DUTY",
      "OUTPUT_PENALTY",
      "OVER_COM",
      "FUNDING"
    ),
    OperationKind.Tax -> List(
      "TAX",
      "BOND_TAX",
      "DIVIDEND_TAX",
      "BENEFIT_TAX",
      "TAX_PROGRESSIVE",
      "BOND_TAX_PROGRESSIVE",
      "DIVIDEND_TAX_PROGRESSIVE",
      "BENEFIT_TAX_PROGRESSIVE",
      "TAX_CORRECTION",
      "TAX_CORRECTION_PROGRESSIVE",
      "TAX_CORRECTION_COUPON",
      "TAX_REPO",
      "TAX_REPO_PROGRESSIVE",
      "TAX_REPO_HOLD",
      "TAX_REPO_HOLD_PROGRESSIVE",
      "TAX_REPO_REFUND",
      "TAX_REPO_REFUND_PROGRESSIVE"
    ),
    OperationKind.VariationMargin -> List("ACCRUING_VARMARGIN", "WRITING_OFF_VARMARGIN"),
    OperationKind.Other -> List(
      "UNSPECIFIED",
      "BOND_REPAYMENT",
      "DIVIDEND_TRANSFER",
      "TRANS_IIS_BS",
      "TRANS_BS_BS",
      "OVER_PLACEMENT",
      "OPTION_EXPIRATION",
      "FUTURE_EXPIRATION",
      "OTHER",
      "DFA_REDEMPTION",
      "PRIMARY_ORDER"
    )
  )

  private def operation(
    operationType: String = "OPERATION_TYPE_BUY",
    status: String = executed,
    quantity: Int = 0,
    quantityRest: Int = 0,
    price: BigDecimal = 0,
    amount: BigDecimal = 0,
    figi: Option[String] = Some("BBG004730N88"),
    extId: String = "op-1",
    createdAt: ZonedDateTime = ZonedDateTime.ofInstant(occurredAt, ZoneOffset.UTC),
    instrumentType: Option[String] = None
  ): TcsPortfolioOperation =
    AnalyticsFakes
      .operation(accountId, operationType, amount, createdAt, figi, quantity, "RUB", status, price)
      .copy(
        extId = PortfolioOperationExtId(extId),
        quantityRest = quantityRest,
        instrumentType = instrumentType.map(PortfolioInstrumentType(_))
      )

  private val dollarFigi = "BBG0013HGFT4"
  private val translation = TcsOperationTranslation(Map(Figi(dollarFigi) -> Currency("USD")))

  private def translated(op: TcsPortfolioOperation): AccountOperation =
    translation.translate(op) match {
      case List(only) => only
      case other => throw new AssertionError(s"expected one translation, got $other")
    }

  "TcsOperationTranslation" >> {
    "translate" >> {
      "kind" >> {
        "of each operation type of the contract" >> {
          Fragments.foreach(typeNamesByKind.flatMap { case (kind, names) =>
            names.map(kind -> _)
          }) { case (kind, name) =>
            s"is ${kind.value} for OPERATION_TYPE_$name" >> {
              translated(operation(s"OPERATION_TYPE_$name")).kind must_== kind
            }
          }
        }

        "is other for a type the library does not name" >> {
          translated(operation("OPERATION_TYPE_SOME_FUTURE_TYPE")).kind must_== OperationKind.Other
        }

        "covers every operation type of the Tinkoff contract" >> {
          typeNamesByKind.flatMap(_._2).map("OPERATION_TYPE_" + _).toSet must_==
            ContractOperationType.values.map(_.name).toSet
        }
      }

      "state" >> {
        "is executed for an operation Tinkoff reports as executed" >> {
          translated(operation(status = executed)).state must_== OperationState.Executed
        }

        "is canceled for an operation Tinkoff reports as canceled" >> {
          translated(operation(status = "OPERATION_STATE_CANCELED")).state must_==
            OperationState.Canceled
        }

        "is pending for an operation still in progress" >> {
          translated(operation(status = "OPERATION_STATE_PROGRESS")).state must_==
            OperationState.Pending
        }

        "is pending for a state the library does not know" >> {
          translated(operation(status = "OPERATION_STATE_SOME_FUTURE_STATE")).state must_==
            OperationState.Pending
        }
      }

      "quantity" >> {
        "is the executed units of a buy, 6 of 10 ordered with 4 unfilled" >> {
          translated(operation(quantity = 10, quantityRest = 4)).quantity must_== BigDecimal(6)
        }

        "is negative for a sell" >> {
          translated(operation("OPERATION_TYPE_SELL", quantity = 10)).quantity must_==
            BigDecimal(-10)
        }

        "is positive for securities transferred in" >> {
          translated(operation("OPERATION_TYPE_INPUT_SECURITIES", quantity = 3)).quantity must_==
            BigDecimal(3)
        }

        "is negative for securities transferred out" >> {
          translated(operation("OPERATION_TYPE_OUTPUT_SECURITIES", quantity = 3)).quantity must_==
            BigDecimal(-3)
        }

        "is zero for a dividend, whatever units Tinkoff reports with it" >> {
          translated(operation("OPERATION_TYPE_DIVIDEND", quantity = 100)).quantity must_==
            BigDecimal(0)
        }

        "is zero for a variation margin, whatever units Tinkoff reports with it" >> {
          translated(operation("OPERATION_TYPE_ACCRUING_VARMARGIN", quantity = 2)).quantity must_==
            BigDecimal(0)
        }

        "is zero for a futures expiration, whatever units Tinkoff reports with it" >> {
          translated(
            operation(
              "OPERATION_TYPE_FUTURE_EXPIRATION",
              quantity = 2,
              instrumentType = Some("futures")
            )
          ).quantity must_== BigDecimal(0)
        }

        "is zero for a type the library does not name" >> {
          translated(operation("OPERATION_TYPE_SOME_FUTURE_TYPE", quantity = 5)).quantity must_==
            BigDecimal(0)
        }
      }

      "price" >> {
        "is the operation's price when it is not zero" >> {
          translated(operation(price = BigDecimal("100.15"))).price must beSome(
            BigDecimal("100.15")
          )
        }

        "is absent when the operation's price is zero" >> {
          translated(operation(price = BigDecimal("0.000000000"))).price must beNone
        }
      }

      "ref" >> {
        "joins the operation's id and its type with a slash" >> {
          translated(operation("OPERATION_TYPE_BUY", extId = "op-1")).ref must_==
            OperationRef("op-1/OPERATION_TYPE_BUY")
        }

        "differs between two operations of different types under one id" >> {
          val buy = translated(operation("OPERATION_TYPE_BUY", extId = "op-1"))
          val fee = translated(operation("OPERATION_TYPE_BROKER_FEE", extId = "op-1"))

          buy.ref must_!= fee.ref
        }
      }

      "amount" >> {
        "keeps a tax refund positive" >> {
          val refund = translated(operation("OPERATION_TYPE_TAX_REPO_REFUND", amount = 25))

          refund.kind must_== OperationKind.Tax
          refund.amount must_== BigDecimal(25)
        }

        "keeps the payment of a share buy" >> {
          translated(
            operation(
              "OPERATION_TYPE_BUY",
              quantity = 2,
              price = 95000,
              amount = -190000,
              instrumentType = Some("share")
            )
          ).amount must_== BigDecimal(-190000)
        }

        "is zero for securities transferred in, whatever value Tinkoff reports with them" >> {
          translated(
            operation("OPERATION_TYPE_INPUT_SECURITIES", quantity = 3, price = 10, amount = 30)
          ).amount must_== BigDecimal(0)
        }

        "is zero for securities transferred out, whatever value Tinkoff reports with them" >> {
          translated(
            operation("OPERATION_TYPE_OUTPUT_SECURITIES", quantity = 3, price = 10, amount = 30)
          ).amount must_== BigDecimal(0)
        }

        "keeps the payment of a fee charged on a futures contract" >> {
          translated(
            operation("OPERATION_TYPE_BROKER_FEE", amount = -10, instrumentType = Some("futures"))
          ).amount must_== BigDecimal(-10)
        }

        "of a variation margin" >> {
          "is positive when credited" >> {
            translated(operation("OPERATION_TYPE_ACCRUING_VARMARGIN", amount = 1500)).amount must_==
              BigDecimal(1500)
          }

          "is negative when debited" >> {
            translated(
              operation("OPERATION_TYPE_WRITING_OFF_VARMARGIN", amount = -800)
            ).amount must_== BigDecimal(-800)
          }

          "takes its sign from the operation type, whichever sign Tinkoff reports" >> {
            val debitedAsPositive =
              translated(operation("OPERATION_TYPE_WRITING_OFF_VARMARGIN", amount = 800))
            val creditedAsNegative =
              translated(operation("OPERATION_TYPE_ACCRUING_VARMARGIN", amount = -1500))

            debitedAsPositive.amount must_== BigDecimal(-800)
            creditedAsNegative.amount must_== BigDecimal(1500)
          }
        }

        "of a futures trade" >> {
          def futuresTrade(operationType: String) =
            translated(
              operation(
                operationType,
                quantity = 2,
                price = 95000,
                amount = -190000,
                instrumentType = Some("futures")
              )
            )

          "is zero for a buy, whatever payment Tinkoff reports, with its units and price kept" >> {
            val buy = futuresTrade("OPERATION_TYPE_BUY")

            buy.amount must_== BigDecimal(0)
            buy.quantity must_== BigDecimal(2)
            buy.price must beSome(BigDecimal(95000))
          }

          "is zero for a sell, with its units kept" >> {
            val sell = futuresTrade("OPERATION_TYPE_SELL")

            sell.amount must_== BigDecimal(0)
            sell.quantity must_== BigDecimal(-2)
          }
        }

        "of a futures expiration" >> {
          "is zero, whatever payment Tinkoff reports" >> {
            translated(
              operation(
                "OPERATION_TYPE_FUTURE_EXPIRATION",
                amount = 5000,
                instrumentType = Some("futures")
              )
            ).amount must_== BigDecimal(0)
          }
        }
      }

      "instrument" >> {
        "is the operation's FIGI at Tinkoff" >> {
          translated(operation(figi = Some("BBG004730N88"))).instrument must beSome(
            InstrumentKey(Broker.Tinkoff, BrokerInstrumentId("BBG004730N88"))
          )
        }

        "is absent for an operation with no FIGI" >> {
          translated(operation("OPERATION_TYPE_INPUT", figi = None)).instrument must beNone
        }

        "is the contract's FIGI for a variation margin" >> {
          translated(
            operation("OPERATION_TYPE_ACCRUING_VARMARGIN", figi = Some("FUTSBERH7"))
          ).instrument must beSome(InstrumentKey(Broker.Tinkoff, BrokerInstrumentId("FUTSBERH7")))
        }

        "is absent for a variation margin with no FIGI" >> {
          translated(
            operation("OPERATION_TYPE_WRITING_OFF_VARMARGIN", figi = None)
          ).instrument must beNone
        }
      }

      "occurredAt" >> {
        "is the instant the operation is dated, in whatever zone Tinkoff gave it" >> {
          val moscow = ZoneOffset.ofHours(3)
          val inMoscow = ZonedDateTime.ofInstant(occurredAt, moscow)

          translated(operation(createdAt = inMoscow)).occurredAt must_== occurredAt
        }
      }

      "brokerType" >> {
        "is the operation type name as received, a name the library does not know included" >> {
          translated(operation("OPERATION_TYPE_SOME_FUTURE_TYPE")).brokerType must_==
            BrokerOperationType("OPERATION_TYPE_SOME_FUTURE_TYPE")
        }
      }

      "a buy or sale of a currency instrument" >> {
        def trade(
          operationType: String = "OPERATION_TYPE_BUY",
          status: String = executed,
          quantity: Int = 1000,
          quantityRest: Int = 0,
          amount: BigDecimal = BigDecimal("-83402.50"),
          figi: String = dollarFigi
        ): List[AccountOperation] =
          translation.translate(
            operation(
              operationType,
              status,
              quantity,
              quantityRest,
              price = BigDecimal("83.4025"),
              amount = amount,
              figi = Some(figi),
              extId = "op-9",
              instrumentType = Some("currency")
            )
          )

        "is a conversion: rubles out by the payment, dollars in by the units bought" >> {
          trade().map(leg => (leg.ref, leg.kind, leg.amount, leg.currency)) must_== List(
            (
              OperationRef("op-9/OPERATION_TYPE_BUY/RUB"),
              OperationKind.Exchange,
              BigDecimal("-83402.50"),
              Currency("RUB")
            ),
            (
              OperationRef("op-9/OPERATION_TYPE_BUY/USD"),
              OperationKind.Exchange,
              BigDecimal(1000),
              Currency("USD")
            )
          )
        }

        "converts the other way for a sale: dollars out, rubles in" >> {
          trade("OPERATION_TYPE_SELL", quantity = 500, amount = BigDecimal("41700.00"))
            .map(leg => (leg.amount, leg.currency)) must_== List(
            (BigDecimal("41700.00"), Currency("RUB")),
            (BigDecimal(-500), Currency("USD"))
          )
        }

        "converts the units executed, 600 of 1000 ordered with 400 unfilled" >> {
          trade(quantityRest = 400, amount = BigDecimal("-50041.50")).map(_.amount) must_== List(
            BigDecimal("-50041.50"),
            BigDecimal(600)
          )
        }

        "converts on a card purchase as on a buy" >> {
          trade("OPERATION_TYPE_BUY_CARD").map(_.kind) must_==
            List.fill(2)(OperationKind.Exchange)
        }

        "gives both legs the operation's state and no instrument, price or units" >> {
          trade(status = "OPERATION_STATE_CANCELED").map(leg =>
            (leg.state, leg.instrument, leg.price, leg.quantity)
          ) must_== List.fill(2)((OperationState.Canceled, None, None, BigDecimal(0)))
        }

        "is a holding of an instrument whose currency the translation does not know" >> {
          trade(figi = "UNLISTED-CURRENCY").map(leg => (leg.kind, leg.quantity)) must_== List(
            (OperationKind.Buy, BigDecimal(1000))
          )
        }

        "is a holding of an instrument paid for in its own currency" >> {
          val inDollars = operation(quantity = 10, amount = -10, figi = Some(dollarFigi))
            .copy(currency = Currency("USD"))

          translated(inDollars).kind must_== OperationKind.Buy
        }

        "keeps the instrument on a fee charged on the trade" >> {
          translated(
            operation("OPERATION_TYPE_BROKER_FEE", amount = -15, figi = Some(dollarFigi))
          ).instrument must beSome(InstrumentKey(Broker.Tinkoff, BrokerInstrumentId(dollarFigi)))
        }
      }
    }
  }
}
