package st.btu.trading.pillar.storages

import st.btu.trading.pillar.models.domain.{AccountId, TcsOperationRecord, TcsPortfolioOperation}

import java.time.ZonedDateTime

/** Persisted Tinkoff portfolio operations as received, each recorded together with its translations
  * into [[st.btu.trading.pillar.models.domain.AccountOperation]]s.
  */
trait TcsPortfolioOperationStorage[F[_]] {

  /** `accountId`'s most recently recorded operation, or `None` if there isn't one. */
  def lastOperation(accountId: AccountId): F[Option[TcsPortfolioOperation]]

  /** `accountId`'s operations between `since` and `until`. */
  def operationsByDtRange(
    accountId: AccountId,
    since: ZonedDateTime,
    until: ZonedDateTime
  ): F[Set[TcsPortfolioOperation]]

  /** Stores each record. An operation not stored yet is inserted. One stored already, under the
    * same account, `extId` and `operationType`, keeps its id and has every other field replaced, so
    * a later state of an operation overwrites the earlier one.
    *
    * An operation's translations, one or several, are replaced as a whole: each is stored keyed by
    * its account and `ref`, and the operation's stored translations the record no longer carries,
    * those whose `ref` the operation `owns`, are removed.
    *
    * An operation, its translations and the removal of its stale ones happen in one transaction, so
    * a failure leaves none of them done.
    */
  def record(records: List[TcsOperationRecord]): F[Unit]
}
