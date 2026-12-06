# Alerts

Package `st.btu.trading.pillar.alerts`. Two independent things get evaluated on every poll of
`AlertProcess` - price-threshold rules (`PriceCrossed`) and live strategy signals
(`StrategyBinding`) - and both flow through the same `AlertDispatcher` guard chain before delivery.

## Alert kinds

```scala
sealed abstract class AlertKind(val value: String) extends StringEnumEntry
object AlertKind extends StringEnum[AlertKind] {
  case object PreTarget extends AlertKind("pre_target")
  case object TargetHit extends AlertKind("target_hit")
  case object StrategyBuy extends AlertKind("strategy_buy")
  case object StrategySell extends AlertKind("strategy_sell")
  case object StrategyPreBuy extends AlertKind("strategy_pre_buy")
  case object StrategyPreSell extends AlertKind("strategy_pre_sell")
  case object System extends AlertKind("system")
  case object AllocationDrift extends AlertKind("allocation_drift")
}
```

`PreTarget`/`TargetHit` come from `PriceCrossed` rules; `StrategyBuy`/`StrategySell`/
`StrategyPreBuy`/`StrategyPreSell` come from `StrategyBinding` live evaluation. `System` is for
infrastructure alerts (sync failures, a crashed process loop, ...) and is the one kind that bypasses
the quiet-hours guard - see [System alerts](#system-alerts) below for who raises it and how.
`AllocationDrift` comes from `AllocationTarget`s - see
[Allocation drift alerts](#allocation-drift-alerts) below.

```scala
final case class Alert(
  ruleKey: String,
  symbol: Option[Ticker],
  kind: AlertKind,
  title: String,
  body: String,
  triggerValue: Option[BigDecimal],
  at: ZonedDateTime
) {
  def dedupHash: String  // SHA-256 hex of symbol|kind|title|body|triggerValue - deliberately excludes ruleKey
}
```

`dedupHash` excludes `ruleKey` on purpose: it is a second, independent dedup layer (on top of the
`(ruleKey, symbol, kind)` cooldown key) that also catches two *different* rules configured to emit
the same notification.

## Rule types

```scala
sealed trait AlertRule {
  def ruleKey: String; def accountId: AccountId; def ticker: Ticker
  def channels: List[String]; def policy: DeliveryPolicy
}

final case class PriceCrossed(
  id: AlertRuleId, accountId: AccountId, ticker: Ticker,
  threshold: BigDecimal, direction: PriceCrossed.Direction,   // Above | Below
  proximity: Option[Proximity], channels: List[String], policy: DeliveryPolicy
) extends AlertRule   // ruleKey = s"price:${id.value}"

final case class StrategyBinding(
  id: StrategyBindingId, accountId: AccountId, strategyId: StrategyId, ticker: Ticker,
  mode: BindingMode,   // Signal | Paper - see "Paper trading" below
  channels: List[String], policy: DeliveryPolicy
) extends AlertRule   // ruleKey = s"binding:${id.value}"

sealed abstract class BindingMode(val value: String) extends StringEnumEntry
object BindingMode extends StringEnum[BindingMode] {
  case object Signal extends BindingMode("signal")   // default - alerts only
  case object Paper extends BindingMode("paper")     // alerts, plus PaperBroker execution
}
```

`StrategyBindingStorage.allEnabled`/`byAccount` are read-only - the consumer provides the bindings
(see [`storage-contracts.md`](storage-contracts.md)), including each binding's `mode`.
`AlertRuleStorage` has three more methods alongside `allEnabledPriceRules`:

```scala
trait AlertRuleStorage[F[_]] {
  def allEnabledPriceRules: F[List[PriceCrossed]]
  def insertPriceRule(rule: NewPriceRule): F[AlertRuleId]
  def delete(accountId: AccountId, id: AlertRuleId): F[Boolean]   // only the account's own rule
  def byAccount(accountId: AccountId): F[List[PriceCrossed]]      // the account's enabled price rules
}

final case class NewPriceRule(
  accountId: AccountId, ticker: Ticker, threshold: BigDecimal, direction: PriceCrossed.Direction,
  proximity: Option[Proximity], channels: List[String],
  cooldown: Option[FiniteDuration],   // None -> DeliveryPolicy.DefaultCooldown
  maxPerDay: Option[Int]              // None -> unlimited
)
```

So a price rule (`PriceCrossed`) can be authored two ways: directly from Telegram via
`/alert price ...`/`/alert delete` (see [`telegram-commands.md`](telegram-commands.md#alert)) or by
the consumer's own tooling writing to the same store - rules created either way are
indistinguishable once persisted, and both flow through the same `AlertProcess`/`AlertDispatcher`
pipeline described below.
`insertPriceRule` never sets `hysteresisPct` or `quietHours` (no command syntax for them yet), so a
Telegram-created rule always gets `DeliveryPolicy`'s default `hysteresisPct` and no quiet hours.

## `DeliveryPolicy` defaults

```scala
final case class DeliveryPolicy(
  cooldown: FiniteDuration = 1.hour,
  hysteresisPct: BigDecimal = BigDecimal("0.5"),
  maxPerDay: Option[Int] = None,
  quietHours: Option[QuietHours] = None
)
```

`hysteresisPct` is a percentage (consistent with `Proximity.Percent`, also a percentage - `0.5`
means 0.5%, not 0.005).

## `Proximity`

```scala
sealed trait Proximity
object Proximity {
  final case class Percent(p: BigDecimal) extends Proximity   // % of the threshold
  final case class Absolute(x: BigDecimal) extends Proximity  // absolute price delta
  final case class Atr(multiplier: BigDecimal, period: Int) extends Proximity  // multiplier * ATR(period)
}
```

Band width per variant, as used by `AlertEngine.evaluatePriceRule`:

| Variant | Band |
|---|---|
| `Percent(p)` | `abs(threshold) * p / 100` |
| `Absolute(x)` | `x` |
| `Atr(multiplier, period)` | `multiplier * ATR(period)` - `None` (no pre-target alert) if the caller didn't supply an ATR value; `AlertProcessImpl` computes it from `PriceHistoryStorage.latestBars(ticker, source, period + 1)` |

### JSON shape (circe, exactly as the code encodes it)

`Proximity`'s codec comes from circe's generic coproduct derivation (`deriveCodec`) with **no**
discriminator field config, so each case wraps its fields in an object keyed by the exact
case-class name:

```json
{"Percent": {"p": 1}}
{"Absolute": {"x": 2.5}}
{"Atr": {"multiplier": 1.5, "period": 14}}
```

This is the literal shape a stored proximity must have: a storage implementation, and any tool that
authors rules directly, must read and write exactly this JSON (for example in a nullable JSON
column). Leave the value out (or store JSON `null`) to disable pre-target alerts for a rule.

## `QuietHours`

```scala
final case class QuietHours(start: LocalTime, end: LocalTime, zone: ZoneId)
```

A daily window, in `zone` local time, during which non-`System` alerts are suppressed. Overnight
windows (`start` after `end`, e.g. 22:00-07:00) wrap past midnight
(`AlertDispatcherImpl.withinQuietHours`: `local >= start || local < end` when `start > end`, else
`local >= start && local < end`).

### JSON shape (circe)

`start`/`end` use circe's built-in `Encoder[LocalTime]`/`Decoder[LocalTime]` (ISO local time,
seconds included when non-zero); `zone` uses circe's built-in `Encoder[ZoneId]`/`Decoder[ZoneId]`
(the zone id string):

```json
{"start": "22:00:00", "end": "07:00:00", "zone": "Europe/Moscow"}
```

## `AlertEngine.evaluatePriceRule` (price-threshold rules)

```scala
object AlertEngine {
  def evaluatePriceRule(
    rule: PriceCrossed,
    previous: Option[Quote],   // the caller (AlertProcess) remembers this per ticker across polls
    current: Quote,
    atr: Option[BigDecimal]
  ): List[Alert]
}
```

Pure function; detecting an actual cross needs the *previous* quote, which `AlertProcessImpl` keeps
in a `Ref[F, Map[Ticker, Quote]]` and updates after every evaluation.

1. **Cross check first**: if `previous` exists and the price crossed the threshold in `direction`
   between `previous` and `current` (`Above`: `previous < threshold <= current`; `Below`:
   `previous > threshold >= current`), emit exactly one `TargetHit` alert - proximity is not
   considered at all in this branch.
2. **Otherwise, proximity check**: only if the rule has a `proximity`, the current price is still
   on the "wrong" side of the threshold (hasn't crossed yet), and `abs(current.price - threshold)`
   is within the configured band, emit one `PreTarget` alert.
3. Otherwise, no alert (empty list) - this is the common case on every poll where nothing
   interesting is happening.

Both alert bodies are plain text, with every number written in its plain digits, without trailing
zeros or an exponent whatever scale it carries, e.g. `"AAPL rose above 300 (now 301.2)"`
(`TargetHit`) and `"AAPL at 298.1, 1.9 away from 300"` (`PreTarget`).

## Guard chain (`AlertDispatcher`)

```scala
trait AlertDispatcher[F[_]] {
  def dispatch(alert: Alert, policy: DeliveryPolicy, channels: List[String]): F[DispatchOutcome]
  def mute(until: Instant): F[Unit]   // suppresses every alert, regardless of rule, until this instant
  def unmute: F[Unit]
}
sealed trait DispatchOutcome
object DispatchOutcome {
  final case class Delivered(channels: List[String]) extends DispatchOutcome
  final case class Suppressed(reason: String) extends DispatchOutcome
}
```

`AlertDispatcherImpl.dispatch` runs six checks **in this exact order**, short-circuiting on the
first suppression; every dispatch (delivered or suppressed) is recorded via
`AlertHistoryStorage.record`:

| # | Guard | `suppressedBy` value | Data source | Applies to |
|---|---|---|---|---|
| 1 | Mute | `"mute"` | in-memory `Ref[F, Option[Instant]]` set by `mute`/`unmute` | every alert |
| 2 | Cooldown | `"cooldown"` | `AlertHistoryStorage.lastDelivered(ruleKey, symbol, kind)` - suppressed if `alert.at` is before `lastDelivered.deliveredAt + policy.cooldown` | every alert except strategy warnings (`StrategyPreBuy`/`StrategyPreSell`), keyed by `(ruleKey, symbol, kind)` |
| 3 | Hysteresis | `"hysteresis"` | in-memory `Ref[F, Map[String, BigDecimal]]` (last delivered `triggerValue` per `ruleKey`) | **only** `PreTarget`/`TargetHit` (threshold-kind) alerts - suppressed if the new `triggerValue` is within `policy.hysteresisPct`% of the last delivered value |
| 4 | Dedup | `"dedup"` | `AlertHistoryStorage.existsDedup(alert.dedupHash, alert.at - policy.cooldown)` | every alert |
| 5 | Daily cap | `"daily_cap"` | `AlertHistoryStorage.deliveredCountSince(ruleKey, startOfLocalDay)` `>= policy.maxPerDay` | every alert, only if `maxPerDay` is set |
| 6 | Quiet hours | `"quiet_hours"` | `policy.quietHours`, evaluated against `alert.at` in the configured zone | every alert **except** `AlertKind.System`, which always bypasses this one guard (every other guard above still applies to it) |

Strategy alerts (`StrategyBuy`/`StrategySell`/`StrategyPreBuy`/`StrategyPreSell`) skip guard 3
entirely (`isThresholdKind` is `false` for them), and strategy warnings skip guard 2 as well:
`LiveStrategyService` paces them itself (see
[Live evaluation](#live-evaluation-and-the-shadow-position-rule) below). A signal fires once per bar,
and a standing warning once per session, then again within it only of the other side, or closer to
its signal and at most half as far. A cooldown would drop such a warning for good, since the live
service does not send it again.

On delivery, `channels.traverse` sends to every named `AlertChannel`; an unknown channel name or a
channel that raises is logged and counted as *not sent* rather than failing the whole dispatch. If
`channels` was non-empty but **none** of them actually sent (every name unknown, or every `send`
raised), the attempt is recorded the same way the six guards above are - `suppressedBy =
Some("delivery_failed")`, `channels = Nil` - and `dispatch` returns
`DispatchOutcome.Suppressed("delivery_failed")` instead of `Delivered`; the hysteresis `Ref` is
*not* updated in this case, so the next attempt is not held back by it. Otherwise, only
threshold-kind alerts with a `triggerValue` update the hysteresis `Ref`. The persisted
`AlertRecord` always has `message = s"${alert.title}: ${alert.body}"`, and `channels = Nil` when
suppressed.

## Channels

```scala
trait AlertChannel[F[_]] { def name: String; def send(alert: Alert): F[Unit] }
```

`TelegramAlertChannel` (`name = "telegram"`) sends via `TgGateway.sendMessage` with legacy
`parse_mode=Markdown`: `*<title>*<space+ticker if present>\n<body>`, with both title and body run
through the same `models.tg.MarkdownSanitizer` the command-reply path uses (`CommandReply
.prepare`): `*`, `` ` ``, `[` and `]` removed, and `_` turned into a space rather than dropped
(legacy Markdown only needs escaping the characters that open a formatting span, and trading-pillar's
own identifiers use `_`, e.g. `strategy_buy`). An `AlertKind.System` alert gets a `SYSTEM: ` prefix ahead of the bold title
(`SYSTEM: *<title>*\n<body>`), so it stands out from ordinary per-symbol/per-strategy alerts in the
chat.

## Live evaluation and the shadow-position rule

```scala
trait LiveStrategyService[F[_]] {
  def evaluate[A](binding: StrategyBinding, strategy: Strategy, now: ZonedDateTime)(
    act: LiveEvaluation => F[A]
  ): F[A]
}

final case class LiveEvaluation(alerts: List[Alert], signals: List[StrategySignal])
```

`LiveStrategyServiceImpl.evaluate`, per binding, per poll, works on a copy of the binding's state and
records it only at the end (step 5):

1. Load `PriceHistoryStorage.latestBars(binding.ticker, marketDataSource.origin.source,
   strategy.warmupBars)` into a `BarHistory`.
2. **onBar path**: if `history.size >= strategy.warmupBars` and there is a latest bar, look up this
   binding's in-memory state (`lastBarDate`, shadow `position`). If `lastBarDate` is already `>=`
   the latest bar's date, **skip** - `onBar` runs for a bar date once per binding, however many
   times the process polls before the next bar closes, unless a poll fails before step 5. Otherwise
   call `strategy.onBar`, work out the new shadow position (see below) and `lastBarDate`, turn any
   `Buy`/`Sell` signal into a `StrategyBuy`/`StrategySell` `Alert` (`Hold` produces none), and keep
   the same bar's `Buy`/`Sell` signals (only - never `Hold`) on `LiveEvaluation.signals`.
3. **Proximity path**: independently (no warmup gate, no once-per-bar-date gate), fetch
   `marketDataSource.latestQuote(binding.ticker)` and `instrumentInfo(binding.ticker)`. With both,
   build a provisional flat `Bar` (`open = high = low = close = quote.price`, `volume = 0`) dated
   with the quote's session: its `asOf` in the exchange's time zone, `InstrumentInfo.timezone`. Call
   `strategy.proximity(ctx, provisionalBar)` with the *current* shadow position and the stored bars
   of earlier sessions only: once the quote's session has closed and its bar is stored, the quote
   takes that bar's place, so the session is not counted twice. A `PreSignal` becomes a
   `StrategyPreBuy`/`StrategyPreSell` `Alert` depending on its `side`, unless it repeats the last
   warning sent: the binding's state keeps that warning's session, side and distance, and a warning
   of the same session and side goes out again only once it is closer to its signal and at most half
   as far. A warning that a guard below holds back, or that no channel delivers, still counts as its
   session's warning. The state lives in memory, so after a restart the session's warning goes out
   again. Proximity never contributes to `LiveEvaluation.signals` - only a closed bar's own onBar
   signals do.
4. `LiveEvaluation.alerts` is the concatenation of both paths' alerts (0, 1 or 2 alerts per binding
   per poll); `LiveEvaluation.signals` carries the onBar path's own signals regardless of whether
   the matching alert is actually delivered or suppressed by a guard below - see
   [Paper trading](#paper-trading) for who consumes it and why.
5. Run `act` on the `LiveEvaluation`, and only once it has succeeded record the new `lastBarDate`,
   shadow position and last warning. A failure anywhere before then, in the quote, the dispatch or
   a paper fill, leaves the state as it was: the next poll evaluates the same bar again, and its
   `act` sees the same signals and alerts a second time. The cooldown and dedup guards hold back a
   buy or sell alert already delivered within the cooldown. A warning already delivered goes out
   again unless its message is unchanged.

### Shadow position

trading-pillar has no visibility into any real brokerage position (that lives entirely in the
consumer app). `LiveStrategyServiceImpl` instead derives a **shadow position purely from this
binding's own live signal history**: flat until a `Buy` alert fires for this binding, then treated
as a 1-share position (at that bar's close) until the next `Sell` alert for the same binding
flattens it again. This shadow position is what `StrategyContext.position` is set to for *both* the
`onBar` and `proximity` calls (with `portfolio = PortfolioView(0, 0)` always, since there is no
cash/equity concept live). It is independent per `binding.ruleKey`, kept in an in-memory
`Ref[F, Map[String, LiveState]]` - it is **not** persisted, so it resets to flat on process restart
regardless of what the strategy's backtest or a real brokerage position would show.

## `AlertProcess`

```scala
trait AlertProcess[F[_]] { def run: Stream[F, Unit] }
final case class AlertProcessConfig(pollInterval: FiniteDuration, rateLimitBackoff: FiniteDuration)
```

Every `pollInterval` (for example `5m`), `AlertProcessImpl`:

- Loads `StrategyBindingStorage.allEnabled` and `AlertRuleStorage.allEnabledPriceRules`.
- Evaluates and dispatches each binding and each rule **independently, with per-item error
  isolation** - one binding whose strategy id isn't registered (logged as a warning) or one rule
  whose quote lookup fails never stops the others in the same batch.
- A `MarketDataError.RateLimited(retryAfter)` while evaluating a price rule logs a warning and
  sleeps `retryAfter` (falling back to `config.rateLimitBackoff`) before the loop continues.
- Mirrors `PriceHistorySyncProcessImpl`: `ProcessContext`/`tofu.WithLocal`, tofu logging, and
  self-restart on an uncaught loop failure - which also raises `process-crashed:alerts` through the
  `SystemAlerts[F]` it now takes as a constructor/`create` parameter (see below).
- After dispatching a binding's alerts, also executes its `LiveEvaluation.signals` through the
  `PaperBroker[F]` it takes as a constructor/`create` parameter, for bindings with `mode == Paper`
  only - see [Paper trading](#paper-trading). Both run as the action `LiveStrategyService.evaluate`
  takes, so a binding whose dispatch or fill fails keeps its bar for the next poll.

## Paper trading

See [`paper-trading.md`](paper-trading.md) for the full contract (`PaperBroker`, `PaperStorage`,
the four reject reasons, the `/paper` command). In short: `AlertProcessImpl.evaluateAndDispatchBinding`
dispatches `LiveEvaluation.alerts` exactly as before, then - independent of the dispatch outcome and
only for a `StrategyBinding` with `mode == BindingMode.Paper` - fetches one quote for the binding's
ticker (only when there is at least one signal to execute, so a `Signal`-mode binding never pays for
it) and calls `PaperBroker.execute(binding, signal, quote, now)` once per signal in
`LiveEvaluation.signals`, logging the resulting `PaperOrder`. Paper executions are **not** subject to
the guard chain below (mute, cooldown, hysteresis, dedup, daily cap, quiet hours) - those guard the
*alert*, not the trade.

## System alerts

Infrastructure-level alerts - process crashes, a market-data source failing repeatedly - as opposed
to the per-symbol/per-strategy alerts above. `SystemAlerts`/`SystemAlertsImpl` and `FailureTracker`/
`FailureTrackerImpl` both live in `alerts/SystemAlerts.scala` and `alerts/FailureTracker.scala`
respectively (trait, impl and `create`/`noop` factory together in one file each):

```scala
trait SystemAlerts[F[_]] {
  def raise(name: String, title: String, body: String): F[Unit]
  def resolve(name: String): F[Unit]   // the condition the alert `name` told of has cleared
}
object SystemAlerts { def noop[F[_]: Applicative]: SystemAlerts[F] }

object SystemAlertsImpl {
  def create[I[_]: Sync, F[_]: Sync](
    dispatcher: AlertDispatcher[F],
    channels: List[String],
    policy: DeliveryPolicy = DeliveryPolicy()   // cooldown 1h, no quiet hours (irrelevant: bypassed anyway)
  )(implicit logs: Logs[I, F]): I[SystemAlerts[F]]
}

trait FailureTracker[F[_]] {
  def failed(key: String): F[Int]      // increments and returns the new consecutive-failure count
  def succeeded(key: String): F[Unit]  // resets the key's count to zero
}
object FailureTrackerImpl {
  def create[I[_]: Sync, F[_]: Sync](implicit logs: Logs[I, F]): I[FailureTracker[F]]
}
```

`SystemAlertsImpl.raise(name, title, body)` builds `Alert(s"system:$name", None, AlertKind.System,
title, body, None, now)` and runs it through the very same `AlertDispatcher.dispatch` every other
alert goes through, with the given `channels` and `policy` - so it gets the full guard chain (mute,
cooldown, dedup, daily cap) **except** quiet hours, which `AlertDispatcherImpl` bypasses for
`AlertKind.System` (see the guard chain table above). `SystemAlerts.noop[F]` is a no-op
implementation (for callers, like `TcsPortfolioSyncProcessImpl`, where a consumer hasn't wired one
up); it never dispatches anything.

`resolve(name)` tells that the condition the alert `name` told of has cleared. `SystemAlertsImpl`
keeps the open alerts in memory, each from the first raise of its name since it last cleared, with
that instant, its title and whether any raise of it was delivered. Resolving one that was delivered
sends the notice `resolved:<name>` (rule key `system:resolved:<name>`), titled `Resolved: <the
alert's title>`, with a body such as `First raised at 2026-12-05T22:00:13Z and resolved at
2026-12-05T22:04:02Z, after 3 minutes.`: both instants in UTC, to the second, and the days, hours
and minutes between. Resolving an alert none of whose raises was delivered, such as one the cooldown
held back, or a name that is not open, sends nothing. The notice is dispatched with no cooldown, so
an earlier notice never holds back the notice of a later delivered alert, while mute still applies;
a notice that no channel could deliver (`delivery_failed`), or whose dispatch failed, leaves its
alert open, so the next `resolve` tries again. A restart forgets the open alerts, so no notice
follows an alert raised before it.

`FailureTrackerImpl` is a plain `Ref[F, Map[String, Int]]`-backed consecutive-failure counter,
in-memory only (resets on process restart, not shared across process instances) - it has no opinion
about *when* to raise anything; that policy lives in the caller.

### Hooks that raise System alerts

| Raised by | `name` | When |
|---|---|---|
| `PriceHistorySyncProcessImpl` | `sync-failed:<ticker>` | The 3rd consecutive `syncSymbol` failure for that ticker (`FailureTracker.failed` reaches exactly 3) - raised once, not on every failure past the 3rd |
| `PriceHistorySyncProcessImpl` | `process-crashed:price-history-sync` | The loop-level `handleErrorWith` catches an otherwise-uncaught exception from a sync batch |
| `CorrectionProcessImpl` | `process-crashed:corrections` | The loop-level `handleErrorWith` catches an otherwise-uncaught exception from a run over the accounts; a failure for one account is logged instead |
| `AlertProcessImpl` | `process-crashed:alerts` | The loop-level `handleErrorWith` catches an otherwise-uncaught exception from an evaluation batch |
| `TcsPortfolioSyncProcessImpl` | `process-crashed:tcs-portfolio-sync:<accountId>` | The loop-level `handleErrorWith` of one account's loop catches an otherwise-uncaught exception, from the sync, from the comparison with what Tinkoff reports, or from recording the account's stored operations again at startup; a failure to read what Tinkoff reports is logged instead. Each account has a loop, and an alert name, of its own |
| `TcsReconciler` | `tcs-reconciliation:<accountId>` | A comparison of the positions and money the account's executed operations leave with what Tinkoff reports it holds finds differences that the previous comparison found too, and they are not the ones raised last. The body names each position by its ticker and FIGI, and each currency, with both amounts |
| `IbkrSyncProcessImpl` | `process-crashed:ibkr-sync:<accountId>` | The same for an Interactive Brokers account's loop, whose exceptions come from the sync, from the reconciliation that follows it, or from recording the account's stored statement rows again at startup |
| `IbkrReconciler` | `ibkr-reconciliation:<accountId>` | The positions the account's recorded operations leave differ from the Open Positions IB reports, and the differences are not the ones raised last. The body names each instrument with its symbol, contract id and both quantities, and never the IB account |
| `IbkrSyncServiceImpl` | `ibkr-corporate-actions:<accountId>` | After the sync of a window with corporate actions, or the rebuild of an account's translations, recorded a corporate action that the library could not read for certain, and the alert has not told of it yet: one that is not interpreted, read by the shape of its legs, a stock dividend without a value, or a spin-off whose parent was not found. The body names each action's id, type and date, IB's description and what the bot did with it, and never the IB account |
| `BinanceSyncProcessImpl` | `process-crashed:binance-sync:<accountId>` | The same for a Binance account's loop, whose exceptions come from the sync, among them a key that can do more than read or that Binance refuses, or from recording the account's stored records again at startup |
| `BinanceSyncServiceImpl` | `binance-unvalued:<accountId>` | A run or the rebuild of an account's translations recorded a record that no one-minute bar could value, and the alert has not told of it yet: a trade or a Convert between two coins that becomes a conversion carrying its cost, or a commission or a network fee paid in a coin that leaves at its cost. The body names each record by its `ref`, and never the key |
| `BinanceReconciler` | `binance-reconciliation:<accountId>` | After a run recorded what it read, the balances of the account's spot and funding wallet differ from what its executed operations leave, and the differences are not the ones raised last. The body names each asset with the amount recorded and the amount Binance reports, in plain digits, and the instant the balances were read, and never the key |

### Hooks that resolve System alerts

| Resolved by | `name` | When |
|---|---|---|
| `ProcessLoop`, the loop of every process above | `process-crashed:<name>` | Every run of the loop that succeeds |
| `PriceHistorySyncProcessImpl` | `sync-failed:<ticker>` | Every successful `syncSymbol` of the ticker |
| `TcsReconciler`, `IbkrReconciler`, `BinanceReconciler` | `tcs-reconciliation:<accountId>`, `ibkr-reconciliation:<accountId>`, `binance-reconciliation:<accountId>` | Every comparison that finds no difference |

`ibkr-corporate-actions` and `binance-unvalued` tell of records that need a look rather than of a
condition that clears, and are never resolved.

`IbkrReconciler` keeps the differences it last raised for each account in memory, so a restart
raises the differences that are still there once more. See [`ibkr.md`](ibkr.md#reconciliation)
for what it compares.
`BinanceReconciler` does the same for the balances of a Binance account; see
[`binance.md`](binance.md#balances-and-the-reconciliation) for what it compares.
`TcsReconciler` does the same for a Tinkoff account. Once the account has caught up,
`TcsPortfolioSyncProcessImpl` reads what Tinkoff reports before a run's sync and compares it after,
every hour: the units of each security and futures contract with the account's positions, and the
money in each currency with its cash, counting what open orders block as held and only the
operations that occurred before the read. A futures contract that has expired is left out, and so
is an option, which Tinkoff reports by an id of its own rather than by FIGI. A
difference is raised once two consecutive comparisons find it, and none is made while Tinkoff is
loading the account's limits.
`BinanceSyncServiceImpl` keeps the records it raised in memory too, so a restart raises the ones
that still stand once more; see [`binance.md`](binance.md#notes).

`PriceHistorySyncProcessImpl.create` and `AlertProcessImpl.create` both take `SystemAlerts[F]` (and
`PriceHistorySyncProcessImpl` also a `FailureTracker[F]`) as required constructor/`create`
parameters. `TcsPortfolioSyncProcessImpl.create`/`.resource` instead have a `SystemAlerts[F]`
overload that defaults it to `SystemAlerts.noop[F]` (a literal default value isn't possible there:
Scala can't see a method's own context-bound implicits, like the `Async[F]` `SystemAlerts.noop[F]`
needs, while elaborating a default for an earlier parameter in the same signature).

## Allocation drift alerts

Unlike every other alert kind above, `AlertKind.AllocationDrift` is not dispatched by `AlertProcess`
on its poll loop - it comes from `processes.AnalyticsProcessImpl`, right after that
process's own daily `PortfolioValuationStorage.upsert` and
[portfolio snapshot](analytics.md#portfolio-snapshots) save for an account:

1. Load the account's `AllocationTargetStorage.byAccount` targets.
2. Take today's `PositionSnapshot` - the holdings the process has just saved in the snapshot, from
   the same pipeline `/positions`/`/allocation` use - and its `Allocation`, and run
   `Rebalancer.drift` - see
   [`analytics.md`](analytics.md#allocation-targets-drift-and-rebalancing) for the drift/
   breach rules.
3. For every **breached** target, dispatch one `Alert` through the very same `AlertDispatcher` -
   and therefore the same six-guard chain above - with:
   - `ruleKey = s"drift:${accountId}:${dimension.value}:${key}"` (so cooldown/dedup/daily-cap are
     scoped per account, per dimension, per key - one target drifting doesn't cool down another),
   - `symbol = None` (a target's `key` isn't always a ticker),
   - `title`/`body` naming the dimension/key and the target/actual/drift percentages,
   - `triggerValue = Some(driftPct)` (not used for hysteresis: `isThresholdKind` only matches
     `PreTarget`/`TargetHit`, so an `AllocationDrift` alert never re-arms on movement - it simply
     re-fires once the cooldown below elapses, as long as the target is still breached),
   - `DeliveryPolicy(cooldown = 1.day)` (the other fields - `hysteresisPct`, `maxPerDay`,
     `quietHours` - stay at their defaults; `hysteresisPct` is moot per the previous point).
4. `AnalyticsProcessImpl.create`'s `channels: List[String]` parameter is every `AllocationDrift`
   alert's delivery target - the same configured channel-name list a consumer would pass to any
   other `DeliveryPolicy`-driven alert.

`/drift` (see [`telegram-commands.md`](telegram-commands.md#drift)) runs the same
`Rebalancer.drift` computation on demand and prints every enabled target, breached or not - it does
not itself dispatch anything through `AlertDispatcher`.

## Commands that touch alerts

`/mute (minutes)`, `/unmute`, `/alerts (n)`, `/alert price ...`/`/alert rules`/`/alert delete <id>`
(rule management), `/drift` (read-only preview of the same drift computation the process alerts
from), `/paper` (the paper-trading account fed by paper-mode bindings, see
[`paper-trading.md`](paper-trading.md)) - see [`telegram-commands.md`](telegram-commands.md).
