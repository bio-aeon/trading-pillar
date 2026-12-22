# Analytics

Package `st.btu.trading.pillar.analytics`. Pure return/risk statistics over a value or return
series - no `F[_]`, no I/O. Used by `strategy.backtest.Metrics` (see below) and by the portfolio
valuation pipeline (`analytics.portfolio` - see below).

**BigDecimal conventions** (matching `strategy.indicators.Indicators`): every division goes
through `Indicators.divide` (`MathContext.DECIMAL64`, 16 significant digits). A result that passes
through `Double` on its way back to `BigDecimal` (`math.pow`, `math.sqrt`, `math.log`) is rounded
to scale 8 with `HALF_UP`, so it doesn't carry fake precision from the double's binary expansion. A
result that stays pure `BigDecimal` throughout (`totalReturn`, `timeWeighted`, `maxDrawdown`,
`valueAtRisk`, `beta`) is left at whatever precision `divide` produced - this matches the
pre-existing convention in `strategy.backtest.Metrics`, where `totalReturn`/`maxDrawdown` are
likewise unrounded and only the double-derived `sharpeAnnualized` is rounded to scale 8.

## `Returns`

```scala
object Returns {
  def simple(values: Vector[BigDecimal]): Vector[BigDecimal]
  def log(values: Vector[BigDecimal]): Vector[BigDecimal]
}
```

| Function | Definition |
|---|---|
| `simple` | `v(t) / v(t-1) - 1` for each consecutive pair. |
| `log` | `ln(v(t) / v(t-1))` for each consecutive pair - via `Double` (`math.log`; there is no BigDecimal `ln`), rounded to scale 8. |

Both are empty for fewer than two input values (nothing to difference against), and both skip a
pair whose previous value is `<= 0` - the ratio is undefined or sign-flipped, so there is no
meaningful return to report for that pair.

## `Valuation`

```scala
final case class Valuation(date: LocalDate, value: BigDecimal, externalFlow: BigDecimal)
```

One portfolio observation: `value` on `date`, and `externalFlow` - the net deposit (positive) or
withdrawal (negative) booked on that date. A flow is assumed to land at the **start** of the day,
before that day's return is realized; both `Performance.timeWeighted` and `Performance.moneyWeighted`
rely on this. A `Vector[Valuation]` must already be in chronological order - nothing in this
package sorts it.

## `Performance`

```scala
object Performance {
  def totalReturn(first: BigDecimal, last: BigDecimal): BigDecimal
  def annualized(total: BigDecimal, calendarDays: Long): BigDecimal
  def subPeriodReturns(valuations: Vector[Valuation]): Vector[BigDecimal]
  def timeWeighted(valuations: Vector[Valuation]): BigDecimal
  def moneyWeighted(valuations: Vector[Valuation]): Option[BigDecimal]
}
```

| Function | Definition |
|---|---|
| `totalReturn` | `last / first - 1`; `0` when `first <= 0` (no meaningful return to report). |
| `annualized` | `(1 + total)^(365 / calendarDays) - 1`; returns `total` unchanged when `calendarDays < 1` (too short a span to annualize). Runs through `Double` (`math.pow`), rounded to scale 8. |
| `subPeriodReturns` | The return of each period between consecutive valuations with its flow taken out, `value(t) / (value(t-1) + flow(t)) - 1`. A period whose denominator `value(t-1) + flow(t) <= 0` (e.g. a withdrawal larger than the prior value) is **skipped**, not given a 0% or negative-base return. Empty for fewer than two valuations. |
| `timeWeighted` | Compounds `subPeriodReturns`: `(1 + r)` across every period, `- 1` at the end. `0` for fewer than two valuations. |
| `moneyWeighted` | Annualized XIRR of the valuation series' cash flows - see below. |

Worked example (also a spec KAT): valuations `100 → 110 → 176` with a `+50` deposit landing on the
third date. Period 1: `110 / (100 + 0) - 1 = 10%`. Period 2: `176 / (110 + 50) - 1 = 10%`. TWR
`= 1.10 × 1.10 - 1 = 21%`.

### `moneyWeighted` / XIRR

The cash-flow series handed to the solver, from the investor's point of view:

| Date | Amount |
|---|---|
| `valuations.head.date` | `-valuations.head.value` (paying in to open the position) |
| every date strictly between first and last | `-externalFlow(t)` (a deposit is money paid in, so it's negated to a cash outflow; a withdrawal is money received back, so it becomes positive - the mirror image of `Valuation`'s own sign convention) |
| `valuations.last.date` | `+valuations.last.value` (the value received by closing the position out) |

Only the first/last valuations' `value` feeds into the series (their own `externalFlow`, if any, is
ignored); only the middle valuations' `externalFlow` does (their `value` is ignored). With exactly
two valuations there are no middle dates, so the series is simply `[-value(first), +value(last)]`
(the two-flow KAT: `-100` then `+110` exactly a year later → `10%`).

`NPV(rate) = Σ amount / (1 + rate)^years`, with `years` measured ACT/365 from the first date (the
first flow's own `years` is always `0`, so it's never discounted). Solved by bisection over
`rate ∈ (-0.99, 10)` until the bracket narrows below `1e-8` (capped at 200 iterations), then rounded
to scale 8. `None` when there are fewer than two valuations, or `NPV(-0.99)` and `NPV(10)` don't
straddle zero - e.g. a series with no negative flow at all, which is positive at every rate in the
interval and so has nothing for bisection to converge to.

## `Risk`

```scala
object Risk {
  def volatility(returns: Vector[BigDecimal], periodsPerYear: Int = 252): BigDecimal
  def sharpe(returns: Vector[BigDecimal], riskFreePerPeriod: BigDecimal = 0, periodsPerYear: Int = 252): BigDecimal
  def sortino(returns: Vector[BigDecimal], riskFreePerPeriod: BigDecimal = 0, periodsPerYear: Int = 252): BigDecimal
  def maxDrawdown(values: Vector[BigDecimal]): BigDecimal
  def valueAtRisk(returns: Vector[BigDecimal], confidence: BigDecimal): BigDecimal
  def beta(returns: Vector[BigDecimal], benchmark: Vector[BigDecimal]): Option[BigDecimal]
}
```

| Function | Definition |
|---|---|
| `volatility` | Sample stdev (ddof=1) of `returns`, annualized by `× sqrt(periodsPerYear)`. `0` for fewer than two returns. |
| `sharpe` | `mean(excess) / stdev(excess) × sqrt(periodsPerYear)`, where `excess = returns - riskFreePerPeriod`, stdev sample-based (ddof=1). `0` when the excess stdev is `0` (e.g. a flat series) or fewer than two returns. |
| `sortino` | Like `sharpe`, but the denominator is the **downside deviation**: the root-mean-square of the negative excess returns only, divided by their own count (not `count - 1`) since it measures deviation from the fixed target `0`, not from an estimated mean. `0` when fewer than two returns, no excess return is negative (no downside observed), or the downside deviation is `0`. |
| `maxDrawdown` | Largest peak-to-trough fraction of `values`: running `peak = max(peak, v)`, `drawdown = (peak - v) / peak` (`0` while `peak <= 0`), `maxDrawdown` = the largest drawdown seen. `0` for an empty series. Always ≥ 0. |
| `valueAtRisk` | Historical/empirical VaR: sort `returns` ascending and take the value at the nearest-rank index for the `(1 - confidence)` quantile (`index = ceil((1 - confidence) × n) - 1`, clamped to `[0, n-1]`), negated so a loss reads as a positive number. `0` for an empty series. |
| `beta` | `covariance(returns, benchmark) / variance(benchmark)`, both sample-based (ddof=1), over the aligned **prefix** of equal length (`returns.take(n)` / `benchmark.take(n)`, `n = min(sizes)` - the two series are assumed to already be period-aligned, not aligned by date here). `None` when that variance is `0` (e.g. a flat benchmark) or fewer than two aligned pairs. |

**Decision flagged for review**: `sortino`'s downside-deviation convention (population divisor,
deviation measured from the fixed target `riskFreePerPeriod` rather than from the downside
subset's own mean) is the standard finance-literature definition (Sortino & van der Meer), and the
most natural fit for the terse specification ("downside deviation over negative excess returns
only"), but it was an implementation judgment call, not a dictated formula - flag it if a different
convention (sample ddof=1, or deviation from the downside subset's own mean) is wanted instead.

## Relationship to `strategy.backtest.Metrics`

`Metrics.compute` delegates to this package wherever the definition is identical:

| `BacktestMetrics` field | Delegates to |
|---|---|
| `totalReturn` | `Performance.totalReturn(initialCash, finalEquity)` |
| `annualizedReturn` | `Performance.annualized(totalReturn, calendarDays)` |
| `maxDrawdown` | `Risk.maxDrawdown(equityCurve.map(_.equity).toVector)` |
| `sharpeAnnualized` | `Risk.sharpe(Returns.simple(equityCurve.map(_.equity).toVector))` - `Returns.simple` already skips a pair whose previous equity is `<= 0`, so `Metrics` no longer needs a zero-equity guard of its own. |
| `buyAndHoldReturn` | `Performance.totalReturn(firstOpen, lastClose)` |

`winRate`, `tradeCount` and `roundTrips` stay in `Metrics` as-is - they're round-trip trade
accounting, not portfolio-valuation statistics, and have no analytics-library equivalent.

## Portfolio valuation

Package `st.btu.trading.pillar.analytics.portfolio`. Turns an account's executed
`AccountOperation`s, its operations in terms shared by every broker (see
[`storage-contracts.md`](storage-contracts.md#accountoperationstoragef_)), plus the stored daily
closes (`PriceHistoryStorage`) into a daily NAV series. The instrument on an operation is mapped to
its ticker through
[`InstrumentDirectory`](market-data.md#instrument-directory-instrumentdirectory), and a ticker's
closes are read from the source the ticker is configured to use.

```scala
final case class ValuationPoint(date: LocalDate, value: BigDecimal, invested: BigDecimal, cashFlow: BigDecimal)
final case class ValuationSeries(accountId: AccountId, currency: Currency, points: Vector[ValuationPoint],
                                 unpricedInstruments: Set[String], unmappedInstruments: Set[InstrumentKey])
final case class ValuationConfig(baseCurrency: Currency = Currency("RUB"), fxTickers: Map[Currency, Ticker] = Map.empty,
                                 priceLookback: Int = 10, recomputeDays: Option[Int] = None)

trait PortfolioValuationService[F[_]] {
  def dailySeries(accountId: AccountId, from: LocalDate, to: LocalDate): F[ValuationSeries]
}
object PortfolioValuationServiceImpl {
  def create[F[_]: Monad](operations: AccountOperationStorage[F], directory: InstrumentDirectory[F],
                          instruments: InstrumentStorage[F], sources: MarketDataSources[F],
                          priceHistory: PriceHistoryStorage[F], config: ValuationConfig): PortfolioValuationService[F]
}
```

`ValuationPoint.invested` is the **cumulative** net external flow (deposits positive, withdrawals
negative) from account inception through that date; `cashFlow` is just that date's own flow (`0` on
a day with neither) - this is exactly the `(invested, cashFlow)` pair persisted through
`PortfolioValuationStorage`. One point per calendar day in `[from, to]`, inclusive.

`createReporting` and `createReportingWithPrecedingBar` take a retained operation store and
return a service with `report`. It reads the full retained ledger through the last requested
day and computes the daily series and the holdings snapshots requested within that range.
Both use the same loaded operations and quotes, with the respective valuation and snapshot
lookbacks. The report checks FX for amounts used in the daily series or a requested snapshot.
It identifies the first date each required rate was unavailable and gives one sample per foreign
currency on the latest date a nonzero amount was converted. Consumers can inspect the result
before publishing a replacement history. An optional `MovingWeightedAverageCostBasisLoader` on
these reporting factories provides `positionsWithCostBasis` and `reportWithCostBasis`. These return
the unchanged snapshot or report alongside maps of moving weighted-average cost per unit. The
ordinary reporting methods do not load cost basis. The loader uses the retained operations and
operator-entered acquisition details. A cost basis is absent when its history or required historical
exchange rates cannot establish it, or when an optional basis input fails; an optional callback can
report that failure. The loader reads each currency's configured rate ticker against its fixed
USD pivot. It applies the same Yahoo FX bar eligibility rule as valuation and uses the latest
eligible close on or before acquisition when positive. Cross rates divide the two USD quotes.
Supply its `fxTickers` map for currencies whose rate ticker differs from the default
`<CCY>USD=X`. The snapshot joins a basis only when its quantity and currency match the holding.
For a Tinkoff bond with an applicable face-value term, the basis is expressed in that term's
currency on the snapshot date. Acquisition costs are converted at their acquisition dates.

### Rules

1. **Executed only**: an operation counts only when its `state` is `executed`; a pending or
   canceled operation is ignored.
2. **Opening balances included**: the reporting service reads all retained operations through
   `to`, and the ordinary service looks back 20 years before `from`. Earlier operations carry
   their holdings, cash and invested amounts into the first valuation date.
3. **Positions per instrument** are the [`Holdings`](#holdings) of the executed operations: the sum
   of their signed `quantity`, per `InstrumentKey` (the broker and the id that broker gives the
   instrument), with a position that nets to zero left out. `quantity` is already in executed
   units, positive for a `buy` and a `security_in`, negative for a `sell` and a `security_out`,
   of either sign for a `split` and for a `conversion` leg, positive for a `stock_dividend`, for a
   `reward` of units and for the new instrument of a `spinoff` and zero for every other kind, a
   spin-off's marker of its parent and a `variation_margin` included, so a partly filled buy adds
   only the units that were filled, and a fractional share or coin counts as the fraction it is.
4. **Cash** is the running sum of `amount` over *every* executed operation (commissions, taxes,
   dividends, buys/sells, deposits/withdrawals, variation margin, the legs of currency exchanges -
   all of them), kept as one running total per operation `currency`, not just the base currency. A
   currency exchange is two `exchange` operations of opposite signs, one per currency, so it moves
   cash from one total to the other and leaves the position of every instrument as it is. Tinkoff's
   buy or sale of a currency instrument whose currency the translation knows, such as USD000UTSTOM,
   is one.
   A transfer of securities in or out of a Tinkoff account moves no cash: its translation has an
   `amount` of zero, Tinkoff's payment being the value of the units transferred, while the operation
   keeps their `price`.
5. **External flows**: the `amount` of `deposit` and `withdrawal` operations, whatever the type the
   broker names them by (Tinkoff's SWIFT, acquiring and multi-currency transfers are deposits and
   withdrawals too), attributed to their own date; `invested` is their running sum, `cashFlow` is
   that date's own sum, both per currency. An `exchange` is not an external flow: it is cash that
   stays in the account. Nor are the corporate action kinds, `split`, `conversion`, `spinoff` and
   `stock_dividend`: they change what the account holds, and the cash a `conversion` pays or charges
   is cash like any other, and nothing is paid in from outside. Nor is a `reward`: the units or the
   cash received as income outside a trade, such as a distribution or an airdrop, raise the value of
   the account as a dividend does, so they are a return and not a flow. Nor is a `variation_margin`:
   the cash that settles a futures position's gain or loss changes the value of the account, so it
   is a return too (see ["Futures"](#futures)).
6. **Value**: `cash + Σ quantity × last known close on or before the date`. Bars for every ticker
   with a nonzero position are fetched once per `dailySeries` call, over
   `[from - priceLookback, to]`. The `createWithPrecedingBar` factory also reads the last retained
   bar before that window, so a holding can use an older close. It reads only bars recorded at the
   adapter's exact origin, including its resolved board or Yahoo symbol; unknown and different
   origins are excluded. The `create` factory reads the configured window by source.
   With `recomputeDays = Some(days)`, each date in an extended replay uses the same price window as
   its rolling recomputation: its window starts at the earlier of that date and `to - days`, less
   `priceLookback`. FX and bounded security prices use that boundary; verified retained security
   closes may be older. With `None`, the request's first date sets the window for every date.
   A ticker's bars come **only from the source the ticker is
   configured to use** (`MarketDataSources.settingFor(ticker).source`): bars another source stored
   for the same ticker are never mixed in or used as a fallback, so a ticker with no bars on its
   own source is unpriced rather than priced from the other one. A futures contract is the
   exception: it is valued at zero (see ["Futures"](#futures)). A Tinkoff bond close is a percentage
   of its remaining face value. Validate the dated terms with
   `TinkoffBondFaceValue.validateSchedule` and pass the resulting schedule to a valuation factory
   overload that takes `tinkoffBondFaceValues`. A validation error identifies the rejected term
   or schedule. Intervals include both endpoints and must be disjoint for each FIGI.
   Valuation multiplies the percentage by the remaining face value applicable on the valuation
   date after verifying that the quote belongs to the held bond. Both price windows read bond
   closes from the verified Tinkoff board. Within that origin, the stored FIGI must match when
   present. Without a stored FIGI, the held ticker and board must match. The result is a clean
   price per bond in the face-value currency. An unresolved quote identity or a missing face
   value leaves the bond unpriced. Valuation treats bond prices from other sources as monetary
   prices.
   The clean value excludes accrued coupon, which must be considered separately when comparing
   against a dirty price or a settlement amount.
7. **Currency conversion**: a non-base-currency position or cash balance is converted with the
   latest close on or before the date of that currency's **rate ticker** - the ticker
   `config.fxTickers` names for the currency, otherwise the conventional `"<CCY><baseCurrency>=X"`
   pair (e.g. `"USDRUB=X"`). The rate ticker's bars are read like any other ticker's: from the
   source *that ticker* is configured to use (once per currency per call, over
   `[from - priceLookback, to]`). Yahoo FX bars are eligible only when their unadjusted close lies
   within the recorded low and high. An ineligible bar stays in storage and the preceding eligible
   FX close is used within the price window. A rate that a Tinkoff currency instrument carries, such as
   `USD000UTSTOM` on the `CETS` board, is used by naming that ticker for the currency in
   `fxTickers` and setting the ticker to `SourceSetting.Tinkoff(Some(ClassCode("CETS")))`. With
   no FX rate on or before the date, that balance/position is **excluded** from `value` for that
   date and the currency code (cash) or ticker (position) is added to `unpricedInstruments`. A currency
   bucket that nets to exactly `0` is never flagged (nothing was actually excluded). The
   rate-ticker convention and the "latest close on or before a date" lookup itself live in
   `analytics.FxRates`, shared with `tax.TaxServiceImpl` - see [`tax.md`](tax.md#fx-conversion).
   A rate ticker has bars only once it is on a watchlist, so the held instruments step puts the
   rate tickers of the account's currencies there, and the price-history sync reads their bars (see
   [`market-data.md`](market-data.md#rate-tickers-on-the-watchlist)). Pass the face-value schedule
   to account-rate watchlist setup as well, so it provisions FX tickers for the currencies in the
   terms. A currency whose rate ticker has no bars, because its source cannot serve it, stays
   unpriced as above.
8. **Unpriced vs. unmapped**: an instrument that executed operations changed the position of, and
   that `InstrumentDirectory.byKey` does not know, goes in `unmappedInstruments` (checked once per
   `dailySeries` call, independent of any one date) and its position never contributes to `value`.
   A *mapped* ticker with no close known on or before some date is excluded from `value` on that
   date only and goes in `unpricedInstruments` - same set as an FX-conversion failure, since both
   mean "this ticker/currency's contribution to `value` could not be priced". A futures contract
   is never in it.
9. **Price currency and metadata**: a mapped position's price currency is the `currency` of the
   `InstrumentInfo` stored for its ticker (`InstrumentStorage.find`) when that metadata was read
   from the ticker's configured source (`InstrumentInfo.origin.source` equals
   `MarketDataSources.settingFor(ticker).source`), which makes it the currency that source reports
   bars in. Metadata read from another source - what a ticker keeps until its next sync after its
   source is switched - is ignored, like metadata that is not stored: the broker's
   `BrokerInstrument.currency` applies. Tinkoff bond percentage quotes use the currency in the
   applicable face-value term. `name` and `instrumentType` fall back to the broker's record the
   same way; `exchange` has no broker counterpart and is `None` without usable metadata.
10. **Currency codes** are `models.domain.Currency` values, whose only constructor normalises its
    argument: whitespace around the code is trimmed, and a code with no upper-case letter, which is
    how the Tinkoff API spells ISO 4217 codes (`rub`, `usd`), is upper-cased (`RUB`, `USD`). Any
    other code is kept as given, because Yahoo marks a minor unit by case: `GBp` is pence and is not
    folded into `GBP`, pounds, so a position priced in `GBp` finds no rate and is reported unpriced
    rather than valued as if it were in pounds. The Yahoo adapter reports such an instrument in the
    major currency, converting its prices (`GBp`, `ZAc` and `ILA` become `GBP`, `ZAR` and `ILS`; see
    [`market-data.md`](market-data.md#minor-units)), so a minor-unit code reaches the valuation only
    from a source that reports one as such. Operations, instruments, quotes, `baseCurrency` and
    the keys of `fxTickers` all carry that type, so codes compare exactly by construction and no
    service normalises one: `rub` cash and a `RUB` base are one currency, and `USD` metadata with
    `usd` cash is one currency, converted once. The outputs carry `Currency` values:
    `ValuationSeries.currency`, `PositionSnapshot.currency` and `PositionValue.currency`.
    `unpricedInstruments` holds plain strings, since it mixes tickers with the `value` of a
    currency.

### Holdings

`Holdings` is the pure function behind rule 3. It reads no storage and no clock:

```scala
object Holdings {
  def of(operations: Iterable[AccountOperation]): Map[InstrumentKey, BigDecimal]
  def after(held: Map[InstrumentKey, BigDecimal],
            operations: Iterable[AccountOperation]): Map[InstrumentKey, BigDecimal]
}
```

`of` sums the signed `quantity` of the executed operations per `InstrumentKey` and leaves out an
instrument whose position nets to zero, so every quantity in the result is nonzero, and negative for
a short position. An operation that is not executed, or that names no instrument, changes nothing,
and neither does one that only carries cash for an instrument, such as a fee. `after` applies
operations on top of an earlier result, which is how `dailySeries` and `positionsAsOf` walk an
account's operations day by day. Which operations to pass, and as of when, is the caller's choice:
the function counts the operations it is given.

### Futures

A futures contract is an instrument whose position counts contracts, but is not worth their price:
the broker settles the contract's gain or loss into cash, as **variation margin**, usually once a
day, so an open position is worth only what is not settled yet. The valuation values a future at
nothing and counts the margin as cash:

- **A future is valued at zero.** `BrokerInstrument.isFuture` on the directory's record of an
  instrument says which positions are futures: at Tinkoff, a record whose instrument type is
  `futures`; no other broker's record is one yet. A future adds nothing to a day's `value`, whatever
  its close or the rate of its currency, and is never an unpriced instrument. Its `PositionValue`
  keeps the contracts as `quantity`, the last close as `price`, as the source quotes the contract,
  and the `dayReturn` of that close, with a `value` of zero and so a weight of zero. What the
  contract has gained or lost since the last settlement is left out, an approximation of the daily
  valuation. For a future the position's `currency` is the one of the broker's record, whatever
  metadata is stored for its ticker, since the money value of a point is in it.
- **Variation margin is cash and a return.** The kind `variation_margin` moves its `amount` into
  cash like any other operation, and is no external flow: `invested` and `cashFlow` do not move, and
  the performance figures count the margin as a return, as they count a dividend. A buy or sell of a
  contract moves no cash for its price, so its `amount` is zero, and the margin carries all of the
  contract's gain or loss.
- **Terms and exposure.** A broker's record of a future can carry `FutureTerms`: the underlying,
  the last trade and expiration dates, and the price step with the money it is worth, which makes
  `pointValue`, the money one point of the price is worth, in the currency of the record. A
  position's `PositionValue.future` is `Some` for every future and says what it controls:
  `FutureExposure.Known(pointValue, amount)` with `amount` the contracts times the last close times
  the point value, converted to the snapshot's currency at the latest rate on or before `date`;
  `Unpriced(pointValue)` without a close or a rate for the record's currency; and `TermsUnknown`
  when the record has no terms. The point value stays in the record's currency, like `price`. A
  short position has negative contracts and a negative exposure. The exposure is not part of the
  `value`, `total` or `weight`, which stay zero for a future.
- **The day change counts a future like a share.** `PositionSnapshot.dayChange` adds, for a future,
  the contracts times the move of the last close over the previous one times the point value,
  converted at the rate the exposure used. A future without terms, or without a previous close, a
  close or a rate, adds nothing. The variation margin is not in the day change: the margin reaches
  `total` when the broker books it at a clearing, while the close moves all day, so the figures
  would disagree. While futures are held, `total - dayChange` is therefore not the day before's
  total. A contract sold during the day is not held at the snapshot, so its move that day is in the
  cash its margin brought and not in the day change, as for a share sold during the day. On a roll
  day, with one contract sold and the next bought, only the contract still held counts.
  `dailySeries` has no day change and is unaffected.
- **Expiry.** A future that `BrokerInstrument.expiredOn` says is past its expiration date is not a
  position of a snapshot: `positionsAsOf` leaves it out, whatever operations the broker reported at
  its end. `dailySeries` is unchanged, a future being worth zero either way. A cash-settled contract
  that expired with no closing operation stays in [`Holdings`](#holdings), as Tinkoff's expiration
  carries no quantity, so a reader of the broker's positions that is not `positionsAsOf` must leave
  out the futures that have expired, as the valuation and the held instruments step do. `expiredOn`
  is asked on three days that differ only around midnight: the snapshot's date in the valuation,
  the UTC date in the held instruments step, and today in the exchange zone in the directory's
  refresh.
- **Allocation.** A weight of zero adds nothing to the [allocation](#positions-and-allocation), so a
  future's type, currency and exchange are keys only when another position has them, and allocation
  targets and rebalancing give futures no part.

#### Futures at Tinkoff

At Tinkoff the trades in a contract are buy and sell operations whose instrument type is `futures`.
Its variation margin is `OPERATION_TYPE_ACCRUING_VARMARGIN` when credited and
`OPERATION_TYPE_WRITING_OFF_VARMARGIN` when debited, and its end is
`OPERATION_TYPE_FUTURE_EXPIRATION`. The translation into `AccountOperation`s:

- A margin is a `variation_margin` of quantity zero, with the operation's FIGI as its instrument
  where Tinkoff gives one. Its `amount` is the size of the payment, positive when credited and
  negative when debited, whichever sign Tinkoff gives the payment.
- An operation whose instrument type is `futures` and whose kind is `buy` or `sell`, the delivery
  types included, has an `amount` of zero, whatever payment Tinkoff reports, and keeps its quantity
  and price. The raw record keeps the payment. A fee charged on the contract is an operation of its
  own.
- An expiration is kind `other` with a quantity and an `amount` of zero, so it closes no position.
  An open future is valued at zero and has no lots, so an expired contract still on the books
  changes no figure. The valuation leaves it out of the positions once its terms say it has expired
  (see "Expiry" above).

The terms come from `FutureBy`, fetched with the contract's record and asked again once a day (see
[`market-data.md`](market-data.md#instrument-directory-instrumentdirectory)).

The first sync of a real account confirms the points the translation rests on without having seen
them:

- the payment of a futures trade, which is expected to be zero, as no money changes hands for a
  contract beyond its fee, and that the operation carries the instrument type `futures`. The
  translation sets the amount to zero whatever the payment is, so the cash stays right if Tinkoff
  reports the contract's value there;
- that a broker fee charged on a contract names the contract's FIGI, which is how the
  [futures result](tax.md#futures) tells it from a fee on a share;
- that a variation margin names its contract's FIGI. The futures result counts a margin either way,
  and only a breakdown per contract needs the FIGI;
- the shape of an expiration, its quantity, price and payment, and whether it tells the direction of
  the position it ends;
- the unit of a futures trade's price, points as expected, which the exposure and the day change
  multiply by the point value;
- that Tinkoff's contract dates read as the exchange's days in Moscow: the last trade and expiration
  dates are timestamps, expected at the midnight of the day in UTC or in Moscow;
- whether `FutureBy` answers for every contract `GetInstrumentBy` knows, an expired one included,
  and whether `basic_asset` is ever empty.

A fix to the translation after that sync needs no migration: the sync process translates every
stored raw record again when it starts. The ticker of a contract that was sold stays on the
watchlist like any sold holding's, and the entry the held instruments step added for a contract that
has expired is removed. `/positions` lists an open future with its contracts, its last close and its
exposure.

### Storage, process and commands

`InstrumentDirectory.byKey(key: InstrumentKey): F[Option[BrokerInstrument]]` resolves an
`AccountOperation.instrument` to its ticker (and, as a fallback, its currency, name and type); see
[`market-data.md`](market-data.md#instrument-directory-instrumentdirectory).

```scala
trait PortfolioValuationStorage[F[_]] {
  def upsert(accountId: AccountId, currency: Currency, points: Vector[ValuationPoint]): F[Int]
  def series(accountId: AccountId, from: LocalDate, to: LocalDate): F[Vector[ValuationPoint]]   // chronological
  def latest(accountId: AccountId): F[Option[ValuationPoint]]
}
```

`processes.AnalyticsProcessImpl` mirrors `PriceHistorySyncProcessImpl`: at start, then every
`AnalyticsConfig.interval`, every account from `AccountStorage` gets
`dailySeries(accountId, today - recomputeDays, today)` recomputed and upserted, then its
[portfolio snapshot](#portfolio-snapshots) saved and its allocation drift checked, with per-account
error isolation (one account's failure never stops the others) and a `process-crashed:analytics`
`SystemAlerts` alert if the batch loop itself fails (e.g. `AccountStorage.allAccounts` raises).

When a consumer changes its valuation rule, `AnalyticsStartup.RebuildHistory` extends the first
successful recompute for each account back to its earliest stored valuation in `Period.All`.
The recompute replaces the old valuations before calculating performance and saving the snapshot.
Later runs use the configured trailing window. A failed rebuild is retried on the next run.

`/performance (1m|3m|6m|1y|all, default 1y)` and `/portfolio` read the *stored* series - see
[`telegram-commands.md`](telegram-commands.md#performance). `/performance` turns it into figures
with `PortfolioMetrics.of`, described next.

### Periods and metrics

```scala
sealed abstract class Period(val value: String) extends StringEnumEntry {
  def from(end: LocalDate): LocalDate
}
object Period extends StringEnum[Period] {
  val InceptionLookbackYears = 50
  // OneMonth "1m", ThreeMonths "3m", SixMonths "6m", OneYear "1y", All "all"
  def parse(s: String): Option[Period]
  implicit val keyEncoder: KeyEncoder[Period]   // the token, as a JSON object key
  implicit val keyDecoder: KeyDecoder[Period]
}

final case class PortfolioMetrics(firstDate: LocalDate, lastDate: LocalDate, totalReturn: BigDecimal,
                                  timeWeightedReturn: BigDecimal, moneyWeightedReturn: Option[BigDecimal],
                                  volatility: BigDecimal, sharpe: BigDecimal, maxDrawdown: BigDecimal)
object PortfolioMetrics {
  def of(points: Vector[ValuationPoint]): Option[PortfolioMetrics]
  def byPeriod(points: Vector[ValuationPoint], end: LocalDate): Map[Period, PortfolioMetrics]
  implicit val codecForPortfolioMetrics: Codec.AsObject[PortfolioMetrics]
}
```

A `Period` names a span of history by the token `/performance` accepts, and `period.from(end)` is
the first date of the period that ends on `end`. `OneMonth` to `OneYear` count back that many
months or years on the calendar, so a day the earlier month lacks becomes its last day (one month
ending 2024-03-31 starts 2024-02-29). `All` counts back `InceptionLookbackYears` (50) years, a
bound no real account history predates, since `PortfolioValuationStorage` has no "since inception"
query. `Period.parse` matches a token ignoring case and is `None` for an unknown one.

`PortfolioMetrics.of` is pure and is `None` for an empty series. It computes:

| Field | Computed by |
|---|---|
| `firstDate`, `lastDate` | the dates of the first and last point |
| `totalReturn` | `Performance.totalReturn` of the first and last point's `value` |
| `timeWeightedReturn` | `Performance.timeWeighted` over `Valuation(point.date, point.value, point.cashFlow)` |
| `moneyWeightedReturn` | `Performance.moneyWeighted` over the same valuations; `None` when it has no solution |
| `volatility`, `sharpe` | `Risk.volatility` and `Risk.sharpe` over `Performance.subPeriodReturns` of the same valuations, with `periodsPerYear = DaysPerYear` (365) |
| `maxDrawdown` | `Risk.maxDrawdown` over the index those returns compound into, starting at 1 |

Every figure but `totalReturn` takes the deposits and withdrawals out, so moving money into or out
of the account is neither performance nor risk: a deposit is not a return, and a withdrawal is not
a drawdown. `totalReturn` stays the change in value, deposits included. Volatility and Sharpe
annualize over 365 days because the valuation series has a point for every calendar day,
weekends and holidays included, where a backtest's equity curve has one per trading day. A single
point gives zero for every figure and no `moneyWeightedReturn`.

`PortfolioMetrics.byPeriod(points, end)` gives the figures of every `Period` that ends on `end`:
for each period, `of` over the points dated from `period.from(end)` to `end`, both inclusive. That
is the window `/performance` reads for the period, through
`PortfolioValuationStorage.series(accountId, period.from(today), today)`. A period whose window
holds no point, as when the stored series stops before the window opens, is absent from the map.
It is pure, and takes the points oldest first, as `series` returns them.

### Positions and allocation

`PortfolioValuationService.positionsAsOf(accountId, date): F[PositionSnapshot]` is a
point-in-time sibling of `dailySeries`, built from the same operation/pricing/FX pipeline
(`loadExecutedOperations`, `resolveInstruments`, `loadTickerBars`/`loadFxBars`, `applyOps`,
`convertBucket`) narrowed to a single `date`: every executed operation up to and including `date`
is folded into one running position/cash state, the same state one step of `dailySeries`'s
day-by-day fold would produce for that date.

```scala
final case class PositionValue(instrument: InstrumentKey, ticker: Option[Ticker], name: Option[String],
                               instrumentType: Option[String], currency: Option[Currency], exchange: Option[String],
                               source: Option[Source], quantity: BigDecimal, price: Option[BigDecimal],
                               value: Option[BigDecimal], weight: Option[BigDecimal], dayReturn: Option[BigDecimal],
                               future: Option[FutureExposure], priceDate: Option[LocalDate] = None)
enum FutureExposure { case TermsUnknown; case Unpriced(pointValue: BigDecimal); case Known(pointValue: BigDecimal, amount: BigDecimal) }
final case class PositionSnapshot(date: LocalDate, currency: Currency, positions: Vector[PositionValue],
                                  cash: BigDecimal, total: BigDecimal, dayChange: BigDecimal, unpriced: Int)
```

The separate cost-basis report gives per-unit basis in each position's own `currency`, including
when the market price is unavailable. Futures have no cost basis.

Rules, sharing a `valueOnePosition` per-instrument helper that `valuePositions` (the aggregate
`dailySeries` uses) also delegates to, so both entry points price a position identically:

1. **Positions**: every instrument with a nonzero net quantity as of `date` (the same accumulation
   `dailySeries` uses) gets one `PositionValue`, ordered by instrument: the `value` of its broker,
   then its id. A fully closed position (net quantity `0`) is omitted entirely, same as
   `dailySeries` silently skips it, and so is a future that has expired by `date` (see
   ["Futures"](#futures)). `quantity` is a decimal, so a fraction of a unit is a position.
2. **Unmapped** (the directory does not know the instrument): `ticker`, `name`, `instrumentType`,
   `currency`, `exchange` and `source` are all `None`, and so are `price`/`value`/`weight`/
   `dayReturn`.
   `dailySeries` reports this case once per call via `unmappedInstruments`; `positionsAsOf` instead
   folds it into the same per-position `unpriced` count as the next case, since both mean "this
   position's contribution to `total` is unknown".
3. **Mapped**: `ticker` comes from the directory; `source` is the source the ticker is configured
   to use, whose bars priced the position (rule 6 of the valuation above);
   `name`/`instrumentType`/`exchange` come from the configured source's `InstrumentInfo`, with the
   broker's record supplying `name` and `instrumentType` when metadata is missing. `currency`
   follows rule 9 above. `price` uses the last known close on or before `date` and is expressed
   in the position's `currency`. For a Tinkoff bond percentage quote, it is the clean price per bond.
   `value` is `price * quantity`, converted to `PositionSnapshot.currency` (the same
   `ValuationConfig.baseCurrency` `dailySeries` uses) via the latest close of the currency's rate
   ticker (rule 7 above). A missing price or required FX rate leaves `value` absent and counts
   the position toward `unpriced`. A base-currency instrument's `price` and per-share contribution
   to `value` coincide; a foreign
   one's don't - `value` is never simply `price * quantity` for those. A futures contract is the
   exception, with a `value` of zero whether or not a close or a rate is known, and so never
   unpriced, and with a `future` that says what it controls (see ["Futures"](#futures)).
4. **Cash**: `cash` is `dailySeries`'s own per-date cash figure - the running sum of every executed
   operation's `amount`, per currency, converted to the base currency (`convertBucket`; an
   inconvertible non-base balance is silently dropped from the sum, same as `dailySeries.value`).
5. **Total and weight**: `total = cash + Σ priced positions' value`. `weight = value / total` for
   every priced position, `None` alongside `value` (also `None`, never divided by zero, on the
   degenerate `total == 0` snapshot). `unpriced` is the count of positions - mapped or not - whose
   `value` is `None`.
6. **Day return and day change**: `dayReturn` is the last close over the close of the bar before it,
   minus 1, as a fraction (`0.02` is +2%), in the position's own `currency`, so no exchange rate
   enters it. Both closes are on or before `date` and come from the bars already loaded for
   `price`, `priceLookback` days back. The comparison uses closes within that window. A position
   with fewer than two closes in that span has no
   `dayReturn`, nor has one whose earlier close is not positive, or an unmapped instrument.
   `PositionSnapshot.dayChange` is the sum, over every position that has both a `value` and a
   `dayReturn`, of `quantity * (last close - previous close)`, converted to the base currency at
   the rate `value` used, the latest on or before `date`, so a currency move is not counted as a
   price move. For a Tinkoff bond, both closes use the face value applicable on the snapshot date,
   so a change in principal is not counted as a market price move. A futures contract counts the
   same way with the money of a point in the factor, and the variation margin is not in it
   (see ["Futures"](#futures)). It is `0` when no position
   qualifies, and a position with a `dayReturn` but no `value` (no exchange rate) adds nothing.

`analytics/portfolio/Allocation.scala` is a pure grouping of one snapshot's position weights:

```scala
final case class Allocation(byInstrumentType: Map[String, BigDecimal], byCurrency: Map[String, BigDecimal],
                            byExchange: Map[String, BigDecimal], cashWeight: BigDecimal, unpricedWeightUnknown: Int)
object Allocation {
  def of(snapshot: PositionSnapshot): Allocation
  implicit val codecForAllocation: Codec.AsObject[Allocation]
}
```

Every priced position's `weight` is added into three maps, keyed by its own `instrumentType`/
`currency.value`/`exchange`, `"unknown"` for a position missing that field. A priced position is always
mapped, so its type and currency are known; `exchange` is also `None` when no metadata from its
ticker's configured source is stored, and such a position lands in `"unknown"` in the exchange
breakdown only. An unpriced
position (no `weight`) contributes to none of the three - there's nothing to add, its share of
`total` being unknown rather than zero - and is reflected only in `unpricedWeightUnknown`
(`snapshot.unpriced`, carried over as-is). A position of zero weight, a futures contract, adds
nothing either, so its type, currency and exchange are keys only when another position has them.
`cashWeight` is `cash / total` (`0` for a zero total, not a division error) - cash carries no
per-currency breakdown of its own (rule 4 above), so it is never folded into `byCurrency`.

`/positions` and `/allocation` (see [`telegram-commands.md`](telegram-commands.md#positions)) call
`positionsAsOf(accountId, today)` live, unlike `/performance`/`/portfolio` which read the stored
valuation series (`PortfolioValuationStorage`). They do not read the daily snapshots described next
either: every call computes from `AccountOperationStorage`/`InstrumentDirectory`/
`InstrumentStorage`/`PriceHistoryStorage` afresh.

### Portfolio snapshots

```scala
final case class PortfolioSnapshot(holdings: PositionSnapshot, metrics: Map[Period, PortfolioMetrics],
                                   computedAt: ZonedDateTime) {
  def allocation: Allocation   // Allocation.of(holdings)
}

trait PortfolioSnapshotStorage[F[_]] {
  def save(accountId: AccountId, snapshot: PortfolioSnapshot): F[Unit]
}
```

A `PortfolioSnapshot` is one account's portfolio as of `holdings.date`: the holdings, each position
with its `dayReturn` and the snapshot with its `dayChange`; their `allocation`; and the
`PortfolioMetrics` of every `Period` that ends on that date, with no entry for a period whose window
holds no valuation point. `computedAt` is the UTC instant it was built. A position in the holdings
is keyed by its `InstrumentKey`, so two brokers' instruments never collide, and its `quantity` is a
decimal.

`AnalyticsProcessImpl` builds and saves one per account on every run, after it has recomputed and
upserted that account's valuations and before it checks allocation drift:

1. `positionsAsOf(accountId, today)` gives the holdings. They are read once, and the drift check
   works on the same ones.
2. `PortfolioValuationStorage.series(accountId, Period.All.from(today), today)` gives the stored
   series, with the days just upserted in it, and `PortfolioMetrics.byPeriod(points, today)` turns
   it into the figures of each period.
3. `PortfolioSnapshotStorage.save(accountId, snapshot)` stores the result under `today`. A later run
   on the same day replaces that day's snapshot, positions included.

A failed save is logged like any other failure of the account's run: the next account still runs,
and the rest of that account's run, the drift check, waits for the next one. The library only
writes snapshots, for a consumer to read back, for example to show on a dashboard; no command reads
them.

#### Stored JSON form

A consumer that keeps the allocation and the metrics as JSON stores their circe encodings. These
are persisted contracts: renaming a field of `Allocation` or `PortfolioMetrics`, or the token of a
`Period`, breaks stored data. `snapshot.allocation` encodes as

```json
{"byInstrumentType":{"share":0.6},"byCurrency":{"USD":0.6},"byExchange":{"NASDAQ":0.6},"cashWeight":0.4,"unpricedWeightUnknown":1}
```

and `snapshot.metrics` as an object keyed by the token of each period, `1m`, `3m`, `6m`, `1y` or
`all`, whose values are the encoding of `PortfolioMetrics`:

```json
{"1m":{"firstDate":"2026-10-01","lastDate":"2026-11-01","totalReturn":0.05,"timeWeightedReturn":0.04,"moneyWeightedReturn":null,"volatility":0.12,"sharpe":1.5,"maxDrawdown":0.02}}
```

Dates are ISO `yyyy-MM-dd` strings, the figures are fractions as `PortfolioMetrics` describes them,
and `moneyWeightedReturn` is `null` when it has no solution. A period with no figures has no key.
Reading the object back accepts exactly those tokens and fails on any other key.

### Allocation targets, drift and rebalancing

`AllocationTarget` (`analytics/portfolio/AllocationTarget.scala`) is one allocation target,
provided by the consumer through `AllocationTargetStorage`, which the library only reads (see
[`storage-contracts.md`](storage-contracts.md#allocationtargetstoragef_)):

```scala
sealed abstract class Dimension(val value: String) extends StringEnumEntry
object Dimension extends StringEnum[Dimension] {
  case object InstrumentType extends Dimension("instrument_type")
  case object Currency extends Dimension("currency")
  case object Exchange extends Dimension("exchange")
  case object Ticker extends Dimension("ticker")
}

final case class AllocationTarget(id: AllocationTargetId, accountId: AccountId, dimension: Dimension, key: String,
                                  targetPct: BigDecimal, driftThresholdPct: BigDecimal, enabled: Boolean)

trait AllocationTargetStorage[F[_]] { def byAccount(accountId: AccountId): F[List[AllocationTarget]] }   // enabled only, ordered by dimension then key
```

`targetPct`/`driftThresholdPct` are **percentages** (`60` means 60%) - unlike `Allocation`'s own
weight maps, which are 0-1 fractions. `key` is matched exactly against the keys of the matching
`Allocation` breakdown, except that the key of a `Currency` target is first read as a `Currency`
(rule 10 above): targets are entered by hand, and a target entered as `usd` reads the weight of
`USD`. `Drift.key` and `Suggestion.key` keep the key as entered.

`analytics/portfolio/Rebalancer.scala` is pure (no `F[_]`) and reuses `Allocation`/`PositionSnapshot`
directly - it has no storage dependency of its own:

```scala
final case class Drift(dimension: Dimension, key: String, targetPct: BigDecimal, actualPct: BigDecimal,
                       driftPct: BigDecimal, breached: Boolean)
// side: strategy.Side (Buy/Sell) - the same type BacktestEngine/PaperBroker use for a trade's direction.
final case class Suggestion(dimension: Dimension, key: String, side: Side, amount: BigDecimal)

object Rebalancer {
  def drift(allocation: Allocation, snapshot: PositionSnapshot, targets: List[AllocationTarget]): List[Drift]
  def suggest(snapshot: PositionSnapshot, targets: List[AllocationTarget], newCash: Option[BigDecimal]): List[Suggestion]
}
```

Both functions drop disabled targets and preserve `targets`' own order in their result
(`AllocationTargetStorage` already returns only enabled targets, ordered by dimension then key - see
above - but neither function relies on that).

**Actual weight lookup** (`key` matching nothing at all, in any dimension, reads as 0%):

| `dimension` | Actual weight source |
|---|---|
| `InstrumentType` / `Exchange` | The matching `Allocation` breakdown map, by `key` |
| `Currency` | `Allocation.byCurrency`, by `Currency(key).value` (rule 10 above) |
| `Ticker` | `snapshot.positions`' own weights, grouped by `ticker.value` (summed, in the unlikely case two positions share a ticker) - **not** anything in `Allocation`, which has no ticker breakdown |

**`drift`**: `actualPct = actualWeight * 100`; `driftPct = actualPct - targetPct` (percentage
points, signed: positive means overweight, negative underweight); `breached = |driftPct| >
driftThresholdPct` (strictly greater than).

**`suggest`**, always in base currency (`snapshot.currency`):

- **Without `newCash`**: for every target, `actualAmount = actualWeight * snapshot.total` and
  `targetAmount = targetPct% of snapshot.total`; the difference becomes a `Sell` (overweight, down
  to target) or a `Buy` (underweight, up to target), both relative to the *current* total. A target
  already exactly at its amount produces nothing.
- **With `newCash`**: buys only, never sells. Each target's shortfall is `targetPct% of
  (snapshot.total + newCash)` minus `actualWeight * snapshot.total` (the actual amount is *not*
  recomputed against the post-deposit total - the currency currently held in a bucket doesn't
  change just because the pool grew). A target whose shortfall is `<= 0` (already at or above its
  post-deposit target) is excluded entirely rather than turned into a sell. When the deposit covers
  the remaining (underweight) targets' combined shortfall (`newCash >= sum(shortfalls)`), each one
  is bought exactly up to its own post-deposit target amount (`amount = shortfall`) and whatever is
  left of `newCash` is left as cash - no suggestion accounts for it. Otherwise the deposit is spread
  across them in proportion to their shortfall instead: `amount = newCash * shortfall /
  sum(shortfalls)`, so every target narrows its gap by the same fraction but none reaches its
  post-deposit target amount. When every target's shortfall is `<= 0` (or there are no targets),
  `suggest` returns nothing and the whole deposit is left unsuggested.

`/drift` and `/rebalance (cash=<amount>)` (see
[`telegram-commands.md`](telegram-commands.md#drift)) call this pipeline live, the same way
`/positions`/`/allocation` do. `AnalyticsProcessImpl` also calls `Rebalancer.drift` after every
account's daily recompute and [snapshot](#portfolio-snapshots), on the holdings it has just saved,
and dispatches an `AlertKind.AllocationDrift` alert for each breached target - see
[`alerts.md`](alerts.md#allocation-drift-alerts).
