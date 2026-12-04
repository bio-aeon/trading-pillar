package st.btu.trading.pillar.models.domain

import org.specs2.mutable.Specification
import st.btu.trading.pillar.testkit.AnalyticsFakes

import java.time.{ZoneOffset, ZonedDateTime}

class TcsPortfolioOperationSpec extends Specification {

  private val buy = AnalyticsFakes
    .operation(
      AccountId(1),
      "OPERATION_TYPE_BUY",
      BigDecimal(-100),
      ZonedDateTime.of(2026, 3, 2, 9, 30, 0, 0, ZoneOffset.UTC)
    )
    .copy(extId = PortfolioOperationExtId("123"))

  "TcsPortfolioOperation" >> {
    "owns" >> {
      "its own ref" >> {
        buy.owns(OperationRef("123/OPERATION_TYPE_BUY")) must beTrue
      }

      "its ref with a suffix after a slash" >> {
        buy.owns(OperationRef("123/OPERATION_TYPE_BUY/USD")) must beTrue
      }

      "no ref of a type whose name extends its own" >> {
        buy.owns(OperationRef("123/OPERATION_TYPE_BUY_CARD")) must beFalse
      }
    }
  }
}
