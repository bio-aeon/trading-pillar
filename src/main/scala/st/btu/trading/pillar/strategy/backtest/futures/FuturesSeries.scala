package st.btu.trading.pillar.strategy.backtest.futures

import cats.data.NonEmptyVector
import cats.syntax.all.*
import st.btu.trading.pillar.models.domain.{Currency, InstrumentKey}

import java.time.{Duration, Instant, LocalDate, YearMonth}
import java.time.temporal.ChronoUnit

/** Prepares a pinned exchange archive for deterministic futures simulations. */
object FuturesSeries {
  private val QuarterlyMaturityMonths = Set(3, 6, 9, 12)
  private val MonthsPerQuarter = 3
  private val BarField = "bar"
  private val TermsField = "terms"
  private val ClearingField = "clearing"
  private val InterimField = "interim clearing"
  private val MinuteBarDuration = Duration.ofMinutes(1)
  private val Sha256Hex = "[0-9a-fA-F]{64}".r
  private val ReserveField = "reserve"

  private final case class QuoteUnits(
    currency: Currency,
    lot: BigDecimal,
    priceStep: BigDecimal,
    nominalTick: BigDecimal
  )

  private final case class Listing(
    exchangeSymbol: FuturesExchangeSymbol,
    board: FuturesBoard,
    maturity: YearMonth,
    firstTrade: LocalDate,
    lastTrade: LocalDate
  )

  private final case class QuotedOpen(price: BigDecimal, units: QuoteUnits)

  private final case class Quote(
    contract: FuturesContract,
    raw: FuturesRawBar,
    terms: FuturesContractTerms
  ) {
    def units: QuoteUnits = quoteUnits(terms)
    def opening: QuotedOpen = QuotedOpen(raw.open, units)
  }

  private final case class WarmupQuote(raw: FuturesWarmupBar, contract: FuturesWarmupContract) {
    def opening: QuotedOpen = QuotedOpen(raw.open, quoteUnits(contract))
  }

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
    historicalWarmup: Vector[FuturesWarmupBar],
    warmup: Vector[FuturesSignalBar],
    days: Vector[MarketDay]
  )

  private final case class Selection(
    logicalId: String,
    first: Listing,
    switches: Map[LocalDate, Listing],
    cutoff: Option[LocalDate]
  )

  private final case class SignalSeries(
    active: Listing,
    offset: BigDecimal,
    units: Option[QuoteUnits],
    historicalWarmup: Vector[FuturesWarmupBar],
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
      days,
      slice.historicalWarmup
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

  private[futures] def coveredSignalDates(market: FuturesMarket): Vector[LocalDate] =
    market.warmup.toVector.flatMap(_.sessions) ++ market.sessions.iterator.map(_.date).filter {
      date =>
        !date.isBefore(market.coveredFrom) && !date.isAfter(market.coveredTo)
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
        requireInput(s.validTiming, s"Invalid session timing or payment date on ${s.date}")
      }
      _ <- requireInput(
        sessions.zip(sessions.drop(1)).forall { case (a, b) => a.precedes(b) },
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
      _ <- market.warmup.traverse_(validateWarmup(_, market.coveredFrom, contracts))
    } yield new Archive(market, contracts, keys.zip(market.bars).toMap)
  }

  private def validateWarmup(
    warmup: FuturesWarmupHistory,
    coveredFrom: LocalDate,
    contracts: Vector[FuturesContract]
  ): Either[FuturesFailure, Unit] = {
    val calendar = warmup.sessions ++ warmup.closedDates
    val historical = warmup.contracts.map(contract => contract.maturity -> contract).toMap
    val execution = contracts.map(contract => contract.maturity -> listing(contract)).toMap
    val dates = warmup.sessions.toSet
    val keys = warmup.bars.map(bar => (bar.maturity, bar.date))
    for {
      _ <- requireInput(warmup.calendar.trim.nonEmpty, "Warmup calendar scenario must be named")
      _ <- requireInput(
        warmup.sessions.nonEmpty && warmup.sessions == warmup.sessions.sorted &&
          calendar.distinct.size == calendar.size && calendar.max.isBefore(coveredFrom) &&
          ChronoUnit.DAYS.between(calendar.min, coveredFrom) == calendar.size.toLong,
        "Warmup calendar must uniquely cover the dates immediately before the scoring archive"
      )
      _ <- requireInput(historical.size == warmup.contracts.size, "Duplicate warmup maturity")
      _ <- requireInput(keys.distinct.size == keys.size, "Duplicate warmup bar")
      _ <- warmup.contracts.traverse_ { contract =>
        requireInput(
          contract.exchangeSymbol.value.trim.nonEmpty && contract.board.value.trim.nonEmpty &&
            !contract.firstTrade.isAfter(contract.lastTrade) && contract.priceStep > 0 &&
            contract.nominalTick > 0 && contract.lot > 0 && contract.quoteCurrency.value.nonEmpty &&
            execution.get(contract.maturity).forall(_ == listing(contract)),
          s"Invalid or conflicting warmup listing for ${contract.exchangeSymbol.value}"
        )
      }
      _ <- warmup.bars.traverse_ { bar =>
        historical
          .get(bar.maturity)
          .toRight(
            FuturesFailure.Invalid(s"Unknown warmup maturity ${bar.maturity} on ${bar.date}")
          )
          .flatMap { contract =>
            requireInput(
              dates.contains(bar.date) && !bar.date.isBefore(contract.firstTrade) &&
                !bar.date.isAfter(contract.lastTrade) &&
                validOhlcv(bar.open, bar.high, bar.low, bar.close, bar.volume) &&
                pricesAligned(bar.open, bar.high, bar.low, bar.close, contract.priceStep),
              s"Invalid warmup bar for ${contract.exchangeSymbol.value} on ${bar.date}"
            )
          }
      }
    } yield ()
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

  private def listing(contract: FuturesContract): Listing =
    Listing(
      FuturesExchangeSymbol(contract.exchangeSymbol),
      FuturesBoard(contract.board),
      contract.maturity,
      contract.firstTrade,
      contract.lastTrade
    )

  private def listing(contract: FuturesWarmupContract): Listing =
    Listing(
      contract.exchangeSymbol,
      contract.board,
      contract.maturity,
      contract.firstTrade,
      contract.lastTrade
    )

  private def quoteUnits(terms: FuturesContractTerms): QuoteUnits =
    QuoteUnits(terms.quoteCurrency, terms.lot, terms.priceStep, terms.nominalTick)

  private def quoteUnits(contract: FuturesWarmupContract): QuoteUnits =
    QuoteUnits(contract.quoteCurrency, contract.lot, contract.priceStep, contract.nominalTick)

  private def compatible(a: QuoteUnits, b: QuoteUnits): Boolean =
    a.currency == b.currency && a.lot == b.lot && a.priceStep > 0 && b.priceStep > 0 &&
      a.nominalTick > 0 && b.nominalTick > 0 &&
      a.nominalTick.bigDecimal
        .multiply(b.priceStep.bigDecimal)
        .compareTo(b.nominalTick.bigDecimal.multiply(a.priceStep.bigDecimal)) == 0

  private def validOhlcv(
    open: BigDecimal,
    high: BigDecimal,
    low: BigDecimal,
    close: BigDecimal,
    volume: Long
  ): Boolean =
    volume > 0 && low > 0 && high >= open && high >= close &&
      low <= open && low <= close && low <= high

  private def pricesAligned(
    open: BigDecimal,
    high: BigDecimal,
    low: BigDecimal,
    close: BigDecimal,
    priceStep: BigDecimal
  ): Boolean =
    Vector(open, high, low, close).forall(price => price > 0 && price % priceStep == 0)

  private final class Archive(
    market: FuturesMarket,
    contracts: Vector[FuturesContract],
    bars: Map[(InstrumentKey, LocalDate), FuturesRawBar]
  ) {
    private val sessions = market.sessions
    private val sessionByDate = sessions.map(session => session.date -> session).toMap
    private val timeline = market.warmup.fold(sessions.map(_.date)) { history =>
      history.sessions ++ sessions.iterator.map(_.date).dropWhile(_.isBefore(market.coveredFrom))
    }
    private val indices = timeline.zipWithIndex.toMap
    private val executable = contracts.map(contract => contract.maturity -> contract).toMap
    private val historical = market.warmup.toVector
      .flatMap(_.contracts)
      .map(contract => contract.maturity -> contract)
      .toMap
    private val historicalBars = market.warmup.toVector
      .flatMap(_.bars)
      .map(bar => (bar.maturity, bar.date) -> bar)
      .toMap
    private val maturities = (historical.view.mapValues(listing).toMap ++ executable.view
      .mapValues(listing)
      .toMap).values.toVector.sortBy(_.maturity)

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
        anchor <- historyAnchor(coveredSignalDates(market), range, warmupBars)
        selected <- select(selection, scored.last.date)
        series <- buildSeries(
          selected,
          indices(anchor),
          indices(scored.head.date),
          indices(scored.last.date)
        )
      } yield MarketSlice(
        selected.logicalId,
        anchor,
        series.historicalWarmup,
        series.warmup,
        series.days
      )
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
          } yield Selection(contract.exchangeSymbol, listing(contract), Map.empty, cutoff)
        case FuturesSelection.Chain(family, lead) =>
          for {
            _ <- requireInput(
              family == market.family && lead > 0,
              "Invalid futures family or roll lead"
            )
            _ <- requireInput(maturities.nonEmpty, "No contracts in family")
            _ <- validateMaturities()
            listed = maturities.dropWhile(_.lastTrade.isBefore(timeline.head))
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
        case Some(index) if index > 0 => Right(Some(timeline(index - 1)))
        case None
            if sessions
              .exists(s => s.date.isAfter(scoredEnd) && s.date.isBefore(contract.lastTrade)) =>
          Right(None)
        case _ => Left(FuturesFailure.Invalid("Calendar does not cover contract cutoff"))
      }

    private def validateMaturities(): Either[FuturesFailure, Unit] =
      for {
        _ <- maturities.traverse_ { c =>
          requireInput(
            QuarterlyMaturityMonths.contains(c.maturity.getMonthValue),
            s"Non-quarterly maturity ${c.maturity}"
          )
        }
        _ <- maturities.zip(maturities.drop(1)).traverse_ { case (a, b) =>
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
      covered: NonEmptyVector[Listing],
      lead: Int,
      scoredEnd: LocalDate
    ): Either[FuturesFailure, Map[LocalDate, Listing]] = {
      def calendarCovers(contract: Listing): Boolean =
        timeline.iterator.count(date =>
          date.isAfter(scoredEnd) && date.isBefore(contract.lastTrade)
        ) >= lead

      val maturities = covered.toVector
      val last = covered.last
      for {
        transitions <- maturities
          .zip(maturities.drop(1))
          .traverse { case (old, next) =>
            indices.get(old.lastTrade) match {
              case Some(index) =>
                timeline
                  .lift(index - lead)
                  .toRight(
                    FuturesFailure
                      .Invalid(s"Calendar missing roll lookahead for ${old.exchangeSymbol.value}")
                  )
                  .map(date => Some(date -> next))
              case None =>
                requireInput(
                  calendarCovers(old),
                  s"Calendar missing roll lookahead for ${old.exchangeSymbol.value}"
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
        .takeWhile { case (date, _) => !date.isAfter(timeline(anchor)) }
        .lastOption
        .fold(selection.first)(_._2)
      val start = SignalSeries(active, 0, None, Vector.empty, Vector.empty, Vector.empty)
      (anchor to end).toVector.foldM(start) { (series, index) =>
        val date = timeline(index)
        val successor = if (index == anchor) None else selection.switches.get(date)
        val next = successor.getOrElse(series.active)
        if (date.isBefore(market.coveredFrom))
          for {
            outgoing <- successor.traverse(_ => historicalQuote(series.active, date))
            active <- historicalQuote(next, date)
            updated <- advanceSignal(
              series,
              next,
              active.opening,
              outgoing.map(_.opening),
              reason =>
                FuturesFailure.Invalid(s"$date ${next.exchangeSymbol.value} $TermsField - $reason")
            )
            signal = adjustedWarmup(active.raw, updated.offset)
          } yield updated.copy(historicalWarmup = updated.historicalWarmup :+ signal)
        else {
          val session = sessionByDate(date)
          for {
            outgoing <- successor.traverse(_ => quote(series.active, session))
            active <- quote(next, session)
            updated <- advanceSignal(
              series,
              next,
              active.opening,
              outgoing.map(_.opening),
              reason => FuturesFailure.Input(date, active.contract.key, TermsField, reason)
            )
            signal = adjusted(active.raw, updated.offset)
            result <-
              if (index < first) Right(updated.copy(warmup = updated.warmup :+ signal))
              else
                for {
                  current <- clearingLeg(active, session)
                  old <- outgoing.traverse(clearingLeg(_, session))
                  day = MarketDay(
                    session,
                    signal,
                    current,
                    old,
                    selection.cutoff.contains(date),
                    timeline.lift(index - 1).flatMap(sessionByDate.get)
                  )
                } yield updated.copy(days = updated.days :+ day)
          } yield result
        }
      }
    }

    private def advanceSignal(
      series: SignalSeries,
      next: Listing,
      active: QuotedOpen,
      outgoing: Option[QuotedOpen],
      invalid: String => FuturesFailure
    ): Either[FuturesFailure, SignalSeries] =
      for {
        _ <- Either.cond(
          outgoing.forall(old => compatible(old.units, active.units)),
          (),
          invalid("incompatible roll quotation units")
        )
        _ <- Either.cond(
          series.units.forall(previous => compatible(previous, active.units)),
          (),
          invalid("incompatible signal quotation units")
        )
        offset = outgoing.fold(series.offset)(old => series.offset + (old.price - active.price))
      } yield series.copy(active = next, offset = offset, units = Some(active.units))

    private def historicalQuote(
      listing: Listing,
      date: LocalDate
    ): Either[FuturesFailure, WarmupQuote] =
      (historicalBars.get((listing.maturity, date)), historical.get(listing.maturity))
        .mapN(WarmupQuote.apply)
        .toRight(
          FuturesFailure.Invalid(s"$date ${listing.exchangeSymbol.value} warmup bar - missing")
        )

    private def adjustedWarmup(bar: FuturesWarmupBar, offset: BigDecimal): FuturesWarmupBar =
      bar.copy(
        open = bar.open + offset,
        high = bar.high + offset,
        low = bar.low + offset,
        close = bar.close + offset
      )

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

    private def quote(listing: Listing, session: FuturesSession): Either[FuturesFailure, Quote] = {
      val date = session.date
      for {
        contract <- executable
          .get(listing.maturity)
          .toRight(
            FuturesFailure
              .Invalid(s"$date ${listing.exchangeSymbol.value} has no execution listing")
          )
        key = contract.key
        _ <- Either.cond(
          isListed(contract, date),
          (),
          FuturesFailure.Input(date, key, "listing", "contract does not trade on this date")
        )
        bar <- bars.get((key, date)).toRight(FuturesFailure.Input(date, key, BarField, "missing"))
        _ <- Either.cond(
          validOhlcv(bar.open, bar.high, bar.low, bar.close, bar.volume),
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
          pricesAligned(bar.open, bar.high, bar.low, bar.close, terms.priceStep),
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
      validSettlement(clearing.settlement, clearing.rubTickValue, terms)

    private def validSettlement(
      settlement: BigDecimal,
      rubTickValue: BigDecimal,
      terms: FuturesContractTerms
    ): Boolean =
      rubTickValue > 0 && settlement > 0 && settlement % terms.priceStep == 0

    private def clearingLeg(
      quote: Quote,
      session: FuturesSession
    ): Either[FuturesFailure, MarketLeg] = {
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
        _ <- (session.interimAt, clearing.interim) match {
          case (None, None) => Right(())
          case (None, Some(_)) =>
            Left(FuturesFailure.Input(bar.date, bar.contract, InterimField, "not scheduled"))
          case (Some(_), None) =>
            Left(
              FuturesFailure
                .Input(bar.date, bar.contract, InterimField, "missing settlement or fixing")
            )
          case (Some(at), Some(mark)) =>
            val invalid =
              if (!validSettlement(mark.settlement, mark.rubTickValue, quote.terms))
                Some("invalid settlement or tick value")
              else
                mark.origin match {
                  case FuturesSettlementOrigin.Official => None
                  case estimate: FuturesSettlementOrigin.EstimatedMinuteClose =>
                    if (!validInterimEstimate(estimate, session.openAt, at))
                      Some("invalid estimated minute close provenance")
                    else if (mark.settlement < bar.low || mark.settlement > bar.high)
                      Some("estimated minute close is outside the daily price range")
                    else None
                }
            invalid
              .toLeft(())
              .leftMap(FuturesFailure.Input(bar.date, bar.contract, InterimField, _))
        }
      } yield MarketLeg(quote, clearing)
    }

    private def validInterimEstimate(
      estimate: FuturesSettlementOrigin.EstimatedMinuteClose,
      openAt: Instant,
      interimAt: Instant
    ): Boolean = {
      val startAt = estimate.startAt
      estimate.volume > 0 && Sha256Hex.matches(estimate.sourceSha256) &&
      startAt == startAt.truncatedTo(ChronoUnit.MINUTES) &&
      !startAt.isBefore(openAt) &&
      Duration.between(startAt, interimAt).compareTo(MinuteBarDuration) >= 0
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
                quoteUnits(other),
                quote.units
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
