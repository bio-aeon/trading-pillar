package st.btu.trading.pillar.strategy.backtest.futures

import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.{Broker, BrokerInstrumentId, InstrumentKey}
import st.btu.trading.pillar.models.market.Ticker
import st.btu.trading.pillar.strategy.StrategyId

import java.time.{Instant, LocalDate, YearMonth}

class FuturesSeriesSpec extends Specification {
  private val Start = LocalDate.of(2024, 1, 1)
  private val Published = Instant.parse("2023-12-01T00:00:00Z")
  private val Family = FuturesFamily("example")
  private val First = InstrumentKey(Broker.Tinkoff, BrokerInstrumentId("first"))
  private val Next = InstrumentKey(Broker.Tinkoff, BrokerInstrumentId("next"))
  private val Terms =
    FuturesContractTerms(Start, Start.plusDays(20), Published, 1, 1, "USD", 1, "rule")
  private val Sessions = (0 to 8).toVector.map { i =>
    val date = Start.plusDays(i.toLong)
    FuturesTestSessions.session(date, date.plusDays(1))
  }
  private def contract(key: InstrumentKey, month: Int, last: LocalDate): FuturesContract =
    FuturesContract(
      key,
      Ticker(s"C$month"),
      s"C$month",
      "board",
      YearMonth.of(2024, month),
      Start,
      last,
      last.plusDays(1),
      Vector(Terms)
    )

  private val Contracts =
    Vector(contract(First, 6, Start.plusDays(5)), contract(Next, 9, Start.plusDays(20)))
  private val Bars = (0 to 8).toVector.flatMap { i =>
    Vector(First -> BigDecimal(100 + i), Next -> BigDecimal(110 + i)).map { case (key, price) =>
      FuturesRawBar(
        key,
        Start.plusDays(i.toLong),
        price,
        price,
        price,
        price,
        1,
        Some(FuturesClearingInput(price, 1))
      )
    }
  }
  private val Market =
    FuturesMarket(Family, Start, Start.plusDays(8), "scenario", Sessions, Contracts, Bars)
  private val Profile = FuturesProfile(
    "test",
    10000,
    5,
    1,
    0,
    Vector(First, Next).map(key => FuturesReserve(key, Start, Start.plusDays(20), Published, 100))
  )
  private val Range = FuturesRange(Start.plusDays(1), Start.plusDays(4), Some(Start))

  "FuturesSeries" >> {
    "market validation" >> {
      "rejects a published chain whose replacement lacks its preceding clearing" >> {
        val missing = Market.copy(bars =
          Bars.filterNot(bar => bar.contract == Next && bar.date == Start.plusDays(2))
        )
        FuturesSeries.validateMarket(missing, FuturesSelection.Chain(Family, 2), Range) must
          beLeft[FuturesFailure].like { case FuturesFailure.Input(date, key, field, _) =>
            (date, key, field) must_== ((Start.plusDays(3), Next, "risk point value"))
          }
      }

      "starts on the replacement when the scheduled switch predates the calendar" >> {
        val start = Start.plusDays(4)
        val archive = Market.copy(coveredFrom = start, sessions = Sessions.drop(4))
        val prepared = FuturesSeries.prepare(
          archive,
          FuturesSelection.Chain(Family, 2),
          FuturesRange(start, start),
          Profile,
          1
        )
        prepared must beRight[FuturesPlan].like { case plan =>
          (
            plan.days.head.signal.contract,
            plan.days.head.signal.offset,
            plan.days.head.outgoing
          ) must_==
            ((Next, BigDecimal(0), None))
        }
      }

      "accepts complete market history without a funding profile" >> {
        FuturesSeries.validateMarket(Market, FuturesSelection.Chain(Family, 2), Range) must
          beRight[Unit]
      }

      "rejects a missing settlement on a scored transition leg" >> {
        val bars = Bars.map { bar =>
          if (bar.contract == First && bar.date == Start.plusDays(3)) bar.copy(clearing = None)
          else bar
        }
        FuturesSeries.validateMarket(
          Market.copy(bars = bars),
          FuturesSelection.Chain(Family, 2),
          Range
        ) must
          beLeft[FuturesFailure]
      }
    }

    "interim clearing" >> {
      import FuturesTestSessions.Minute
      val switch = Start.plusDays(3)
      val selection = FuturesSelection.Chain(Family, 2)
      val sessions = Sessions.map { s =>
        if (s.date != switch) s
        else s.copy(dueOn = switch, interimAt = Some(s.openAt.plus(Minute).plus(Minute)))
      }
      val marks = Bars.map { bar =>
        if (bar.date != switch) bar
        else
          bar.copy(clearing =
            bar.clearing.map(_.copy(interim = Some(FuturesInterimClearing(103, 2))))
          )
      }
      val archive = Market.copy(sessions = sessions, bars = marks)

      val rollSession = sessions.find(_.date == switch).get
      val open = rollSession.openAt
      val cutoff = rollSession.interimAt.get
      val estimate = FuturesTestSessions.minuteAt(cutoff.minus(Minute))

      def validateMark(
        key: InstrumentKey,
        settlement: BigDecimal,
        origin: FuturesSettlementOrigin
      ): Either[FuturesFailure, Unit] = {
        val updated = marks.map { bar =>
          if (bar.date == switch && bar.contract == key)
            bar.copy(clearing =
              bar.clearing.map(
                _.copy(interim = Some(FuturesInterimClearing(settlement, 2, origin)))
              )
            )
          else bar
        }
        FuturesSeries.validateMarket(archive.copy(bars = updated), selection, Range)
      }

      "accepts a complete minute at the inclusive daily price bounds" >> {
        validateMark(First, 103, estimate) must beRight[Unit]
      }

      "accepts an official settlement outside the daily price range" >> {
        validateMark(First, 102, FuturesSettlementOrigin.Official) must beRight[Unit]
      }

      "invalid estimates" >> {
        def rejectOrigin(origin: FuturesSettlementOrigin) =
          validateMark(First, 103, origin) must beLeft[FuturesFailure].like {
            case FuturesFailure.Input(date, key, field, reason) =>
              (date, key, field, reason) must_==
                ((switch, First, "interim clearing", "invalid estimated minute close provenance"))
          }

        "rejects a minute ending after interim clearing" >> {
          rejectOrigin(estimate.copy(startAt = cutoff))
        }

        "rejects a minute beginning before the session" >> {
          rejectOrigin(estimate.copy(startAt = open.minus(Minute)))
        }

        "rejects a start off the minute boundary" >> {
          rejectOrigin(estimate.copy(startAt = open.plusNanos(1)))
        }

        "rejects zero volume" >> {
          rejectOrigin(estimate.copy(volume = 0))
        }

        "rejects an invalid source digest" >> {
          rejectOrigin(estimate.copy(sourceSha256 = "invalid"))
        }

        "rejects a close below the outgoing leg's daily low" >> {
          validateMark(First, 102, estimate) must beLeft[FuturesFailure].like {
            case FuturesFailure.Input(date, key, field, reason) =>
              (date, key, field, reason) must_==
                ((
                  switch,
                  First,
                  "interim clearing",
                  "estimated minute close is outside the daily price range"
                ))
          }
        }

        "rejects a close above the incoming leg's daily high" >> {
          validateMark(Next, 114, estimate) must beLeft[FuturesFailure].like {
            case FuturesFailure.Input(date, key, field, reason) =>
              (date, key, field, reason) must_==
                ((
                  switch,
                  Next,
                  "interim clearing",
                  "estimated minute close is outside the daily price range"
                ))
          }
        }
      }

      "carries the main fixing into the next opening after a two-clearing roll" >> {
        FuturesSeries.prepare(archive, selection, Range, Profile, 1) must
          beRight[FuturesPlan].like { case plan =>
            plan.days.last.active.previousPointValue must beSome(BigDecimal(1))
          }
      }

      "invalid clearing inputs" >> {
        "requires the interim mark on the outgoing leg" >> {
          val missing = archive.copy(bars = marks.map { bar =>
            if (bar.date == switch && bar.contract == First)
              bar.copy(clearing = Some(FuturesClearingInput(103, 1)))
            else bar
          })
          FuturesSeries.validateMarket(missing, selection, Range) must
            beLeft[FuturesFailure].like { case FuturesFailure.Input(date, key, field, _) =>
              (date, key, field) must_== ((switch, First, "interim clearing"))
            }
        }

        "rejects a second mark on a single-clearing session" >> {
          FuturesSeries.validateMarket(archive.copy(sessions = Sessions), selection, Range) must
            beLeft[FuturesFailure].like { case FuturesFailure.Input(date, _, field, _) =>
              (date, field) must_== ((switch, "interim clearing"))
            }
        }

        "rejects an interim fixing after the main cash session" >> {
          val inverted = sessions.map { s =>
            if (s.date == switch) s.copy(interimAt = Some(s.paymentAt.plusSeconds(1))) else s
          }
          FuturesSeries.validateMarket(archive.copy(sessions = inverted), selection, Range) must
            beLeft[FuturesFailure].like { case FuturesFailure.Invalid(reason) =>
              reason must contain(switch.toString)
            }
        }
      }
    }

    "warmup validation" >> {
      val warmupRange = FuturesRange(Start.plusDays(4), Start.plusDays(4), Some(Start))
      val warmupBars = Bars.map { bar =>
        if (bar.date.isBefore(warmupRange.from)) bar.copy(clearing = None) else bar
      }

      "requires neither clearing nor reserves before scoring" >> {
        val scoredReserves = Profile.reserves.map(_.copy(from = warmupRange.from))
        FuturesSeries.prepare(
          Market.copy(bars = warmupBars),
          FuturesSelection.Chain(Family, 2),
          warmupRange,
          Profile.copy(reserves = scoredReserves),
          5
        ) must beRight[FuturesPlan]
      }

      "invalid signal inputs" >> {
        "rejects terms unavailable at the warmup opening" >> {
          val first = Contracts.head.copy(terms = Vector(Terms.copy(knownAt = Sessions(1).openAt)))
          val result = FuturesSeries.prepare(
            Market.copy(contracts = Vector(first, Contracts(1))),
            FuturesSelection.Chain(Family, 2),
            warmupRange,
            Profile,
            5
          )
          result must beLeft[FuturesFailure].like { case failure =>
            failure must_== FuturesFailure.Input(
              Start,
              First,
              "terms",
              "invalid or not known at open"
            )
          }
        }

        "rejects an off-tick outgoing opening during a warmup switch" >> {
          val bars = warmupBars.map { bar =>
            if (bar.contract == First && bar.date == Start.plusDays(3)) {
              val price = BigDecimal("103.5")
              bar.copy(open = price, high = price, low = price, close = price)
            } else bar
          }
          FuturesSeries.prepare(
            Market.copy(bars = bars),
            FuturesSelection.Chain(Family, 2),
            warmupRange,
            Profile,
            5
          ) must beLeft[FuturesFailure].like { case failure =>
            failure must_== FuturesFailure.Input(
              Start.plusDays(3),
              First,
              "bar",
              "prices must be positive and aligned to the price step"
            )
          }
        }

        "rejects an off-tick incoming opening during a warmup switch" >> {
          val bars = warmupBars.map { bar =>
            if (bar.contract == Next && bar.date == Start.plusDays(3)) {
              val price = BigDecimal("113.5")
              bar.copy(open = price, high = price, low = price, close = price)
            } else bar
          }
          FuturesSeries.prepare(
            Market.copy(bars = bars),
            FuturesSelection.Chain(Family, 2),
            warmupRange,
            Profile,
            5
          ) must beLeft[FuturesFailure].like { case failure =>
            failure must_== FuturesFailure.Input(
              Start.plusDays(3),
              Next,
              "bar",
              "prices must be positive and aligned to the price step"
            )
          }
        }

        "rejects a change in quotation units within one contract" >> {
          val first = Contracts.head.copy(terms =
            Vector(
              Terms.copy(to = Start.plusDays(1)),
              Terms.copy(from = Start.plusDays(2), lot = 2)
            )
          )
          FuturesSeries.prepare(
            Market.copy(contracts = Vector(first, Contracts(1))),
            FuturesSelection.Chain(Family, 2),
            warmupRange,
            Profile,
            5
          ) must
            beLeft[FuturesFailure].like { case failure =>
              failure must_== FuturesFailure.Input(
                Start.plusDays(2),
                First,
                "terms",
                "incompatible signal quotation units"
              )
            }
        }
      }
    }

    "price-only warmup" >> {
      val firstScore = Start.plusDays(4)
      val rollDate = Start.plusDays(3)
      val selection = FuturesSelection.Chain(Family, 2)
      val scoring = FuturesRange(firstScore, firstScore.plusDays(1))
      val maturities = Contracts.map(contract => contract.key -> contract.maturity).toMap
      val previous = FuturesWarmupHistory(
        "historical exchange dates",
        Sessions.map(_.date).takeWhile(_.isBefore(firstScore)),
        Vector.empty,
        Contracts.map(contract =>
          FuturesWarmupContract(
            FuturesExchangeSymbol(contract.exchangeSymbol),
            FuturesBoard(contract.board),
            contract.maturity,
            contract.firstTrade,
            contract.lastTrade,
            Terms.priceStep,
            Terms.nominalTick,
            Terms.quoteCurrency,
            Terms.lot
          )
        ),
        Bars
          .filter(_.date.isBefore(firstScore))
          .map(bar =>
            FuturesWarmupBar(
              maturities(bar.contract),
              bar.date,
              bar.open,
              bar.high,
              bar.low,
              bar.close,
              bar.volume
            )
          )
      )
      val archive = Market.copy(
        coveredFrom = firstScore,
        sessions = Sessions.dropWhile(_.date.isBefore(firstScore)),
        contracts = Contracts.tail,
        bars = Bars.filter(bar => bar.contract == Next && !bar.date.isBefore(firstScore)),
        warmup = Some(previous)
      )
      val execution = Profile.copy(reserves =
        Profile.reserves.filter(_.contract == Next).map(_.copy(from = firstScore))
      )

      "carries an earlier roll adjustment into the first scored price" >> {
        FuturesSeries.prepare(archive, selection, scoring, execution, 5) must
          beRight[FuturesPlan].like { case plan =>
            (
              plan.anchor,
              plan.historicalWarmup.map(_.close),
              plan.days.head.signal.close,
              plan.days.head.active.raw.open,
              plan.days.head.active.previousPointValue
            ) must_== ((
              Start,
              Vector[BigDecimal](100, 101, 102, 103),
              BigDecimal(104),
              BigDecimal(114),
              None
            ))
          }
      }

      "feeds the crossover while limiting equity and decisions to scored dates" >> {
        val result = for {
          strategy <- new FuturesMovingAverageCrossoverFactory(StrategyId("test-cross"), 1, 4)
            .build(Map.empty)
            .left
            .map(FuturesFailure.Invalid.apply)
          plan <- FuturesSeries.prepare(archive, selection, scoring, execution, strategy.warmupBars)
          result <- FuturesBacktestEngine.run(plan, strategy)
        } yield result
        result must beRight[FuturesResult].like { case completed =>
          val firstDecision = completed.events.collectFirst {
            case FuturesEvent(date, FuturesEventDetail.Decision(FuturesIntent.Hold(reason))) =>
              date -> reason
          }
          (completed.curve.map(_.date), firstDecision) must_== (
            (
              Vector(firstScore, firstScore.plusDays(1)),
              Some(firstScore -> "Moving Average Crossover (1/4): no crossover")
            )
          )
        }
      }

      "a roll on the first scored session" >> {
        val range = FuturesRange(rollDate, rollDate, Some(Start))
        val historical = previous.copy(
          sessions = previous.sessions.filter(_.isBefore(rollDate)),
          bars = previous.bars.filter(_.date.isBefore(rollDate))
        )
        val precedingDate = rollDate.minusDays(1)
        val executionBars = Bars.collect {
          case bar if bar.contract == Next && bar.date == precedingDate =>
            bar.copy(clearing = Some(FuturesClearingInput(bar.close, 5)))
          case bar if bar.contract == Next || !bar.date.isBefore(rollDate) => bar
        }
        val onRoll =
          Market.copy(coveredFrom = rollDate, warmup = Some(historical), bars = executionBars)

        "uses the preceding execution settlement" >> {
          FuturesSeries.validateMarket(onRoll, selection, range) must beRight[Unit]
          FuturesSeries.prepare(onRoll, selection, range, Profile, 4) must
            beRight[FuturesPlan].like { case plan =>
              val day = plan.days.head
              (
                plan.historicalWarmup.map(_.close),
                day.active.previousPointValue,
                day.outgoing.map(_.raw.contract)
              ) must_== ((Vector[BigDecimal](100, 101, 102), Some(BigDecimal(5)), Some(First)))
            }
        }

        "rejects an older settlement when the preceding execution session is missing" >> {
          val missing = onRoll.copy(sessions = Sessions.filterNot(_.date == precedingDate))
          FuturesSeries.validateMarket(missing, selection, range) must
            beLeft[FuturesFailure].like { case FuturesFailure.Input(date, key, field, _) =>
              (date, key, field) must_== ((rollDate, Next, "risk point value"))
            }
        }
      }

      "invalid historical inputs" >> {
        "rejects a missing opening on the outgoing historical maturity" >> {
          val missing = previous.copy(bars =
            previous.bars.filterNot(bar =>
              bar.maturity == maturities(First) && bar.date == rollDate
            )
          )
          FuturesSeries.validateMarket(
            archive.copy(warmup = Some(missing)),
            selection,
            scoring.copy(anchor = Some(Start))
          ) must beLeft[FuturesFailure].like { case FuturesFailure.Invalid(reason) =>
            reason must_== s"$rollDate ${Contracts.head.exchangeSymbol} warmup bar - missing"
          }
        }

        "rejects an undeclared calendar date before scoring" >> {
          val missingDate = previous.copy(sessions = previous.sessions.filterNot(_ == rollDate))
          FuturesSeries.prepare(
            archive.copy(warmup = Some(missingDate)),
            selection,
            scoring,
            execution,
            5
          ) must
            beLeft[FuturesFailure].like { case FuturesFailure.Invalid(reason) =>
              reason must contain("Warmup calendar")
            }
        }

        "rejects scoring within the price-only history" >> {
          FuturesSeries.prepare(
            archive,
            selection,
            scoring.copy(from = rollDate),
            execution,
            1
          ) must
            beLeft[FuturesFailure](
              FuturesFailure.Invalid("Scoring range is outside archive coverage")
            )
        }
      }
    }

    "single maturity preparation" >> {
      "accepts a distant last trading day when a later session is known" >> {
        FuturesSeries.prepare(Market, FuturesSelection.Contract(Next), Range, Profile, 2) must
          beRight[FuturesPlan].like { case plan =>
            plan.days.last.atCutoff must beFalse
          }
      }

      "marks the session before the last trading day as the cutoff" >> {
        FuturesSeries.prepare(Market, FuturesSelection.Contract(First), Range, Profile, 2) must
          beRight[FuturesPlan].like { case plan =>
            plan.days.last.atCutoff must beTrue
          }
        val pastCutoff = Range.copy(to = Start.plusDays(5))
        FuturesSeries.prepare(Market, FuturesSelection.Contract(First), pastCutoff, Profile, 2) must
          beLeft[FuturesFailure]
      }

      "does not use calendar sessions before archive coverage for warmup" >> {
        val covered = Market.copy(coveredFrom = Start.plusDays(1))
        val noAnchor = Range.copy(anchor = None)
        FuturesSeries.prepare(covered, FuturesSelection.Contract(Next), noAnchor, Profile, 2) must
          beLeft[FuturesFailure].like { case failure =>
            failure must_== FuturesFailure.History(2, 1)
          }
      }
    }

    "opening risk inputs" >> {
      val listingDate = Start.plusDays(3)
      val previousDate = listingDate.minusDays(1)
      val onListing = FuturesRange(listingDate, listingDate)
      val single = FuturesSelection.Contract(Next)
      val market = Market.copy(
        contracts = Vector(Contracts.head, Contracts.last.copy(firstTrade = listingDate)),
        bars = Bars.map { bar =>
          if (bar.contract == Next && bar.date == previousDate)
            bar.copy(clearing = Some(FuturesClearingInput(bar.close, 5)))
          else bar
        }
      )

      "disregards a quote recorded before the maturity's first trading day" >> {
        FuturesSeries.prepare(market, single, onListing, Profile, 1) must
          beRight[FuturesPlan].like { case plan =>
            plan.days.head.active.previousPointValue must beNone
          }
      }

      "uses a compatible traded maturity's fixing when the profile permits it" >> {
        val scenario =
          Profile.copy(allowPriorFixingForNewListing =
            FuturesOpeningRisk.AllowCompatiblePriorFixing
          )
        FuturesSeries.prepare(market, single, onListing, scenario, 1) must
          beRight[FuturesPlan].like { case plan =>
            plan.days.head.active.previousPointValue must beSome(BigDecimal(1))
          }
      }
    }

    "chain preparation" >> {
      "aligns the new contract to the outgoing open at the switch" >> {
        FuturesSeries.prepare(Market, FuturesSelection.Chain(Family, 2), Range, Profile, 2) must
          beRight[FuturesPlan].like { case plan =>
            val switched = plan.days.find(_.session.date == Start.plusDays(3)).get
            switched.signal.open must_== BigDecimal(103)
            switched.signal.offset must_== BigDecimal(-10)
            switched.outgoing.map(_.raw.contract) must beSome(First)
          }
      }

      "rejects a missing quarterly maturity" >> {
        val december = contract(Next, 12, Start.plusDays(20))
        FuturesSeries.prepare(
          Market.copy(contracts = Vector(Contracts.head, december)),
          FuturesSelection.Chain(Family, 2),
          Range,
          Profile,
          2
        ) must beLeft[FuturesFailure]
      }

      "ignores maturities that expired before the calendar starts" >> {
        val expiredKey = InstrumentKey(Broker.Tinkoff, BrokerInstrumentId("expired"))
        val expired =
          contract(expiredKey, 3, Start.minusDays(1)).copy(firstTrade = Start.minusDays(20))
        FuturesSeries.prepare(
          Market.copy(contracts = expired +: Contracts),
          FuturesSelection.Chain(Family, 2),
          Range,
          Profile,
          2
        ) must beRight[FuturesPlan].like { case plan =>
          plan.warmup.head.contract must_== First
        }
      }
    }
  }
}
