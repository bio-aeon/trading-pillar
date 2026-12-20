package st.btu.trading.pillar.services.commands

import cats.MonadThrow
import cats.effect.Clock
import cats.syntax.applicativeError.*
import cats.syntax.flatMap.*
import st.btu.trading.pillar.gateways.TgGateway
import st.btu.trading.pillar.models.domain.{AccountId, Command}
import st.btu.trading.pillar.models.market.Ticker
import st.btu.trading.pillar.models.tg
import st.btu.trading.pillar.tax.*
import tofu.logging.Logging
import tofu.syntax.logging.*

import java.time.{LocalDate, ZoneOffset}
import java.util.Locale

/** Annual tax and FIFO lot handlers with request-local account selection. */
final case class TaxCommandHandlers[F[_]](tax: CommandHandler[F], lots: CommandHandler[F])

object TaxCommandHandlers {
  private val AccountPrefix = "account="
  private val InvalidAccount = "Tax reporting is unavailable for this account."
  private val ReportError = "Tax reporting could not read or calculate the requested figures."
  private val DiagnosisLimit = 3

  /** Builds the tax commands over a default account and transport-specific additional grants.
    * Legacy consumers retain their default account and existing estimate format.
    */
  def create[F[_]: MonadThrow: Clock: Logging](
    gateway: TgGateway[F],
    legacy: TaxService[F],
    reports: Option[AccountTaxService[F]],
    default: AccountId,
    grants: tg.ChatId => Set[AccountId]
  ): TaxCommandHandlers[F] = {
    def allowed(chat: tg.ChatId, id: AccountId): Boolean =
      (id == default || grants(chat)(id)) && reports.fold(id == default)(_.profileFor(id).nonEmpty)

    def reply(chat: tg.ChatId, value: String): F[Unit] = Replies.reply(gateway, chat, value)

    def report[A](chat: tg.ChatId, command: Command, id: AccountId, result: F[A])(
      render: A => String
    ): F[Unit] =
      result.attempt.flatMap {
        case Right(value) => reply(chat, render(value))
        case Left(_: MissingTaxInstrument) =>
          reply(
            chat,
            "Tax reporting is unavailable. A stored instrument classification is missing."
          )
        case Left(_: MissingTaxOperationInstrument) =>
          reply(chat, "Tax reporting is unavailable. A ledger operation is missing its instrument.")
        case Left(failure) =>
          error"Tax reporting command /${command.value} failed for account ${id.value} (${failure.getClass.getName})" >>
            reply(chat, ReportError)
      }

    def withSelection[A](
      chat: tg.ChatId,
      args: List[String],
      usage: String,
      parse: List[String] => Option[A]
    )(run: (AccountId, A) => F[Unit]): F[Unit] =
      select(args, default).flatMap { case (id, rest) =>
        parse(rest).map(id -> _)
      } match {
        case None => reply(chat, s"Usage - $usage")
        case Some((id, _)) if !allowed(chat, id) => reply(chat, InvalidAccount)
        case Some((id, value)) => run(id, value)
      }

    val yearHandler = new CommandHandler[F] {
      def command: Command = Command.Tax
      def usage: String = "/tax [year] [account=ID] - annual tax figures"

      def handle(chat: tg.ChatId, args: List[String]): F[Unit] =
        Clock[F].realTimeInstant.flatMap { cutoff =>
          val currentYear = LocalDate.ofInstant(cutoff, ZoneOffset.UTC).getYear
          withSelection(chat, args, usage, parseYear(currentYear)) { (id, year) =>
            reports match {
              case Some(service) =>
                report(chat, command, id, service.annualReport(id, year, cutoff))(format)
              case None =>
                report(chat, command, id, legacy.annualReport(id, year))(TaxReply.format)
            }
          }
        }
    }

    val lotHandler = new CommandHandler[F] {
      def command: Command = Command.Lots
      def usage: String = "/lots SYM [account=ID] - open FIFO tax lots"

      def handle(chat: tg.ChatId, args: List[String]): F[Unit] =
        withSelection(chat, args, usage, parseTicker) { (id, ticker) =>
          Clock[F].realTimeInstant.flatMap { cutoff =>
            val today = LocalDate.ofInstant(cutoff, ZoneOffset.UTC)
            reports match {
              case None =>
                report(chat, command, id, legacy.openLots(id, ticker)) { lots =>
                  LotsReply.format(ticker, lots, today, Some(legacy.config))
                }
              case Some(service) =>
                val config = service.profileFor(id).collect {
                  case TaxReportProfile.ConfiguredEstimate(policy) => policy
                }
                report(chat, command, id, service.openLots(id, ticker, cutoff)) { lots =>
                  val heading = s"FIFO lots for ${ticker.value}, account ${id.value}"
                  s"$heading\n${LotsReply.format(ticker, lots, today, config)}"
                }
            }
          }
        }
    }
    TaxCommandHandlers(yearHandler, lotHandler)
  }

  private def select(args: List[String], default: AccountId): Option[(AccountId, List[String])] = {
    val (selectors, other) = args.partition(_.startsWith(AccountPrefix))
    selectors match {
      case Nil => Some(default -> other)
      case only :: Nil =>
        val raw = only.stripPrefix(AccountPrefix)
        Option
          .when(raw.nonEmpty && raw.forall(c => c >= '0' && c <= '9'))(raw)
          .flatMap(_.toIntOption)
          .filter(_ > 0)
          .map(id => AccountId(id) -> other)
      case _ => None
    }
  }

  private def parseYear(current: Int)(args: List[String]): Option[Int] = args match {
    case Nil => Some(current)
    case raw :: Nil if raw.matches("[0-9]{4}") =>
      raw.toIntOption.filter(y => y >= 1 && y <= current)
    case _ => None
  }

  private def parseTicker(args: List[String]): Option[Ticker] = args match {
    case raw :: Nil if raw.nonEmpty && !raw.contains('=') =>
      Some(Ticker(raw.toUpperCase(Locale.ROOT)))
    case _ => None
  }

  private def format(report: AccountTaxReport): String = {
    val failed =
      report.fx.flatMap(evidence => evidence.rate.swap.toOption.map(evidence.request -> _))
    val mode = report.profile match {
      case TaxReportProfile.Summary(_) => "Tax summary"
      case TaxReportProfile.ConfiguredEstimate(_) => "Tax estimate"
    }
    val currency = report.profile.currency.value
    val heading = s"$mode ${report.year} ($currency), account ${report.accountId.value}"
    val provisional =
      if (LocalDate.ofInstant(report.cutoff, ZoneOffset.UTC).getYear == report.year)
        " (current year, provisional)"
      else ""
    val lines = Vector.newBuilder[String]
    if (failed.nonEmpty) lines += "Incomplete FX"
    if (report.ledgerIssues.nonEmpty) lines += "Ledger coverage warnings"
    lines += heading
    lines += s"Data cut-off ${report.cutoff}$provisional"
    if (!report.hasActivity) lines += "No retained activity."
    else
      lines ++= TaxFigure.values.iterator.map { figure =>
        val total = report.figures(figure)
        if (total.excluded == 0) s"${figure.label} - ${Replies.scaled(total.amount)}"
        else if (total.included == 0)
          s"${figure.label} unavailable (${total.excluded} excluded)"
        else
          s"${figure.label} converted subtotal - ${Replies.scaled(total.amount)} (${total.excluded} excluded)"
      }
    report.estimate match {
      case TaxEstimate.NoPolicy => lines += "No liability rules configured."
      case TaxEstimate.Withheld if report.hasActivity =>
        lines += "Estimate withheld due to incomplete inputs."
      case TaxEstimate.Withheld => ()
      case TaxEstimate.Available(exempt, taxable, estimated) =>
        exempt.foreach(e => lines += s"Long-term exempt - ${Replies.scaled(e)}")
        lines += s"Taxable gains - ${Replies.scaled(taxable)}"
        lines += s"Estimated tax - ${Replies.scaled(estimated)}"
    }
    if (failed.nonEmpty) {
      lines += s"${failed.size} dated FX requirement(s) unavailable."
      lines ++= failed.iterator.take(DiagnosisLimit).map { case (request, reason) =>
        s"${request.source.value}/$currency on ${request.date} - ${failureText(reason)}"
      }
    }
    val unmatched = report.ledgerIssues.count {
      case TaxLedgerIssue.Unmatched(_, _) => true
      case TaxLedgerIssue.UnpricedIncome(_, _) => false
    }
    val unpriced = report.ledgerIssues.size - unmatched
    if (unmatched > 0) lines += s"$unmatched instrument(s) have outstanding unmatched quantities."
    if (unpriced > 0) lines += s"Unpriced in-kind income omitted ($unpriced entries)."
    lines.result().mkString("\n")
  }

  private def failureText(reason: TaxFxFailure): String = reason match {
    case TaxFxFailure.UnsupportedPair => "unsupported pair"
    case TaxFxFailure.IncompatibleOrigin => "incompatible market data setting"
    case TaxFxFailure.Missing => "missing historical close at the required origin"
    case TaxFxFailure.Stale => "historical close is too old"
    case TaxFxFailure.Invalid => "nonpositive historical close"
    case TaxFxFailure.NoCommonDate => "no common date for the required quotes"
  }
}
