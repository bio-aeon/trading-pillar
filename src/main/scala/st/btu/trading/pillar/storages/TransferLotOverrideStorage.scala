package st.btu.trading.pillar.storages

import st.btu.trading.pillar.models.domain.AccountId
import st.btu.trading.pillar.tax.TransferLotOverride

/** Reads the owner's reviewed acquisition lots, preserving lot entry order. */
trait TransferLotOverrideStorage[F[_]] {

  /** Returns the complete overrides for this account, each with its reviewed member snapshots. */
  def byAccount(accountId: AccountId): F[List[TransferLotOverride]]
}
