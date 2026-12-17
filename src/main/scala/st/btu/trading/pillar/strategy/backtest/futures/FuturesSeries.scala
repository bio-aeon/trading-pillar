package st.btu.trading.pillar.strategy.backtest.futures

import cats.data.NonEmptyVector
import cats.syntax.all.*
import st.btu.trading.pillar.models.domain.InstrumentKey

import java.time.{LocalDate, YearMonth}

/** Prepares a pinned exchange archive for deterministic futures simulations. */
object FuturesSeries {
  private val QuarterlyMaturityMonths = Set(3, 6, 9, 12)
  private val MonthsPerQuarter = 3
  private val BarField = "bar"
  private val TermsField = "terms"
  private val ClearingField = "clearing"
  private val ReserveField = "reserve"

  private final case class Quote(
    contract: FuturesContract,
    raw: FuturesRawBar,
    terms: FuturesContractTerms
  )

  private final case class MarketLeg(quote: Quote, clearing: FuturesClearingInput)

  private final case class MarketDay(
    session: FuturesSession,
    signal: FuturesSignalBar,
    active: MarketLeg,
    outgoing: Option[MarketLeg],
    atCutoff: Boolean,
    previous: Option[FuturesSession]
  )

  private final case class MarketSlice(
    logicalId: String,
    anchor: LocalDate,
    warmup: Vector[FuturesSignalBar],
    days: Vector[MarketDay]
  )

  private final case class Selection(
    logicalId: String,
    first: FuturesContract,
    switches: Map[LocalDate, FuturesContract],
    cutoff: Option[LocalDate]
  )

  private final case class SignalSeries(
    active: FuturesContract,
    offset: BigDecimal,
    terms: Option[FuturesContractTerms],
    warmup: Vector[FuturesSignalBar],
    days: Vector[MarketDay]
  )

  /** Validates the selected history and prepares its adjusted signal and execution inputs. */
  def prepare(
    market: FuturesMarket,
    selection: FuturesSelection,
    range: FuturesRange,
    profile: FuturesProfile,
    warmupBars: Int
  ): Either[FuturesFailure, FuturesPlan] =
    for {
      _ <- validateRange(market, range, warmupBars)
      _ <- validateProfile(profile)
      archive <- checkedArchive(market)
      slice <- archive.slice(selection, range, warmupBars)
      days <- archive.fund(slice.days, profile)
    } yield new FuturesPlan(
      slice.logicalId,
      range,
      slice.anchor,
      market.calendar,
      profile,
      slice.warmup,
      days
    )

  /** Checks whether a selected archive range is ready to publish without a funding scenario.
    * Already-listed replacements require the prior clearing value at each switch in the slice.
    */
  def validateMarket(
    market: FuturesMarket,
    selection: FuturesSelection,
    range: FuturesRange
  ): Either[FuturesFailure, Unit] =
    for {
      _ <- validateRange(market, range, 1)
      archive <- checkedArchive(market)
      slice <- archive.slice(selection, range, 1)
      _ <- slice.days.traverse_(archive.validateReplacement)
    } yield ()

  private[futures] def historyAnchor(
    coveredDates: Vector[LocalDate],
    range: FuturesRange,
    warmupBars: Int
  ): Either[FuturesFailure, LocalDate] = {
    val available = coveredDates.indexWhere(date => !date.isBefore(range.from)) + 1
    if (warmupBars < 1) Left(FuturesFailure.Invalid("Warmup must be positive"))
    else if (available < warmupBars) Left(FuturesFailure.History(warmupBars, available))
    else {
      val latest = coveredDates(available - warmupBars)
      range.anchor match {
        case None => Right(latest)
        case Some(date) =>
          Either.cond(
            !date.isAfter(latest) && coveredDates.contains(date),
            date,
            FuturesFailure.Invalid("Anchor must be a covered trading session with enough warmup")
          )
      }
    }
  }

  private def validateRange(
    market: FuturesMarket,
    range: FuturesRange,
    warmupBars: Int
  ): Either[FuturesFailure, Unit] =
    for {
      _ <- requireInput(
        !range.from.isAfter(range.to) && !range.from.isBefore(market.coveredFrom) &&
          !range.to.isAfter(market.coveredTo),
        "Scoring range is outside archive coverage"
      )
      _ <- requireInput(market.calendar.trim.nonEmpty, "Calendar scenario must be named")
      _ <- requireInput(warmupBars > 0, "Warmup must be positive")
    } yield ()

  private def validateProfile(profile: FuturesProfile): Either[FuturesFailure, Unit] =
    for {
      _ <- requireInput(
        profile.initialRub > 0 && FuturesMoney.isCash(profile.initialRub) &&
          profile.feeRub >= 0 && FuturesMoney.isCash(profile.feeRub) &&
          profile.contractCap > 0 && profile.slippageTicks >= 0,
        "Invalid execution profile"
      )
      _ <- profile.reserves.groupBy(_.contract).values.toVector.traverse_ { entries =>
        validateIntervals(
          entries.sortBy(_.from.toEpochDay).map(r => (r.from, r.to)),
          "Overlapping or inverted reserves"
        )
      }
    } yield ()

  private def checkedArchive(market: FuturesMarket): Either[FuturesFailure, Archive] = {
    val sessions = market.sessions
    val dates = sessions.map(_.date)
    val contracts = market.contracts.sortBy(_.maturity)
    val keys = market.bars.map(b => (b.contract, b.date))
    for {
      _ <- requireInput(
        dates.distinct.size == dates.size && dates == dates.sorted,
        "Calendar dates must be unique and ordered"
      )
      _ <- sessions.traverse_ { s =>
        requireInput(
          s.openAt.isBefore(s.paymentAt) && s.paymentAt.isBefore(s.decisionAt) &&
            s.dueOn.isAfter(s.date),
          s"Invalid session timing or payment date on ${s.date}"
        )
      }
      _ <- requireInput(
        sessions.zip(sessions.drop(1)).forall { case (a, b) => a.decisionAt.isBefore(b.openAt) },
        "Trading sessions overlap"
      )
      _ <- requireInput(
        contracts.map(_.key).distinct.size == contracts.size &&
          contracts.map(_.maturity).distinct.size == contracts.size,
        "Duplicate contract key or maturity"
      )
      _ <- requireInput(keys.distinct.size == keys.size, "Duplicate contract bar")
      _ <- contracts.traverse_ { contract =>
        for {
          _ <- requireInput(
            !contract.firstTrade.isAfter(contract.lastTrade) &&
              !contract.finalPayment.isBefore(contract.lastTrade) &&
              contract.exchangeSymbol.trim.nonEmpty && contract.board.trim.nonEmpty,
            "Invalid contract listing"
          )
          _ <- validateIntervals(
            contract.terms.sortBy(_.from.toEpochDay).map(t => (t.from, t.to)),
            s"Overlapping or inverted terms for ${contract.exchangeSymbol}"
          )
        } yield ()
      }
    } yield new Archive(market, contracts, dates.zipWithIndex.toMap, keys.zip(market.bars).toMap)
  }

  private def validateIntervals(
    spans: Vector[(LocalDate, LocalDate)],
    reason: String
  ): Either[FuturesFailure, Unit] =
    requireInput(
      spans.forall { case (from, to) => !from.isAfter(to) } &&
        spans.zip(spans.drop(1)).forall { case ((_, previousEnd), (nextStart, _)) =>
          previousEnd.isBefore(nextStart)
        },
      reason
    )

  private def requireInput(test: Boolean, reason: => String): Either[FuturesFailure, Unit] =
    Either.cond(test, (), FuturesFailure.Invalid(reason))

  private def isListed(contract: FuturesContract, date: LocalDate): Boolean =
    !date.isBefore(contract.firstTrade) && !date.isAfter(contract.lastTrade)

  private def compatible(a: FuturesContractTerms, b: FuturesContractTerms): Boolean =
    a.quoteCurrency == b.quoteCurrency && a.lot == b.lot && a.priceStep > 0 && b.priceStep > 0 &&
      a.nominalTick > 0 && b.nominalTick > 0 &&
      a.nominalTick.bigDecimal
        .multiply(b.priceStep.bigDecimal)
        .compareTo(b.nominalTick.bigDecimal.multiply(a.priceStep.bigDecimal)) == 0

  private final class Archive(
    market: FuturesMarket,
    contracts: Vector[FuturesContract],
    indices: Map[LocalDate, Int],
    bars: Map[(InstrumentKey, LocalDate), FuturesRawBar]
  ) {
    private val sessions = market.sessions

    def slice(
      selection: FuturesSelection,
      range: FuturesRange,
      warmupBars: Int
    ): Either[FuturesFailure, MarketSlice] = {
      val covered = sessions.filter(s =>
        !s.date.isBefore(market.coveredFrom) && !s.date.isAfter(market.coveredTo)
      )
      val scoring = covered.filter(s => !s.date.isBefore(range.from) && !s.date.isAfter(range.to))
      for {
        scored <- NonEmptyVector
          .fromVector(scoring)
          .toRight(FuturesFailure.Invalid("Scoring range has no trading sessions"))
        _ <- requireInput(
          scored.forall(s => indices.contains(s.dueOn)),
          "Calendar does not cover a scored session's payment date"
        )
        anchor <- historyAnchor(covered.map(_.date), range, warmupBars)
        selected <- select(selection, scored.last.date)
        series <- buildSeries(
          selected,
          indices(anchor),
          indices(scored.head.date),
          indices(scored.last.date)
        )
      } yield MarketSlice(selected.logicalId, anchor, series.warmup, series.days)
    }

    private def select(
      selection: FuturesSelection,
      scoredEnd: LocalDate
    ): Either[FuturesFailure, Selection] =
      selection match {
        case FuturesSelection.Contract(key) =>
          for {
            contract <- contracts
              .find(_.key == key)
              .toRight(FuturesFailure.Invalid("Unknown contract"))
            cutoff <- contractCutoff(contract, scoredEnd)
            _ <- requireInput(
              cutoff.forall(date => !scoredEnd.isAfter(date)),
              "Scoring range extends past contract cutoff"
            )
          } yield Selection(contract.exchangeSymbol, contract, Map.empty, cutoff)
        case FuturesSelection.Chain(family, lead) =>
          for {
            _ <- requireInput(
              family == market.family && lead > 0,
              "Invalid futures family or roll lead"
            )
            _ <- requireInput(contracts.nonEmpty, "No contracts in family")
            _ <- validateChainTerms()
            listed = contracts.dropWhile(_.lastTrade.isBefore(sessions.head.date))
            _ <- requireInput(listed.nonEmpty, "No listed maturity in calendar")
            covered <- NonEmptyVector
              .fromVector(listed.dropWhile(c => indices.get(c.lastTrade).exists(_ < lead)))
              .toRight(FuturesFailure.Invalid("No successor for required roll before the calendar"))
            switches <- chainSwitches(covered, lead, scoredEnd)
          } yield Selection(family.value, covered.head, switches, None)
      }

    private def contractCutoff(
      contract: FuturesContract,
      scoredEnd: LocalDate
    ): Either[FuturesFailure, Option[LocalDate]] =
      indices.get(contract.lastTrade) match {
        case Some(index) if index > 0 => Right(Some(sessions(index - 1).date))
        case None
            if sessions
              .exists(s => s.date.isAfter(scoredEnd) && s.date.isBefore(contract.lastTrade)) =>
          Right(None)
        case _ => Left(FuturesFailure.Invalid("Calendar does not cover contract cutoff"))
      }

    private def validateChainTerms(): Either[FuturesFailure, Unit] =
      for {
        _ <- contracts.traverse_ { c =>
          requireInput(
            QuarterlyMaturityMonths.contains(c.maturity.getMonthValue),
            s"Non-quarterly maturity ${c.maturity}"
          )
        }
        _ <- contracts.zip(contracts.drop(1)).traverse_ { case (a, b) =>
          for {
            _ <- requireInput(
              a.lastTrade.isBefore(b.lastTrade),
              "Contract last trading dates must increase"
            )
            _ <- missingQuarter(a.maturity, b.maturity)
              .toLeft(())
              .leftMap(quarter => FuturesFailure.Invalid(s"Missing maturity $quarter"))
          } yield ()
        }
      } yield ()

    private def missingQuarter(from: YearMonth, to: YearMonth): Option[YearMonth] =
      Iterator
        .iterate(from.plusMonths(MonthsPerQuarter))(_.plusMonths(MonthsPerQuarter))
        .takeWhile(_.isBefore(to))
        .find(quarter => !market.unlistedQuarters.contains(quarter))

    private def chainSwitches(
      covered: NonEmptyVector[FuturesContract],
      lead: Int,
      scoredEnd: LocalDate
    ): Either[FuturesFailure, Map[LocalDate, FuturesContract]] = {
      def calendarCovers(contract: FuturesContract): Boolean =
        sessions.iterator.count(s =>
          s.date.isAfter(scoredEnd) && s.date.isBefore(contract.lastTrade)
        ) >= lead

      val maturities = covered.toVector
      val last = covered.last
      for {
        transitions <- maturities
          .zip(maturities.drop(1))
          .traverse { case (old, next) =>
            indices.get(old.lastTrade) match {
              case Some(index) =>
                sessions
                  .lift(index - lead)
                  .toRight(
                    FuturesFailure
                      .Invalid(s"Calendar missing roll lookahead for ${old.exchangeSymbol}")
                  )
                  .map(session => Some(session.date -> next))
              case None =>
                requireInput(
                  calendarCovers(old),
                  s"Calendar missing roll lookahead for ${old.exchangeSymbol}"
                )
                  .as(None)
            }
          }
          .map(_.flatten)
        _ <- requireInput(
          transitions.map(_._1).distinct.size == transitions.size,
          "Roll dates overlap"
        )
        _ <- indices.get(last.lastTrade) match {
          case Some(index) =>
            requireInput(index - lead > indices(scoredEnd), "No successor for required roll")
          case None =>
            for {
              _ <- requireInput(
                last.lastTrade.isAfter(scoredEnd),
                s"Calendar missing ${last.lastTrade}"
              )
              _ <- requireInput(calendarCovers(last), "Calendar does not cover roll lookahead")
            } yield ()
        }
      } yield transitions.toMap
    }

    private def buildSeries(
      selection: Selection,
      anchor: Int,
      first: Int,
      end: Int
    ): Either[FuturesFailure, SignalSeries] = {
      val active = selection.switches.toVector
        .sortBy(_._1.toEpochDay)
        .takeWhile { case (date, _) => !date.isAfter(sessions(anchor).date) }
        .lastOption
        .fold(selection.first)(_._2)
      val start = SignalSeries(active, 0, None, Vector.empty, Vector.empty)
      (anchor to end).toVector.foldM(start) { (series, index) =>
        val session = sessions(index)
        val date = session.date
        val successor = if (index == anchor) None else selection.switches.get(date)
        val next = successor.getOrElse(series.active)
        for {
          outgoing <- successor.traverse(_ => quote(series.active, session))
          active <- quote(next, session)
          _ <- Either.cond(
            outgoing.forall(old => compatible(old.terms, active.terms)),
            (),
            FuturesFailure.Input(date, next.key, TermsField, "incompatible roll quotation units")
          )
          _ <- Either.cond(
            series.terms.forall(previous => compatible(previous, active.terms)),
            (),
            FuturesFailure.Input(date, next.key, TermsField, "incompatible signal quotation units")
          )
          offset = outgoing.fold(series.offset)(old =>
            series.offset + (old.raw.open - active.raw.open)
          )
          signal = adjusted(active.raw, offset)
          updated = series.copy(active = next, offset = offset, terms = Some(active.terms))
          result <-
            if (index < first) Right(updated.copy(warmup = updated.warmup :+ signal))
            else
              for {
                current <- clearingLeg(active)
                old <- outgoing.traverse(clearingLeg)
                day = MarketDay(
                  session,
                  signal,
                  current,
                  old,
                  selection.cutoff.contains(date),
                  sessions.lift(index - 1)
                )
              } yield updated.copy(days = updated.days :+ day)
        } yield result
      }
    }

    private def adjusted(bar: FuturesRawBar, offset: BigDecimal): FuturesSignalBar =
      FuturesSignalBar(
        bar.date,
        bar.contract,
        bar.open + offset,
        bar.high + offset,
        bar.low + offset,
        bar.close + offset,
        bar.volume,
        offset
      )

    private def quote(
      contract: FuturesContract,
      session: FuturesSession
    ): Either[FuturesFailure, Quote] = {
      val date = session.date
      val key = contract.key
      for {
        _ <- Either.cond(
          isListed(contract, date),
          (),
          FuturesFailure.Input(date, key, "listing", "contract does not trade on this date")
        )
        bar <- bars.get((key, date)).toRight(FuturesFailure.Input(date, key, BarField, "missing"))
        _ <- Either.cond(
          bar.volume > 0 && bar.low > 0 && bar.high >= bar.open && bar.high >= bar.close &&
            bar.low <= bar.open && bar.low <= bar.close && bar.low <= bar.high,
          (),
          FuturesFailure.Input(date, key, BarField, "invalid OHLCV")
        )
        terms <- termsAt(contract, date)
          .toRight(FuturesFailure.Input(date, key, TermsField, "missing or overlapping"))
        _ <- Either.cond(
          validTerms(terms, session),
          (),
          FuturesFailure.Input(date, key, TermsField, "invalid or not known at open")
        )
        _ <- Either.cond(
          Vector(bar.open, bar.high, bar.low, bar.close).forall(p =>
            p > 0 && p % terms.priceStep == 0
          ),
          (),
          FuturesFailure.Input(
            date,
            key,
            BarField,
            "prices must be positive and aligned to the price step"
          )
        )
      } yield Quote(contract, bar, terms)
    }

    private def termsAt(contract: FuturesContract, date: LocalDate): Option[FuturesContractTerms] =
      contract.terms.find(t => !date.isBefore(t.from) && !date.isAfter(t.to))

    private def validTerms(terms: FuturesContractTerms, session: FuturesSession): Boolean =
      !terms.knownAt.isAfter(session.openAt) && terms.priceStep > 0 &&
        terms.nominalTick > 0 && terms.lot > 0 && terms.quoteCurrency.value.nonEmpty

    private def validClearing(
      clearing: FuturesClearingInput,
      terms: FuturesContractTerms
    ): Boolean =
      clearing.rubTickValue > 0 && clearing.settlement > 0 &&
        clearing.settlement % terms.priceStep == 0

    private def clearingLeg(quote: Quote): Either[FuturesFailure, MarketLeg] = {
      val bar = quote.raw
      for {
        clearing <- bar.clearing.toRight(
          FuturesFailure.Input(bar.date, bar.contract, ClearingField, "missing")
        )
        _ <- Either.cond(
          validClearing(clearing, quote.terms),
          (),
          FuturesFailure.Input(
            bar.date,
            bar.contract,
            ClearingField,
            "invalid settlement or tick value"
          )
        )
      } yield MarketLeg(quote, clearing)
    }

    private def observed(
      contract: FuturesContract,
      session: FuturesSession
    ): Option[(FuturesContractTerms, FuturesClearingInput)] =
      if (!isListed(contract, session.date)) None
      else
        for {
          terms <- termsAt(contract, session.date).filter(validTerms(_, session))
          bar <- bars.get((contract.key, session.date))
          clearing <- bar.clearing.filter(validClearing(_, terms))
        } yield (terms, clearing)

    private def priorContractPoint(
      contract: FuturesContract,
      prior: Option[FuturesSession]
    ): Option[BigDecimal] =
      prior.flatMap(observed(contract, _)).map { case (terms, fixing) =>
        FuturesMoney.point(fixing.rubTickValue, terms.priceStep)
      }

    private def compatiblePoint(quote: Quote, prior: FuturesSession): Option[BigDecimal] = {
      val terms = quote.terms
      val ticks = contracts
        .flatMap(observed(_, prior))
        .collect {
          case (other, fixing)
              if compatible(
                other,
                terms
              ) && other.nominalTick == terms.nominalTick && other.rule == terms.rule =>
            fixing.rubTickValue
        }
        .distinct
      ticks match {
        case Vector(tick) => Some(FuturesMoney.point(tick, terms.priceStep))
        case _ => None
      }
    }

    def validateReplacement(day: MarketDay): Either[FuturesFailure, Unit] = {
      val contract = day.active.quote.contract
      val date = day.session.date
      Either.cond(
        day.outgoing.isEmpty || !contract.firstTrade.isBefore(date) ||
          priorContractPoint(contract, day.previous).nonEmpty,
        (),
        FuturesFailure.Input(
          date,
          contract.key,
          RiskPointValueField,
          "missing prior clearing for replacement"
        )
      )
    }

    def fund(
      days: Vector[MarketDay],
      profile: FuturesProfile
    ): Either[FuturesFailure, Vector[FuturesTradingDay]] = {
      val reserves = profile.reserves.groupBy(_.contract)
      val fee = FuturesMoney.kopecks(profile.feeRub)
      def fundLeg(day: MarketDay, leg: MarketLeg): Either[FuturesFailure, FuturesLeg] = {
        val quote = leg.quote
        val key = quote.contract.key
        val date = day.session.date
        for {
          reserve <- reserves
            .getOrElse(key, Vector.empty)
            .find(r => !date.isBefore(r.from) && !date.isAfter(r.to))
            .toRight(FuturesFailure.Input(date, key, ReserveField, "missing or overlapping"))
          _ <- Either.cond(
            !reserve.knownAt.isAfter(day.session.openAt) && reserve.rub > 0 && FuturesMoney.isCash(
              reserve.rub
            ),
            (),
            FuturesFailure.Input(date, key, ReserveField, "invalid or not known at open")
          )
          previous = priorContractPoint(quote.contract, day.previous).orElse {
            profile.allowPriorFixingForNewListing match {
              case FuturesOpeningRisk.AllowCompatiblePriorFixing
                  if date.equals(quote.contract.firstTrade) =>
                day.previous.flatMap(compatiblePoint(quote, _))
              case FuturesOpeningRisk.AllowCompatiblePriorFixing |
                  FuturesOpeningRisk.RequireContractClearing =>
                None
            }
          }
        } yield FuturesLeg(quote.raw, quote.terms, leg.clearing, previous, reserve.rub)
      }

      days.traverse { day =>
        for {
          active <- fundLeg(day, day.active)
          outgoing <- day.outgoing.traverse(fundLeg(day, _))
        } yield FuturesTradingDay(
          day.session,
          day.signal,
          active,
          outgoing,
          day.atCutoff,
          fee,
          profile.slippageTicks
        )
      }
    }
  }
}
