package st.btu.trading.pillar.strategy.backtest.futures

import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.{Broker, BrokerInstrumentId, InstrumentKey}
import st.btu.trading.pillar.models.market.Ticker

import java.time.{Instant, LocalDate, YearMonth, ZoneOffset}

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
    val open = date.atStartOfDay(ZoneOffset.UTC).toInstant
    FuturesSession(date, open, open.plusSeconds(3600), open.plusSeconds(7200), date.plusDays(1))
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
          Vector(Terms.copy(to = Start.plusDays(1)), Terms.copy(from = Start.plusDays(2), lot = 2))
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
