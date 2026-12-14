# Storage contracts

Package `st.btu.trading.pillar.storages`. Every trait here is a persistence *contract*;
trading-pillar ships no implementation, so a consumer implements the traits it uses over its own
store. Each section below says which methods the library calls to write data, which data it only
reads (the consumer provides that, for example through operator tooling), and the keys it relies
on.

Each section ends with a suggested relational layout. Its table and column names are a starting
point for an implementer, not a schema the library owns or requires: any store that honours the
method semantics works. In those layouts an `account_id` can reference an `accounts` table, a JSON
value can live in a JSON column or in plain JSON text, and decimal values are best held as
fixed-point decimals rather than floating point (the library itself gives prices to 18 decimal
places).

A stored currency column holds the `value` of a `models.domain.Currency`, and the library reads it
back with `Currency(text)`, which normalises the code: a code stored in lower case (`rub`) reads
back as `RUB`, and `GBp` stays `GBp`. Persist `Currency.value` and read it through `Currency(...)`.

## `AccountStorage[F[_]]`

```scala
trait AccountStorage[F[_]] { def allAccounts: F[List[Account]] }
```

Read-only from trading-pillar's side: `AnalyticsProcess` iterates `allAccounts`, and the consumer
provides the accounts by whatever means it chooses. An `Account` names the `Broker` it is held at,
which decides where its operations come from. A relational implementation could use a table such
as `accounts` with an integer `id` (it maps to `AccountId(value: Int)`), a unique `name`, a
`broker` (`tinkoff` | `ibkr` | `binance`, the `Broker` values) and `created_at`.

## `TcsPortfolioOperationStorage[F[_]]`

```scala
trait TcsPortfolioOperationStorage[F[_]] {
  def lastOperation(accountId: AccountId): F[Option[TcsPortfolioOperation]]
  def operationsByDtRange(accountId: AccountId, since: ZonedDateTime, until: ZonedDateTime): F[Set[TcsPortfolioOperation]]
  def record(records: List[TcsOperationRecord]): F[Unit]
}
```

Tinkoff's own records, as received. Written by the library, via `TcsPortfolioSyncProcess`, through
`record`. A `TcsOperationRecord` pairs a Tinkoff operation with its translations into
`AccountOperation`s (see [`AccountOperationStorage`](#accountoperationstoragef_) below), and
`record` stores them together:

- **The operation** is identified by `(accountId, extId, operationType)`. One not stored yet is
  inserted. One stored already has every other field replaced, `id` aside, so a later state of an
  operation overwrites the earlier one: its `status`, its `quantity` and `quantityRest`, its
  payment. The sync fetches an account's operations of the last days again on every run, so a
  record usually arrives for an operation stored already.
- **The translations** of an operation, one or several, are replaced as a whole. They are the
  account's operations whose `ref` is the operation's `ref` (`TcsPortfolioOperation.ref`, its id
  and type joined with a slash, such as `123/OPERATION_TYPE_BUY`), or that followed by a slash and
  a suffix: `123/OPERATION_TYPE_BUY/RUB` and `123/OPERATION_TYPE_BUY/USD` for the legs of a
  currency conversion. `record` stores the record's translations, each keyed by
  `(accountId, ref)`, and removes the operation's stored translations that are not among them, so
  that a translation the operation no longer produces does not stay: the sync records every stored
  operation again each time it starts, and the translation of an operation can change.
  `TcsPortfolioOperation.owns` tells whether a `ref` belongs to an operation.
- **All in one transaction**: a failure leaves none of it done, neither the operation, nor its
  translations, nor the removal of the stale ones. A relational implementation can group the
  records of a call into batches and run each batch in one transaction.

T-Invest warns that an operation's id can change over time, so an operation that comes back under
a new id is stored again. `protocolVersion` is `TcsFacade.ApiVersion`, the contracts version the
operation was fetched with.

The stored operations are read back through `lastOperation` and `operationsByDtRange` by the sync
alone, which also records every stored operation again with its translation each time it starts.
The portfolio readers, the valuation and tax services and `/export`, read the translations through
[`AccountOperationStorage`](#accountoperationstoragef_) instead. A relational implementation could
use a table such as `tcs_portfolio_operations` with a generated `id`, one column per remaining
`TcsPortfolioOperation` field, and a unique key on `(account_id, ext_id, operation_type)`.

## `IbkrStatementStorage[F[_]]`

```scala
trait IbkrStatementStorage[F[_]] {
  def record(records: List[IbkrRowRecord]): F[Unit]
  def latestReportDate(accountId: AccountId): F[Option[LocalDate]]
  def rows(accountId: AccountId): F[Vector[IbkrStatementRow]]
  def rowsByTransactionIds(accountId: AccountId, section: IbkrSection,
                           ids: Set[IbkrTransactionId]): F[Vector[IbkrStatementRow]]
  def rowsOfSection(accountId: AccountId, section: IbkrSection): F[Vector[IbkrStatementRow]]
  def rowsByIsin(accountId: AccountId, isins: Set[Isin]): F[Vector[IbkrStatementRow]]
}
```

The rows of an Interactive Brokers account's statements, as IB reported them. Written by the
library, via `IbkrSyncProcess`, through `record`. An `IbkrRowRecord` pairs a row with its
translations into `AccountOperation`s (see [`AccountOperationStorage`](#accountoperationstoragef_)
below), and `record` stores both:

- **The row** is identified by `(accountId, section, transactionId)`. One not stored yet is
  inserted. One stored already has its `reportDate` and `attributes` replaced, so a row IB reports
  again, corrected or cancelled, overwrites the earlier one. The sync reads the statements of the
  last days again on every run, so a record usually arrives for a row stored already.
- **The translations** of a row, one or several, are replaced as a whole. They are the account's
  operations whose `ref` is the row's `ref`, or that followed by a slash and a suffix. The row's
  `ref` (`IbkrStatementRow.ref`) is its section's value and its transaction id, such as
  `trade/123456`, and the other operations of the row add a suffix: `trade/123456/commission`,
  `trade/123456/taxes`, `trade/123456/EUR` for a leg of a currency conversion,
  `transfer/789/cash`. `record` stores the record's translations, each keyed by
  `(accountId, ref)`, and removes the row's stored translations that are not among them, so that a
  translation the row no longer produces does not stay: IB reports a row again corrected, and the
  translation of a row can change. `IbkrStatementRow.owns` tells whether a `ref` belongs to a row.
- **All in one transaction**: a failure leaves none of it done, neither the row, nor its
  translations, nor the removal of the stale ones. A relational implementation can group the
  records of a call into batches and run each batch in one transaction. The library records at most
  500 rows per call.

`attributes` holds every attribute of the row's XML element, each name with its value exactly as IB
sent it; a placeholder such as `-` or `N/A` is kept. A French daily charge from Transaction Fees
uses the `cash_transaction` section with its broker ID prefixed by `transaction-tax:`. The raw
`tradeId` stays as IB sent it. The sync reads `rows` at startup to record each stored row with
its translation, and `rowsByTransactionIds` when IB cancels a trade stored earlier. A
window with corporate action rows reads `rowsOfSection` for the corporate action legs stored
earlier, and `rowsByIsin` for the stored rows of any section whose `isin` attribute is exactly one
of the ISINs those legs' descriptions name, which is where the parents of spin-offs are found: a
row with no `isin` attribute is not among them, and the sync never asks with no ISINs.
`latestReportDate` tells it where to resume; the order of `rows`, of `rowsByTransactionIds`, of
`rowsOfSection` and of `rowsByIsin` does not matter. The portfolio readers read the translations
through [`AccountOperationStorage`](#accountoperationstoragef_) instead. A relational
implementation could use a table such as `ibkr_statement_rows` with a generated `id`, `account_id`,
`section` (`trade` | `cash_transaction` | `transfer` | `corporate_action`, the `IbkrSection`
values), `transaction_id`, `report_date`, `attributes` (a JSON object of strings) and `updated_at`,
a unique key on `(account_id, section, transaction_id)` for `record` to conflict on, and an index
on `(account_id, report_date)` for `latestReportDate`; `rowsByIsin` compares the `isin` key of the
JSON object, such as `attributes->>'isin'` in PostgreSQL, which an index on that expression can
serve. For each record, such an implementation upserts the translations on `(account_id, ref)`, and
then deletes, from the account's operations, those whose `ref` equals the row's `ref` or starts with
the row's `ref` and a slash, and that are not among the new ones. Match the prefix literally and not with a pattern: a section's value can contain
an underscore, which `LIKE` reads as a wildcard. PostgreSQL's `starts_with(ref, '<row ref>/')` does
it. See [`ibkr.md`](ibkr.md) for what the rows hold and how they are translated.

## `BinanceRecordStorage[F[_]]`

```scala
trait BinanceRecordStorage[F[_]] {
  def record(records: List[BinanceTranslatedRecord]): F[Unit]
  def latestOccurredAt(accountId: AccountId, source: BinanceSource): F[Option[Instant]]
  def records(accountId: AccountId): F[Vector[BinanceRecord]]
  def lastTradeIds(accountId: AccountId): F[Map[BinanceSymbol, BinanceTradeId]]
}
```

The records of a Binance account's history as Binance reported them. Written by the library, via
`BinanceSyncProcess`, through `record`. A `BinanceTranslatedRecord` pairs a record with its
translations into `AccountOperation`s (see [`AccountOperationStorage`](#accountoperationstoragef_)
below), and `record` stores both:

- **The record** is identified by `(accountId, source, recordId)`. One not stored yet is inserted.
  One stored already has its `occurredAt` and `attributes` replaced, so a record Binance reports
  again, in another state, overwrites the earlier one. The sync reads each source again from a few
  days back on every run, so a record usually arrives for one stored already.
- **The translations** of a record, one or several, are replaced as a whole. They are the account's
  operations whose `ref` is the record's `ref`, or that followed by a slash and a suffix. The
  record's `ref` (`BinanceRecord.ref`) is its source's value and its record id, such as
  `trade/BTCUSDC/28457`, and the other operations of the record add a suffix:
  `trade/BTCUSDC/28457/fee`, `trade/ETHBTC/12/received`, `fiat_buy/P1/deposit`. `record` stores the
  record's translations, each keyed by `(accountId, ref)`, and removes the record's stored
  translations that are not among them, so that a translation the record no longer produces does
  not stay. `BinanceRecord.owns` tells whether a `ref` belongs to a record.
- **All in one transaction**: a failure leaves none of it done, neither the record, nor its
  translations, nor the removal of the stale ones. A relational implementation can group the
  records of a call into batches and run each batch in one transaction. The library records at most
  500 records per call.

`attributes` holds the JSON object Binance sent for the record, every field exactly as Binance
sent it, strings as strings and numbers as the digits sent: a Convert `orderId` exceeds what a
double holds, so a store that parses numbers as doubles loses it. A `dust` record holds the
`userAssetDribbletDetails` of its conversion as a nested list of objects, and its record id is the
conversion's own `transId`, not that of a detail. The sync reads the records back
to translate them again, `records` each time the process starts. `latestOccurredAt` tells it where
to resume a source, and `lastTradeIds` where to resume each pair: the highest `id` among the stored
trades of each `symbol`, both read from `attributes`. The order of `records` does not matter. A
relational implementation could use a table such as `binance_records` with a generated `id`,
`account_id`, `source` (`trade` | `deposit` | `withdrawal` | `fiat_deposit` | `fiat_withdrawal` |
`fiat_buy` | `fiat_sell` | `convert` | `dust` | `dividend`, the `BinanceSource` values), `record_id`, `occurred_at`,
`attributes` (a JSON object) and `updated_at`, a unique key on `(account_id, source, record_id)` for
`record` to conflict on, and an index on `(account_id, occurred_at)` for `latestOccurredAt`;
`lastTradeIds` groups the stored trades by `attributes->>'symbol'` and takes the maximum of
`(attributes->>'id')::bigint` in PostgreSQL. For each record, such an implementation upserts the
translations on `(account_id, ref)`, and then deletes, from the account's operations, those whose
`ref` equals the record's `ref` or starts with the record's `ref` and a slash, and that are not
among the new ones. Match the prefix literally and not with a pattern: a source's value can
contain an underscore, which `LIKE` reads as a wildcard. PostgreSQL's
`starts_with(ref, '<record ref>/')` does it. See [`binance.md`](binance.md) for what the records
hold and how they are translated.

## `BinancePairStorage[F[_]]`

```scala
trait BinancePairStorage[F[_]] {
  def upsert(pairs: List[BinancePair]): F[Unit]
  def all: F[List[BinancePair]]
}
```

The spot pairs whose trades have been read. A trade names only its symbol, and Binance drops a
delisted pair from its exchange information, so the two assets of each pair are kept to translate a
stored trade again. Written by the library, via `BinanceSyncProcess`, before it records the trades
of the pair (`upsert`); read when the translations are rebuilt (`all`). Pairs are the market's, not
an account's. A relational implementation could use a table such as `binance_pairs` with `symbol`
as its key, `base_asset`, `quote_asset` and `updated_at`, which `upsert` sets.

## `BinanceMinutePriceStorage[F[_]]`

```scala
trait BinanceMinutePriceStorage[F[_]] {
  def closes(minutes: Set[BinanceMinute]): F[Map[BinanceMinute, BigDecimal]]
  def save(prices: List[BinanceMinutePrice]): F[Unit]
}
```

The closes of the one-minute bars that valued Binance operations: a trade between two coins, and a
fee paid in a coin. The sync stores each close the first time it needs it, so that translating a
record again reads the price it was first translated with, though Binance can no longer serve the
bar. A `BinanceMinute` is a pair and the instant its minute starts. `closes` answers the stored
close of each minute it is asked about that has one; `save` inserts each price, or replaces the one
stored for the same pair and minute, and carries when the close was read. Prices are the market's,
not an account's. A relational implementation could use a table such as `binance_minute_prices`
with a generated `id`, `symbol`, `minute`, `close` as a wide fixed-point decimal, since a coin can
be priced below a cent, and `fetched_at`, and a unique key on `(symbol, minute)` for `save` to
conflict on.

## `AccountOperationStorage[F[_]]`

```scala
trait AccountOperationStorage[F[_]] {
  def operations(accountId: AccountId, since: Instant, until: Instant): F[Vector[AccountOperation]]
}
```

An account's operations in terms shared by every broker. Read-only: each broker's own storage
records its operations together with their translations, so for Tinkoff the translations are
written by `TcsPortfolioOperationStorage.record`, for Interactive Brokers by
`IbkrStatementStorage.record` and for Binance by `BinanceRecordStorage.record`. The valuation, the
tax services, `/export`, the held instruments service and the reconciliations of Interactive Brokers,
Binance and Tinkoff accounts read this port, and nothing else, for an account's operations: only executed operations
count towards positions, cash and tax, and `/export operations` lists the operations of every
state.

`operations` returns the operations that occurred from `since` (inclusive) until `until`
(exclusive), oldest first, and in `ref` order among those at the same instant.

`AccountOperationStorage.RetainedHistory` adds `operationsBefore(accountId, until)`. It returns
the account's full retained history before `until`, in the same order. Disposal reporting uses
this history to recover earlier transfers, acquisitions and corporate actions.

An `AccountOperation` names the broker's record it was translated from through its `ref`, which
is unique within the account and built from the raw record's own key (for Tinkoff, the operation's
id and type, joined with a slash; for Interactive Brokers, the row's section and transaction id,
such as `trade/123456`, with a suffix such as `/commission` for the operations beyond the first; for
Binance, the record's source and record id, such as `trade/BTCUSDC/28457`, with a suffix such as
`/fee`). One raw record can give several operations, never the reverse.
`kind`, `state`, `instrument.broker` and `brokerType` are persisted by their string values (the
`value` of `OperationKind`, `OperationState` and `Broker`; `brokerType` is the broker's own name
for the operation). The kind `reward` is units of an instrument, or cash, received as income outside
a trade, such as a distribution or an airdrop: with an instrument its `quantity` is the units
received and its `price` their market value per unit where it is known, and without one its
`amount` is the cash received. The kind `repo_income` records cash income transferred or
reimbursed under a REPO transaction, separately from dividends and interest. The kind `variation_margin` is the settlement into cash of a futures
position's gain or loss: its `amount` is the cash credited (positive) or debited (negative), its
`quantity` is zero, and it names the contract as its instrument where the broker says which one. The
buy or sell of a futures contract has an `amount` of zero, so the margin carries the whole gain or
loss. A relational implementation could use a table such as `account_operations`
with a generated `id`, `account_id`, `ref`, `kind`, `state`, `occurred_at`, a nullable
`instrument_broker` and `instrument_id` that are both null or both set, `quantity`, a nullable
`price`, `amount`, `currency`, `broker_type`, a nullable `group_ref` (the value of the
operation's `OperationGroup`, the broker's id for an event several operations belong to, such as the
legs of a corporate action) and `updated_at`, a unique key on `(account_id, ref)` and an index on
`(account_id, occurred_at)`. Quantities and amounts are best held as wide fixed-point decimals,
since coins have many decimal places: a `quantity` is read back with the scale of its column, which
the readers print without the trailing zeros.

## `PriceHistoryStorage[F[_]]`

```scala
trait PriceHistoryStorage[F[_]] {
  def lastBarDate(ticker: Ticker, source: Source): F[Option[LocalDate]]
  def bars(ticker: Ticker, source: Source, from: LocalDate, to: LocalDate): F[List[Bar]]
  def latestBars(ticker: Ticker, source: Source, limit: Int): F[List[Bar]]   // chronological
  def upsertBars(bars: List[Bar]): F[Int]
}
```

Written by the library: `PriceHistorySyncService` (driven by `PriceHistorySyncProcess`) calls
`upsertBars`, which must be keyed on `(ticker, date, source)` so the overlap days re-fetched on
every sync replace bars instead of duplicating them; bars from different sources for the same
ticker and date coexist. Read by `BacktestService`, `LiveStrategyService`, `AlertProcess`'s ATR
lookups and the valuation, tax and analysis services. A relational implementation could use a table
such as `price_history` with `symbol`, `date`, `source` (`yahoo` | `tinkoff` | `binance`, the
`Source` values), `open`, `high`, `low`, `close`, `adj_close`, `volume` and a unique key on
`(symbol, date, source)`. The five price columns are fixed-point decimals with 18 decimal places,
since a coin can be priced far below a cent and the library keeps every digit of a price it reads.

`PriceHistoryStorage.WithPrecedingBar` adds `barsWithPrecedingBar(ticker, source, from, to)`.
It returns the inclusive range and the latest available bar strictly before `from`, in date order.
Every bar comes from the requested ticker and source. Tax reporting uses the preceding close
when a disposal date at the range boundary falls between trading days.

`PriceHistoryStorage.WithOrigin` extends this port with origin-specific latest-date and range reads
and an origin-specific upsert. An origin is the adapter's `SourceSetting`, including its resolved
Tinkoff board or Yahoo symbol. The range includes the latest earlier bar and the inclusive window,
excluding bars recorded under another or unknown origin. An origin-aware sync records the adapter's
origin with every fetched bar and resumes only from bars at that origin.

## `InstrumentStorage[F[_]]`

```scala
trait InstrumentStorage[F[_]] {
  def find(ticker: Ticker): F[Option[InstrumentInfo]]
  def upsert(info: InstrumentInfo): F[Unit]
}
```

Written by the library: `PriceHistorySyncService` calls `upsert`, refreshing a ticker's metadata
when it is missing, stale, or was read under an origin other than the one being synced - see
[`market-data.md`](market-data.md). Metadata is keyed by ticker, not FIGI, because Yahoo has no
FIGIs; `figi` is an optional Tinkoff cross-reference that nothing looks up by. `origin` says which
setting the row was read under: the source, since two sources can describe one ticker differently
(in another currency, say), and what that source looked the ticker up by, the Tinkoff board or the
Yahoo symbol, since a board or a symbol can describe it differently too. The sync also reads `find`
to compare that origin with the adapter's, and refetches the ticker's whole window when they differ.
The portfolio valuation pipeline reads it through `find` for a position's price currency and uses a
row only when its origin's source is the ticker's configured one (see
[`analytics.md`](analytics.md#portfolio-valuation)); resolving an instrument a broker knows to a
ticker is the job of `InstrumentDirectory`, backed by `BrokerInstrumentStorage` below. A relational
implementation could use a table such as `instrument_metadata` with the ticker (`symbol`) as
primary key, `source` (`yahoo` | `tinkoff` | `binance`, the `Source` values), a nullable
`class_code` (the board; null unless the origin is a Tinkoff board), a nullable `yahoo_symbol` (the
Yahoo symbol; null unless the origin is Yahoo under a symbol), `name`, `instrument_type`,
`currency`, `exchange`, `timezone`, a nullable `figi` and `updated_at`.

`InstrumentInfo.origin` maps to those columns as follows, and back:

| `origin` | `source` | `class_code` | `yahoo_symbol` |
|---|---|---|---|
| `SourceSetting.Yahoo(None)` | `yahoo` | NULL | NULL |
| `SourceSetting.Yahoo(Some(symbol))` | `yahoo` | NULL | `symbol` |
| `SourceSetting.Tinkoff(Some(board))` | `tinkoff` | `board` | NULL |
| `SourceSetting.Tinkoff(None)` | `tinkoff` | NULL | NULL |
| `SourceSetting.Binance` | `binance` | NULL | NULL |

The sync compares the whole origin with the adapter's. A Tinkoff adapter always reports a board, so
a `tinkoff` row with no `class_code` never matches: the next sync of its ticker refetches the window
once and rewrites the row. A `yahoo` row matches only when its `yahoo_symbol` is the symbol the
ticker's setting names, so adding, changing or dropping that symbol refetches the window once.

## `WatchlistStorage[F[_]]`

```scala
trait WatchlistStorage[F[_]] {
  def allEnabled: F[List[WatchlistItem]]
  def byAccount(accountId: AccountId): F[List[WatchlistItem]]
  def add(item: WatchlistItem): F[Unit]
  def remove(accountId: AccountId, ticker: Ticker): F[Boolean]   // true if a row was removed
}
```

Written by the library through `add` and `remove`, which back the `/watchlist add` and
`/watchlist rm` Telegram commands, and through `add` again for the instruments an account holds (see
[`market-data.md`](market-data.md#held-instruments-on-the-watchlist)), which the price-history sync
puts on the watchlist at the start of every cycle. The consumer can also manage items by other means
(for example operator tooling, including switching one off with `enabled`), since the library
re-reads the watchlist on every sync. `allEnabled` drives `PriceHistorySyncProcess`; `byAccount`
backs `/watchlist` and the commands that read the account's tickers, and tells the held instruments
service which tickers an account has, so it lists every item of the account, disabled ones
included. That service calls `add` only for a ticker the account has no item for, since an `add`
for a ticker that has one may re-enable it. A watchlist item does not say where its ticker's
data comes from - that is a setting of the ticker, see `TickerSourceStorage` below. A relational
implementation could use a table such as `watchlist_items` with `account_id`, `symbol`, `enabled`
(default true), a nullable `note`, `created_at` and a unique key on `(account_id, symbol)`.

## `DividendStorage[F[_]]`

```scala
trait DividendStorage[F[_]] {
  def upsert(events: List[DividendEvent]): F[Int]
  def byTicker(ticker: Ticker, source: Source, from: LocalDate, to: LocalDate): F[List[DividendEvent]]
  def upcoming(tickers: List[SourcedTicker], from: LocalDate): F[List[DividendEvent]]   // exDate >= from
}
```

Written by the library: `PriceHistorySyncServiceImpl.syncSymbol` calls `upsert`, which must be keyed
on `(ticker, exDate, source)` so the overlap window re-fetched on every sync replaces events instead
of duplicating them - see [`market-data.md`](market-data.md#dividends). Events of different sources
for one ticker coexist, so a read names the source: `byTicker` takes it, and `upcoming` takes each
ticker paired with the one source to read it from (`SourcedTicker`). Read for `/dividends` (see
[`telegram-commands.md`](telegram-commands.md)), the analysis service and `/export`, each ticker
from the source it is configured to use. A relational implementation could use a table such as
`dividends` with `symbol`, `ex_date`, `source`, `amount`, a nullable `currency`, `updated_at` and a
unique key on `(symbol, ex_date, source)`; a read filters on `source` as well as `symbol`.

## `TickerSourceStorage[F[_]]`

```scala
trait TickerSourceStorage[F[_]] {
  def find(ticker: Ticker): F[Option[TickerSource]]
  def all: F[List[TickerSource]]
  def upsert(entry: TickerSource): F[Unit]
  def delete(ticker: Ticker): F[Boolean]   // true if a setting was removed
}
```

The per-ticker source settings. Read by the library: `MarketDataSourcesImpl` calls `find` on every
lookup, and a ticker with no setting uses the router's default (see
[`market-data.md`](market-data.md#routing-multiple-sources-marketdatasources)); `/source` lists the
settings through `all`. Written by the library: `/source` and `/watchlist add` call `upsert`, and
`/source SYM default` calls `delete`; the held instruments service calls `upsert` for a held ticker
that has no setting. The consumer can also manage settings by other means, since the library
re-reads them on every lookup. A relational implementation could use a table such as
`ticker_sources` with the ticker (`symbol`) as primary key, `source` (`yahoo` | `tinkoff` |
`binance`, the `Source` values), a nullable `class_code` that only a `tinkoff` row may set (a
`SourceSetting.Tinkoff` with no board stores NULL), a nullable `yahoo_symbol` that only a `yahoo` row
may set (a `SourceSetting.Yahoo` with no symbol, which looks the ticker up as given, stores NULL) and
`updated_at`. A `binance` row, which `SourceSetting.Binance` stores, has neither a board nor a
symbol.

## `BrokerInstrumentStorage[F[_]]`

```scala
trait BrokerInstrumentStorage[F[_]] {
  def find(instrument: InstrumentKey): F[Option[BrokerInstrument]]
  def upsert(instrument: BrokerInstrument): F[Unit]
}
```

Broker reference data keyed by an `InstrumentKey`, the broker and the id that broker gives the
instrument. Read and written by the library through `TcsInstrumentDirectory`, which answers a key
from `find` when it can and otherwise fetches it from the broker and stores it with `upsert`, so an
instrument the broker knows is fetched once, except a futures contract, whose record the directory
fetches again once a day and stores with `upsert` - see
[`market-data.md`](market-data.md#instrument-directory-instrumentdirectory). Interactive Brokers
has no lookup call: the statement sync writes the instruments each statement describes with
`upsert`, and a `StoredInstrumentDirectory` answers from `find` alone. The reconciliation of an
Interactive Brokers account's positions reads `find` too, for the symbol of a contract that IB does
not report, and so does that of a Tinkoff account, for an instrument's ticker and whether a futures
contract has expired. Binance has no lookup of a coin by its code either: the sync writes a record for each
coin its translations name, and `StoredInstrumentDirectory` answers from `find` alone. The
`broker` is stored as the `value` of a `Broker`, and the `instrument.id` is the broker's own, a
FIGI for Tinkoff, a contract id for Interactive Brokers and an asset code, such as `BTC`, for
Binance. A
relational implementation could use a table such as `broker_instruments` with a generated `id`, the
broker (`broker`) and the instrument id (`instrument_id`), `ticker`, a nullable `class_code` (the
board, for a broker that has one), `name`, `instrument_type`, `currency` and `updated_at`, and a
unique key on `(broker, instrument_id)` for `upsert` to conflict on.

`futureTerms` is stored in five nullable columns: `underlying`, `last_trade_date`, `expiration_date`,
`price_step` and `price_step_value` (a fixed-point decimal with 18 places). They are all set or all
`NULL`, each price is above zero when set and the underlying is not empty. Only a Tinkoff futures
record has them, so the records of Interactive Brokers and of Binance carry none. A future without
terms, because the broker gave none, is stored with the columns `NULL` and is still a future: the
directory asks again once the record is a day old. `updated_at` is the time of the last answer from
the broker, whether or not the answer changed the terms.

## `BacktestRunStorage[F[_]]`

```scala
trait BacktestRunStorage[F[_]] {
  def save(result: BacktestResult, createdAt: ZonedDateTime): F[BacktestRunId]
  def get(id: BacktestRunId): F[Option[BacktestRun]]
  def recent(limit: Int): F[List[BacktestRun]]
}
```

Written by the library: `BacktestService.run`, `runStrategy` and `runPortfolio` call `save` (so every
`/backtest` is recorded), and `get`/`recent` read runs back. The JSON layout is documented exactly in
[`backtesting.md`](backtesting.md#persistence-and-json-layout). A relational implementation could use
a table such as `backtest_runs` with a generated `id` (returned by `save`), `strategy_id`, `symbol`,
`date_from`, `date_to`, `created_at` and the JSON values `parameters`, `config`, `metrics`,
`trade_log` and `equity_curve`.

## `StrategyBindingStorage[F[_]]`

```scala
trait StrategyBindingStorage[F[_]] {
  def allEnabled: F[List[StrategyBinding]]
  def byAccount(accountId: AccountId): F[List[StrategyBinding]]
}
```

**No write method on this trait by design.** The consumer provides the bindings, for example through
operator tooling, and trading-pillar (`AlertProcess`) only ever reads them, including each binding's
`mode` (`signal` or `paper`; see [`alerts.md`](alerts.md#rule-types) and
[`paper-trading.md`](paper-trading.md#binding-mode)). A relational implementation could use a table
such as `strategy_bindings` with a generated `id`, `account_id`, `strategy_id`, `symbol`, `mode`
(`signal` | `paper`, defaulting to `signal` so a binding only alerts unless paper mode is chosen),
`channels` (a JSON array of channel names), `enabled`, nullable `cooldown_seconds`, `max_per_day` and
`quiet_hours` (JSON, see [`alerts.md`](alerts.md#quiethours)), `created_at` and a unique key on
`(account_id, strategy_id, symbol)`.

## `AlertRuleStorage[F[_]]`

```scala
trait AlertRuleStorage[F[_]] {
  def allEnabledPriceRules: F[List[PriceCrossed]]

  // Row-authoring methods backing /alert (services.commands.AlertRuleHandler): rows created
  // this way are indistinguishable, once persisted, from ones authored by other means.
  def insertPriceRule(rule: NewPriceRule): F[AlertRuleId]
  def delete(accountId: AccountId, id: AlertRuleId): F[Boolean]   // only if owned by accountId
  def byAccount(accountId: AccountId): F[List[PriceCrossed]]      // this account's enabled rules
}
```

Written by the library through `insertPriceRule` and `delete` (with `byAccount` listing an account's
rules), which back the `/alert price|rules|delete` Telegram command - see
[`telegram-commands.md`](telegram-commands.md#alert) - and read by `AlertProcess` through
`allEnabledPriceRules`. As with the watchlist, the consumer can author rules by other means too (for
example operator tooling). `allEnabledPriceRules` returns only enabled price-threshold rules
(`PriceCrossed`).

A relational implementation could use a table such as `alert_rules` with a generated `id`,
`account_id`, `rule_type` (`price_crossed`, the only type the library reads), `symbol`, `parameters`
(JSON, e.g. `{"threshold": 150.5, "direction": "above"}` - this shape belongs to the storage
implementation, not to a trading-pillar codec), `channels` (a JSON array), a nullable `proximity`
(JSON, see [`alerts.md`](alerts.md#proximity)), nullable `cooldown_seconds`, `hysteresis_pct`,
`max_per_day` and `quiet_hours` (JSON), `enabled` and `created_at`. Such an implementation can skip
(and log a warning for) a stored rule whose JSON fails to decode, instead of failing the whole batch.

## `AlertHistoryStorage[F[_]]`

```scala
trait AlertHistoryStorage[F[_]] {
  def lastDelivered(ruleKey: String, ticker: Option[Ticker], kind: AlertKind): F[Option[AlertRecord]]
  def deliveredCountSince(ruleKey: String, since: ZonedDateTime): F[Int]
  def existsDedup(hash: String, since: ZonedDateTime): F[Boolean]
  def record(r: AlertRecord): F[Unit]
  def recent(limit: Int): F[List[AlertRecord]]   // most recent first, delivered and suppressed alike
}
```

Written by the library: `AlertDispatcherImpl.dispatch` calls `record` for every attempt, delivered
or suppressed. Read by every guard that looks at history (`lastDelivered`, `deliveredCountSince` and
`existsDedup`; see [`alerts.md`](alerts.md#guard-chain-alertdispatcher)) and by `/alerts` (`recent`).
A relational implementation could use a table such as `alert_history` with `rule_key`, a nullable
`symbol`, `kind`, `dedup_hash`, `message`, `triggered_at`, a nullable `suppressed_by` and
`channels_sent` (JSON), plus indexes on `(rule_key, symbol, kind, triggered_at)` and
`(dedup_hash, triggered_at)` so both guard lookups are index-backed.

## `PortfolioValuationStorage[F[_]]`

```scala
trait PortfolioValuationStorage[F[_]] {
  def upsert(accountId: AccountId, currency: Currency, points: Vector[ValuationPoint]): F[Int]
  def series(accountId: AccountId, from: LocalDate, to: LocalDate): F[Vector[ValuationPoint]]   // chronological
  def latest(accountId: AccountId): F[Option[ValuationPoint]]
}
```

Written by the library: `AnalyticsProcess` calls `upsert`, keyed on `(account, date)` so recomputing
a day replaces its point. Read by `/performance`, `/portfolio` and `/export` - see
[`telegram-commands.md`](telegram-commands.md#performance) and
[`analytics.md`](analytics.md#portfolio-valuation). A relational implementation could use a table
such as `portfolio_valuations` with `account_id`, `date`, `value`, `invested`, `cash_flow`,
`currency`, `updated_at` and a unique key on `(account_id, date)`.

## `PortfolioSnapshotStorage[F[_]]`

```scala
trait PortfolioSnapshotStorage[F[_]] {
  def save(accountId: AccountId, snapshot: PortfolioSnapshot): F[Unit]
}
```

Written by the library: `AnalyticsProcess` calls `save` once per account on every run, after it has
upserted the account's valuations - see [`analytics.md`](analytics.md#portfolio-snapshots). A
snapshot is keyed on `(account, snapshot.holdings.date)`: saving replaces whatever is stored for that
account and date, positions included, and stores all of it or, on failure, none. The library never
reads snapshots back; the consumer does, for example to show them on a dashboard.

A relational implementation could use two tables, and save in one transaction:

- `portfolio_snapshots` with a generated `id`, `account_id`, `date`, `computed_at`, `currency`,
  `cash`, `total`, `day_change`, `unpriced`, `allocation` and `metrics`, and a unique key on
  `(account_id, date)`. The last two are JSON: `allocation` the circe encoding of
  `snapshot.allocation` and `metrics` that of `snapshot.metrics`, both exactly as
  [`analytics.md`](analytics.md#stored-json-form) lays them out.
- `portfolio_snapshot_positions` with `snapshot_id` (the snapshot's `id`), `instrument_broker` (the
  `value` of the position's `Broker`) and `instrument_id`, which together are the position's
  `InstrumentKey`, `ticker`, `name`, `instrument_type`, `currency`, `exchange`, `source` (`yahoo` |
  `tinkoff` | `binance`, the `Source` values), `quantity`, `price`, `price_date`, `value`, `weight`,
  `day_return`
  and a unique key on `(snapshot_id, instrument_broker, instrument_id)`, and for a futures contract
  a nullable `point_value` and `exposure` (the amount of `FutureExposure.Known`, in the snapshot's
  currency, with the scale of `value`). `Known` stores both, `Unpriced` the point value alone and
  `TermsUnknown` neither, so a stored future without terms reads back like a position that is no
  future; a consumer that must tell them apart keeps the instrument type, which is `futures` for
  either. Every column but the two
  that name the instrument and `quantity` is nullable: an instrument the directory does not know has
  no ticker, name, type, currency, exchange or source, and a position with no close or exchange
  rate has no price, value, weight or day return. `quantity` is a decimal wide enough for coins,
  since a position can be a fraction of a unit, and `price` is a fixed-point decimal with 18
  decimal places, since a coin can be priced far below a cent. `price_date` is the nullable
  exchange-local date of the stored close, carried beside `price` even when it predates the
  snapshot by several days.

Saving replaces the day's `portfolio_snapshots` row and its positions in one transaction, so a
reader never sees a snapshot with the positions of another run.

## `AllocationTargetStorage[F[_]]`

```scala
trait AllocationTargetStorage[F[_]] {
  def byAccount(accountId: AccountId): F[List[AllocationTarget]]   // enabled only, ordered by dimension then key
}
```

No write method, same as `StrategyBindingStorage`: the consumer provides the targets, for example
through operator tooling, and trading-pillar (`Rebalancer`, via
`DriftHandler`/`RebalanceHandler`/`AnalyticsProcessImpl`) only ever reads them. Backs `/drift`,
`/rebalance` and the `AllocationDrift` alert hook - see
[`analytics.md`](analytics.md#allocation-targets-drift-and-rebalancing) and
[`alerts.md`](alerts.md#allocation-drift-alerts). A relational implementation could use a table such
as `allocation_targets` with a generated `id`, `account_id`, `dimension` (`instrument_type` |
`currency` | `exchange` | `ticker`, the values of `Dimension`), `target_key`, `target_pct` (a
percentage: `60` means 60%), `drift_threshold_pct` (percentage points of tolerated drift, for
example defaulting to 5), `enabled` (default true), `created_at` and a unique key on
`(account_id, dimension, target_key)`.

## `CorporateActionAllocationStorage[F[_]]`

```scala
trait CorporateActionAllocationStorage[F[_]] {
  def byAccount(accountId: AccountId): F[List[CorporateActionAllocation]]
}
```

No write method: the consumer provides the allocations, for example through operator tooling, and
trading-pillar (`TaxServiceImpl`, through `annualReport` and `openLots`) only reads them. An
allocation says what fraction of the cost of a spin-off's parent moves to one of the new
instruments, from the figures the issuer publishes; a broker reports no value for a spin-off, so
without one the new instrument takes none of the cost. See [`tax.md`](tax.md#spin-offs). A
`CorporateActionAllocation` names the spin-off by its group, the `OperationGroup` its operations
share, and the new instrument by its `InstrumentKey`.

A relational implementation could use a table such as `corporate_action_allocations` with a generated
`id`, `account_id`, `group_ref` (the value of the spin-off's `OperationGroup`), `instrument_broker`
and `instrument_id` (the new instrument, which together are its `InstrumentKey`), `cost_fraction` (a
fraction, so `0.2` is a fifth of the cost; a fixed-point decimal), `created_at`, and a unique key on
`(account_id, group_ref, instrument_broker, instrument_id)`. The tax lots keep a fraction within 0
and 1 and scale the fractions of one group down when they add up to more than 1, so a store that
refuses such values loses nothing.

## `TransferDisposalStorage[F[_]]`

`byAccount(accountId)` returns the owner's transfer disposal records for that account, at most one
per operation ref, in no particular order. Each carries the total nonnegative proceeds, currency,
and optional disposal date. The ref survives replacement of the translated operation. A record
applies to an executed `security_out` with an instrument and a negative quantity. The tax service
and watchlist discover exchange rates from the disposals that match eligible transfers.

## `TransferCostStorage[F[_]]`

```scala
trait TransferCostStorage[F[_]] {
  def byAccount(accountId: AccountId): F[List[TransferCost]]
}
```

No write method: the consumer provides the costs, for example through operator tooling, and
trading-pillar (`TaxServiceImpl`, through `annualReport` and `openLots`, and
`HeldInstrumentsServiceImpl`, for the rate tickers of their currencies) only reads them. A
`TransferCost` says what the owner paid for the units that an executed `security_in` brought into
the account, which no broker reports: `ref` is the `ref` of the operation, `cost` the total paid for
all of its units (not a cost per unit, and not negative), `currency` the currency it was paid in,
which the lot keeps, and `acquiredOn`, when it is not the day of the transfer, the day the units were
acquired. Without a cost the lot of a transfer in costs the operation's own price, or nothing. See
[`tax.md`](tax.md#transfers-in-with-an-entered-cost). The tax lots apply a cost at every broker.

A relational implementation could use a table such as `transfer_costs` with a generated `id`,
`account_id`, `operation_ref` (the `ref` of the operation), `cost` (a fixed-point decimal, checked to
be at least zero), `currency`, a nullable `acquired_on` date, `created_at`, and a unique key on
`(account_id, operation_ref)`, so that an operation has at most one cost. The tax lots ignore a cost
whose `ref` names no executed `security_in` of an instrument, so a store that does not check that
when it saves loses nothing.

## `TransferLotOverrideStorage[F[_]]`

```scala
trait TransferLotOverrideStorage[F[_]] {
  def byAccount(accountId: AccountId): F[List[TransferLotOverride]]
}
```

Return the complete reviewed allocations for the account in one consistent read. Each allocation
names the reviewed instrument, the stable refs, quantities and occurrences of its incoming
transfer rows, and its acquisition lots in entry order. The lot order resolves equal acquisition
dates. Save the members and lots atomically, and enforce uniqueness of a member ref within the
account. Keep stable refs and reviewed values so they can be checked after broker retranslation.
The tax service validates the allocations during replay, and the held-instruments service reads
their cost currencies. See [reviewed acquisition lots](tax.md#transfers-with-reviewed-acquisition-lots).

## `CorrectionEntryStorage[F[_]]`

```scala
trait CorrectionEntryStorage[F[_]] {
  def entries(accountId: AccountId): F[List[CorrectionEntry]]
  def recordTranslations(accountId: AccountId, operations: List[AccountOperation]): F[Unit]
}
```

The consumer provides the entries, for example through operator tooling, and trading-pillar
(`CorrectionProcessImpl`, every `CorrectionProcessImpl.Interval` for every account by default) reads
them and records their operations. A `CorrectionEntry` is an event a broker did not report: a
corporate action Tinkoff applied without an operation, or cash its API omits. Its `change` decides
the operations it stands for. A `CorrectionChange.Units`, of a kind of `CorrectionKind.OfUnits`
(`conversion`, `split`, `spinoff` or `removal`), has at least one leg and is one operation for each,
of kind `conversion`, `split`, `spinoff` or `security_out`, sharing the group
`correction:<entry id>`, with the entry's cash on the leg that gives units up with the lowest id. A
`CorrectionChange.Cash`, of a kind of `CorrectionKind.OfCash` (`variation_margin`, `fee`, `tax`,
`repo_income` or `other`), is one operation of its amount, with no instrument. Every operation is executed at the
entry's `effectiveAt`, in its `currency`, with the broker type `correction <kind>`, and its `ref`
starts with `CorrectionEntry.RefPrefix`, `correction:`, as no broker's own ref does.

`recordTranslations` makes the account's operations whose `ref` starts with `correction:` exactly
the ones given: it stores each, replacing a stored operation of the same `(account_id, ref)` in the
store `AccountOperationStorage` reads, and removes the operations of that prefix it is no longer
given, so a deleted entry takes its operations with it. It leaves every other operation as it is.
`entries` fails on a stored entry that fits neither change, such as a kind of cash with legs or a
kind of units without any, rather than leave it out, which would remove its recorded operations.

A relational implementation could use a table such as `correction_entries` with a generated `id`,
`account_id`, `kind` (the `value` of the `CorrectionKind`), `effective_at`, `currency`, `cash` (a
fixed-point decimal, positive when paid to the holder), `description`, `created_at` and
`updated_at`, and `correction_entry_legs` with a generated `id`, `entry_id`, `instrument_id` (the
broker's id of the instrument, the broker being the account's), a signed `quantity`, a nullable
`price`, and a unique key on `(entry_id, instrument_id)`. The checks of an entry belong to the
tooling that saves it, such as units given up within the position held before `effective_at`.

## `PaperStorage[F[_]]`

```scala
trait PaperStorage[F[_]] {
  def account(accountId: AccountId): F[Option[PaperAccount]]
  def insertOrder(order: PaperOrder): F[PaperOrderId]
  def recordFill(order: PaperOrder, cash: BigDecimal, position: Option[PaperPosition]): F[PaperOrderId]
  def positions(accountId: AccountId): F[List[PaperPosition]]
  def recentOrders(accountId: AccountId, limit: Int): F[List[PaperOrder]]   // most recent first
}
```

Three kinds of data (full contract in [`paper-trading.md`](paper-trading.md#paperstoragef_)).
`recordFill` changes all three for one fill, and must record all of it or nothing: a relational
implementation runs its statements in one transaction.

- **Paper accounts**: the consumer provisions a paper account and its starting cash, for example
  through operator tooling; trading-pillar (`PaperBroker`) only reads it through `account` and
  writes the cash balance through `recordFill`, and never creates an account. A relational
  implementation could use a table such as `paper_accounts` keyed by `account_id`, with `cash`,
  `currency` and `updated_at`.
- **Paper orders**: written by the library from `PaperBroker.execute`, through `insertOrder` for a
  rejection and `recordFill` for a fill, append-only - every execution, filled or rejected, is
  recorded. `recentOrders` backs `/paper`'s
  last-5-orders section. A relational implementation could use a table such as `paper_orders` with a
  generated `id`, `account_id`, a nullable `binding_id` (the binding that produced the signal),
  `symbol`, `side` (`buy` | `sell`), `quantity`, `requested_at`, nullable `filled_at`, `fill_price`
  and `commission`, `status` (`pending` | `filled` | `rejected`) and a nullable `reason`.
- **Paper positions**: written by the library, through `recordFill` from `PaperBroker.execute`
  (keyed on `(account, ticker)`), which removes a position once a sell brings it to zero. A
  relational implementation could use a table such as `paper_positions` with `account_id`, `symbol`,
  `quantity`, `average_cost`, `updated_at` and a unique key on `(account_id, symbol)`.

## Summary

| Trait | Suggested table | Library writes | Library reads |
|---|---|---|---|
| `AccountStorage` | `accounts` | none | `allAccounts` |
| `TcsPortfolioOperationStorage` | `tcs_portfolio_operations` (and `account_operations`) | `record` | `lastOperation`, `operationsByDtRange`, for the sync only |
| `IbkrStatementStorage` | `ibkr_statement_rows` (and `account_operations`) | `record` | `latestReportDate`, `rows`, `rowsByTransactionIds`, `rowsOfSection`, `rowsByIsin`, for the sync only |
| `BinanceRecordStorage` | `binance_records` (and `account_operations`) | `record` | `latestOccurredAt`, `records`, `lastTradeIds`, for the sync only |
| `BinancePairStorage` | `binance_pairs` | `upsert` | `all`, for the rebuild only |
| `BinanceMinutePriceStorage` | `binance_minute_prices` | `save` | `closes`, for the sync and the rebuild |
| `AccountOperationStorage` | `account_operations` | none, written by `TcsPortfolioOperationStorage.record`, `IbkrStatementStorage.record`, `BinanceRecordStorage.record` and `CorrectionEntryStorage.recordTranslations` | `operations` |
| `PriceHistoryStorage` | `price_history` | `upsertBars` | `lastBarDate`, `bars`, `latestBars` |
| `InstrumentStorage` | `instrument_metadata` | `upsert` | `find` |
| `WatchlistStorage` | `watchlist_items` | `add`, `remove` | `allEnabled`, `byAccount` |
| `TickerSourceStorage` | `ticker_sources` | `upsert`, `delete` | `find`, `all` |
| `BrokerInstrumentStorage` | `broker_instruments` | `upsert` | `find` |
| `DividendStorage` | `dividends` | `upsert` | `byTicker`, `upcoming` |
| `BacktestRunStorage` | `backtest_runs` | `save` | `get`, `recent` |
| `StrategyBindingStorage` | `strategy_bindings` | none | `allEnabled`, `byAccount` |
| `AlertRuleStorage` | `alert_rules` | `insertPriceRule`, `delete` | `allEnabledPriceRules`, `byAccount` |
| `AlertHistoryStorage` | `alert_history` | `record` | `lastDelivered`, `deliveredCountSince`, `existsDedup`, `recent` |
| `PortfolioValuationStorage` | `portfolio_valuations` | `upsert` | `series`, `latest` |
| `PortfolioSnapshotStorage` | `portfolio_snapshots` / `portfolio_snapshot_positions` | `save` | none |
| `AllocationTargetStorage` | `allocation_targets` | none | `byAccount` |
| `CorporateActionAllocationStorage` | `corporate_action_allocations` | none | `byAccount` |
| `TransferCostStorage` | `transfer_costs` | none | `byAccount` |
| `TransferLotOverrideStorage` | transfer lot overrides, reviewed members and acquisition lots | none | `byAccount` |
| `CorrectionEntryStorage` | `correction_entries` / `correction_entry_legs` (and `account_operations`) | `recordTranslations` | `entries` |
| `PaperStorage` | `paper_accounts` / `paper_orders` / `paper_positions` | `insertOrder`, `recordFill` | `account`, `positions`, `recentOrders` |

A trait with no library write ("none" in the third column) is populated entirely by the consumer,
for example through operator tooling, and the library only reads it. `PaperStorage`'s account is
provisioned the same way: `recordFill` only changes the balance of an account that already exists.
`PortfolioSnapshotStorage` is the reverse: the library only writes it, and the consumer reads the
snapshots back.
