package st.btu.trading.pillar.storages

import st.btu.trading.pillar.models.domain.{AccountId, AccountOperation, CorrectionEntry}

/** The corrections the owner entered for events a broker did not report, and the operations
  * recorded for them.
  */
trait CorrectionEntryStorage[F[_]] {

  /** Every correction entered for `accountId`, each with its legs, whose instruments are named at
    * the account's broker, in no particular order. Fails on a stored entry that fits no
    * `CorrectionChange`, rather than leave it out, which would remove its recorded operations.
    */
  def entries(accountId: AccountId): F[List[CorrectionEntry]]

  /** Makes the operations recorded for the corrections of `accountId` exactly `operations`: each is
    * stored, replacing a stored operation of the same ref, and a stored operation of the account
    * whose ref starts with `CorrectionEntry.RefPrefix` but is not among them is removed. Operations
    * of any other ref are left as they are.
    */
  def recordTranslations(accountId: AccountId, operations: List[AccountOperation]): F[Unit]
}
