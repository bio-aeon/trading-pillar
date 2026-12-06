package st.btu.trading.pillar.testkit

import cats.effect.{IO, Ref}
import st.btu.trading.pillar.models.domain.{AccountId, AccountOperation, CorrectionEntry}
import st.btu.trading.pillar.storages.CorrectionEntryStorage

object CorrectionFakes {

  trait FakeCorrectionEntryStorage extends CorrectionEntryStorage[IO] {

    /** The operations the last recording left for each account recorded. */
    def recorded: IO[Map[AccountId, List[AccountOperation]]]
  }

  def correctionEntryStorage(entries: List[CorrectionEntry]): IO[FakeCorrectionEntryStorage] =
    storage(entries, unreadable = None)

  /** A storage of `entries` whose reading of the corrections of `accountId` fails. */
  def correctionEntryStorageUnreadableFor(
    accountId: AccountId,
    entries: List[CorrectionEntry]
  ): IO[FakeCorrectionEntryStorage] =
    storage(entries, unreadable = Some(accountId))

  private def storage(
    stored: List[CorrectionEntry],
    unreadable: Option[AccountId]
  ): IO[FakeCorrectionEntryStorage] =
    Ref.of[IO, Map[AccountId, List[AccountOperation]]](Map.empty).map { recordedRef =>
      new FakeCorrectionEntryStorage {
        def entries(accountId: AccountId): IO[List[CorrectionEntry]] =
          if (unreadable.contains(accountId))
            IO.raiseError(new RuntimeException(s"corrections of account ${accountId.value}"))
          else IO.pure(stored.filter(_.accountId == accountId))

        def recordTranslations(accountId: AccountId, operations: List[AccountOperation]): IO[Unit] =
          recordedRef.update(_.updated(accountId, operations))

        def recorded: IO[Map[AccountId, List[AccountOperation]]] = recordedRef.get
      }
    }
}
