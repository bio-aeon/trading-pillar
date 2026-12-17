package st.btu.trading.pillar.models

import cats.Show
import io.circe.{Codec, Decoder, Encoder}
import tofu.logging.Loggable

import java.util.Locale

/** Identifier and code types of the domain models: `X(value)` wraps a value unchecked and `x.value`
  * unwraps it; `Currency(code)` normalises the code instead.
  */
package object domain {

  /** The id of an account: the owner of the watchlists, alert rules, operations and valuations kept
    * for it.
    */
  opaque type AccountId = Int

  object AccountId {
    def apply(value: Int): AccountId = value
    extension (accountId: AccountId) def value: Int = accountId
    implicit val loggable: Loggable[AccountId] = Loggable.intLoggable
  }

  /** The id a storage gives a stored [[TcsPortfolioOperation]]; `0` until the operation is stored.
    */
  opaque type PortfolioOperationId = Long

  object PortfolioOperationId {
    def apply(value: Long): PortfolioOperationId = value
    extension (operationId: PortfolioOperationId) def value: Long = operationId
  }

  /** Tinkoff's own id of a portfolio operation, which with the operation's type identifies it
    * across syncs.
    */
  opaque type PortfolioOperationExtId = String

  object PortfolioOperationExtId {
    def apply(value: String): PortfolioOperationExtId = value
    extension (extId: PortfolioOperationExtId) def value: String = extId
    implicit val show: Show[PortfolioOperationExtId] = Show.catsShowForString
  }

  /** Tinkoff's name for the kind of a portfolio operation, such as `OPERATION_TYPE_BUY`, kept as
    * received; [[OperationType]] decodes it.
    */
  opaque type PortfolioOperationType = String

  object PortfolioOperationType {
    def apply(value: String): PortfolioOperationType = value
    extension (operationType: PortfolioOperationType) def value: String = operationType
    implicit val show: Show[PortfolioOperationType] = Show.catsShowForString
  }

  /** Tinkoff's name for the kind of instrument an operation concerns, such as `share`, kept as
    * received.
    */
  opaque type PortfolioInstrumentType = String

  object PortfolioInstrumentType {
    def apply(value: String): PortfolioInstrumentType = value
    extension (instrumentType: PortfolioInstrumentType) def value: String = instrumentType
  }

  /** Tinkoff's state of a portfolio operation, such as `OPERATION_STATE_EXECUTED`, kept as
    * received; [[OperationStatus]] decodes it.
    */
  opaque type PortfolioOperationStatus = String

  object PortfolioOperationStatus {
    def apply(value: String): PortfolioOperationStatus = value
    extension (status: PortfolioOperationStatus) def value: String = status
  }

  /** A Financial Instrument Global Identifier, the id Tinkoff knows an instrument by, such as
    * `BBG004730N88`.
    */
  opaque type Figi = String

  object Figi {
    def apply(value: String): Figi = value
    extension (figi: Figi) def value: String = figi
  }

  /** A currency code: an ISO 4217 code such as `RUB`, or a minor unit marked by case such as `GBp`,
    * pence.
    *
    * The only constructor, `Currency(code)`, normalises its argument, so two spellings of one
    * currency are equal values and codes compare exactly by construction. Whitespace around the
    * code is trimmed. A code with no upper-case letter is upper-cased, which is how the Tinkoff API
    * spells ISO 4217 codes (`rub`). Any other code is kept as given, because Yahoo marks a minor
    * unit by case: `GBp` is pence and is not folded into `GBP`, pounds. `value` is the normalised
    * code, the form to print and to persist.
    */
  opaque type Currency = String

  object Currency {

    /** The currency written `code`, normalised as described on [[Currency]]. */
    def apply(code: String): Currency = {
      val trimmed = code.trim
      if (trimmed.exists(_.isUpper)) trimmed else trimmed.toUpperCase(Locale.ROOT)
    }

    extension (currency: Currency) def value: String = currency

    /** Allows consumers to compare a currency with its exact normalised string code. */
    implicit val canEqualCode: CanEqual[Currency, String] = CanEqual.derived

    /** Encodes the normalised currency as a string and normalises incoming codes. */
    implicit val codecForCurrency: Codec[Currency] =
      Codec.from(Decoder.decodeString.map(apply), Encoder.encodeString.contramap(_.value))
  }

  /** The version of the Tinkoff API contract a portfolio operation was read with. */
  opaque type ProtocolVersion = String

  object ProtocolVersion {
    def apply(value: String): ProtocolVersion = value
    extension (version: ProtocolVersion) def value: String = version
  }

  /** The broker's own id for an operation, unique within an account: a later state of the same
    * operation carries the same reference, so it replaces the earlier one.
    */
  opaque type OperationRef = String

  object OperationRef {
    def apply(value: String): OperationRef = value
    extension (ref: OperationRef) def value: String = ref
    implicit val show: Show[OperationRef] = Show.catsShowForString
    implicit val loggable: Loggable[OperationRef] = Loggable.stringValue
  }

  /** The broker's own id for an event that several operations belong to, such as the id of a
    * corporate action whose legs are separate operations. The operations of one group are applied
    * together.
    */
  opaque type OperationGroup = String

  object OperationGroup {
    def apply(value: String): OperationGroup = value
    extension (group: OperationGroup) def value: String = group
    implicit val show: Show[OperationGroup] = Show.catsShowForString
    implicit val loggable: Loggable[OperationGroup] = Loggable.stringValue
  }

  /** The id a consumer's storage gives a [[CorrectionEntry]]. */
  opaque type CorrectionEntryId = Long

  object CorrectionEntryId {
    def apply(value: Long): CorrectionEntryId = value
    extension (entryId: CorrectionEntryId) def value: Long = entryId
  }

  /** The id a consumer's storage gives a [[CorrectionLeg]], unique among the legs of every entry.
    */
  opaque type CorrectionLegId = Long

  object CorrectionLegId {
    def apply(value: Long): CorrectionLegId = value
    extension (legId: CorrectionLegId) def value: Long = legId
  }

  /** The id a broker knows an instrument by, such as a FIGI at Tinkoff. */
  opaque type BrokerInstrumentId = String

  object BrokerInstrumentId {
    def apply(value: String): BrokerInstrumentId = value
    extension (instrumentId: BrokerInstrumentId) def value: String = instrumentId
    implicit val show: Show[BrokerInstrumentId] = Show.catsShowForString
    implicit val loggable: Loggable[BrokerInstrumentId] = Loggable.stringValue
  }

  /** A broker's own name for the kind of an operation, such as `OPERATION_TYPE_BUY` at Tinkoff,
    * kept as received for display.
    */
  opaque type BrokerOperationType = String

  object BrokerOperationType {
    def apply(value: String): BrokerOperationType = value
    extension (operationType: BrokerOperationType) def value: String = operationType
    implicit val show: Show[BrokerOperationType] = Show.catsShowForString
    implicit val loggable: Loggable[BrokerOperationType] = Loggable.stringValue
  }
}
