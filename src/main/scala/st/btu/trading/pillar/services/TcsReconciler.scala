package st.btu.trading.pillar.services

import cats.Monad
import cats.effect.{Ref, Sync}
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import cats.syntax.traverse.*
import st.btu.trading.pillar.alerts.SystemAlerts
import st.btu.trading.pillar.analytics.portfolio.Holdings
import st.btu.trading.pillar.models.domain.{AccountId, Broker, BrokerInstrumentId, InstrumentKey}
import st.btu.trading.pillar.models.market.{BrokerInstrument, Ticker}
import st.btu.trading.pillar.models.tcs.{OptionInstrumentType, TcsPositions}
import st.btu.trading.pillar.services.TcsReconciliation.{Difference, Holding}
import st.btu.trading.pillar.services.commands.Replies
import st.btu.trading.pillar.storages.{AccountOperationStorage, BrokerInstrumentStorage}
import tofu.logging.{Logging, Logs}
import tofu.syntax.logging.*

import java.time.{Instant, LocalDate, ZoneOffset}

/** Compares what Tinkoff accounts recorded with what Tinkoff reports they hold, and raises a system
  * alert while they differ. A difference means a gap in what Tinkoff's operations tell: a rename,
  * an exchange of shares or depositary receipts, a merger or a delisting that came with no
  * operation, or an operation Tinkoff has not reported yet.
  *
  * The units of each security and futures contract Tinkoff reports are compared with the position
  * the account's executed operations leave, and the money in each currency with the cash they
  * leave; units and money blocked by open orders count as held. Only the operations that occurred
  * before the instant Tinkoff's figures were read count. A futures contract that has expired by
  * that day, in UTC, is left out of the recorded positions, as its expiration carries no quantity,
  * and so is an option, which Tinkoff reports by an id of its own rather than by FIGI.
  *
  * A difference is raised once two consecutive comparisons of the account find it, so that one an
  * operation in flight causes passes unannounced. What was compared and raised is kept in memory,
  * so after a restart the differences that are still there are raised once more.
  */
final class TcsReconciler[F[_]: Logging] private (
  operations: AccountOperationStorage[F],
  instruments: BrokerInstrumentStorage[F],
  systemAlerts: SystemAlerts[F],
  comparisons: Ref[F, Map[AccountId, TcsReconciler.Comparison]]
)(implicit F: Monad[F]) {
  import TcsReconciler.*

  /** Compares Tinkoff's figures in `reported`, read at `asOf`, with what the operations of
    * `accountId` that occurred before `asOf` leave.
    *
    * The differences that the previous comparison of the account found as well are raised as the
    * system alert `tcs-reconciliation:<account id>`, naming each position by its ticker and FIGI,
    * and each currency, with the amount recorded and the amount Tinkoff reports, and the instant
    * `asOf`. The alert is raised again only when those differences change. Once a comparison finds
    * no difference, `tcs-reconciled:<account id>` follows.
    */
  def reconcile(accountId: AccountId, reported: TcsPositions, asOf: Instant): F[Unit] =
    for {
      history <- AccountHoldings.operationsBefore(operations, accountId, asOf)
      held = Holdings.of(history)
      records <- recordsOf(held.keySet)
      day = LocalDate.ofInstant(asOf, ZoneOffset.UTC)
      positions = held.filterNot { case (instrument, _) =>
        records.get(instrument).exists(notCompared(_, day))
      }
      found = TcsReconciliation.differences(positions, AccountHoldings.cashOf(history), reported)
      previous <- comparisons.get.map(_.getOrElse(accountId, NoComparison))
      confirmed = found.filter(previous.found.contains)
      _ <-
        info"Account ${accountId.value}: ${found.size} holdings differ from Tinkoff's, ${confirmed.size} of them found by the previous comparison too"
      raised <- announce(
        accountId,
        asOf,
        tickersOf(records, reported),
        previous.raised,
        found,
        confirmed
      )
      _ <- comparisons.update(_.updated(accountId, Comparison(found, raised)))
    } yield ()

  private def recordsOf(held: Set[InstrumentKey]): F[Map[InstrumentKey, BrokerInstrument]] =
    held.toList
      .filter(_.broker == Broker.Tinkoff)
      .traverse(instrument => instruments.find(instrument).map(instrument -> _))
      .map(_.collect { case (instrument, Some(record)) => instrument -> record }.toMap)

  // Raising comes before remembering what was raised, so that an alert that fails to go out is
  // tried again at the next comparison.
  private def announce(
    accountId: AccountId,
    asOf: Instant,
    tickers: Map[InstrumentKey, Ticker],
    before: List[Difference],
    found: List[Difference],
    confirmed: List[Difference]
  ): F[List[Difference]] =
    if (found.isEmpty)
      F.whenA(before.nonEmpty)(
        systemAlerts.raise(
          s"$MatchedAlert:${accountId.value}",
          s"Tinkoff holdings match: account ${accountId.value}",
          s"Recorded positions and money of account ${accountId.value} match what Tinkoff " +
            s"reports as of $asOf."
        )
      ).as(List.empty[Difference])
    else if (confirmed.nonEmpty && confirmed != before)
      systemAlerts
        .raise(
          s"$DifferentAlert:${accountId.value}",
          s"Tinkoff holdings differ: account ${accountId.value}",
          differencesText(accountId, asOf, tickers, confirmed)
        )
        .as(confirmed)
    else F.pure(before)
}

object TcsReconciler {

  private val DifferentAlert = "tcs-reconciliation"
  private val MatchedAlert = "tcs-reconciled"

  /** What the last comparison of an account found, and the differences raised since. */
  private[services] final case class Comparison(found: List[Difference], raised: List[Difference])

  private val NoComparison = Comparison(Nil, Nil)

  private def notCompared(record: BrokerInstrument, day: LocalDate): Boolean =
    record.expiredOn(day) || record.instrumentType == OptionInstrumentType

  // Tinkoff's ticker for an instrument it reports, else the ticker of the instrument's record.
  private def tickersOf(
    records: Map[InstrumentKey, BrokerInstrument],
    reported: TcsPositions
  ): Map[InstrumentKey, Ticker] =
    records.view.mapValues(_.ticker).toMap ++ reported.instruments.flatMap(position =>
      position.ticker.map(
        InstrumentKey(Broker.Tinkoff, BrokerInstrumentId(position.figi.value)) -> _
      )
    )

  private def differencesText(
    accountId: AccountId,
    asOf: Instant,
    tickers: Map[InstrumentKey, Ticker],
    differences: List[Difference]
  ): String =
    differences
      .map(difference =>
        s"${nameOf(difference.holding, tickers)}: recorded ${Replies.plain(difference.recorded)}, " +
          s"Tinkoff ${Replies.plain(difference.reported)}"
      )
      .mkString(
        s"Recorded holdings of account ${accountId.value} differ from what Tinkoff reports as of " +
          s"$asOf:\n",
        "\n",
        ""
      )

  private def nameOf(holding: Holding, tickers: Map[InstrumentKey, Ticker]): String =
    holding match {
      case Holding.Position(instrument) =>
        val figi = s"FIGI ${instrument.id.value}"
        tickers.get(instrument).fold(figi)(ticker => s"${ticker.value} ($figi)")
      case Holding.Money(currency) => s"money in ${currency.value}"
    }

  /** Wires a reconciler that reads the recorded positions and cash from `operations`, finds an
    * instrument's record in `instruments`, for its ticker and to tell whether a future has expired,
    * and raises its alerts through `systemAlerts`.
    */
  def create[I[_]: Sync, F[_]: Sync](
    operations: AccountOperationStorage[F],
    instruments: BrokerInstrumentStorage[F],
    systemAlerts: SystemAlerts[F]
  )(implicit logs: Logs[I, F]): I[TcsReconciler[F]] =
    for {
      comparisons <- Ref.in[I, F, Map[AccountId, Comparison]](Map.empty)
      reconciler <- logs
        .forService[TcsReconciler[F]]
        .map(implicit log =>
          new TcsReconciler[F](operations, instruments, systemAlerts, comparisons)
        )
    } yield reconciler
}
