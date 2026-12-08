package st.btu.trading.pillar.storages

import st.btu.trading.pillar.models.domain.AccountId
import st.btu.trading.pillar.tax.TransferDisposal

/** Operator-entered proceeds of transfers out that disposed of their units. */
trait TransferDisposalStorage[F[_]] {

  /** Returns the account's disposals, at most one per operation ref, in no particular order. */
  def byAccount(accountId: AccountId): F[List[TransferDisposal]]
}
