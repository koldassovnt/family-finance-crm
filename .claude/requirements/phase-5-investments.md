# Phase 5 — Investments

Status: **built** (2026-10-08, migration `V9`). Rewritten that day from the
owner's own description of how they want to record investments; the earlier
draft (a shared `Instrument` table, a separate `trades` table, manual price
snapshots, trades that did not move cash) was never built and is superseded
by this document.

Markets (2026-12-08, migration `V15`): a stock trade says which market it
trades on — `US`, `KASE` or `AIX` — instead of the account's currency deciding
it, and a stock may only be bought from an account in the currency its market
quotes it in. See "Markets" below; "Ticker format" and "Currency" changed with it.

Commission and dividend tax (2026-12-12, migration `V16`): a trade can carry
its commission and a dividend its withheld tax, each recorded as its own
`EXPENSE` tied to it. See "Commission and dividend tax" below; this replaces
the earlier rule that a fee is entered as a separate expense by hand.

## Scope

Record what is bought and sold in a broker or crypto account, and show what is
held and what it cost. What a holding is worth today comes from an external
price API — see "Market data" below — and is absent, never guessed, when no
price is known.

## A trade is a transaction

`TRADE` is a fourth transaction type next to `INCOME`, `EXPENSE` and
`TRANSFER`, entered through the same `POST /api/v1/transactions` and stored in
the same `transactions` table. It is not a separate entity. The consequences
are what make this the right shape:

- **A trade moves cash.** Buying debits the account and selling credits it,
  through the same apply/reverse path every other transaction uses, so editing
  or deleting a trade corrects the balance automatically. Money reaches a
  broker account by `TRANSFER`, and leaves it for an asset by `TRADE`.
- **A trade appears in the account's history**, between the transfers that
  funded it, and is readable by a viewer of a shared account like any other row.
- **A trade is not spending.** It is excluded from the monthly summary, from
  budgets and from topics, and carries no category.

### Fields

On top of the common transaction fields, a `TRADE` carries four of its own,
set on a trade and null on everything else (a `CHECK` enforces it), and a
fifth, `market`, set on a stock trade only.

- `tradeSide: enum` — `BUY`, `SELL`, `OPENING`
- `ticker: String` — trimmed, in the format its market requires (see "Ticker
  format"): uppercase for a coin and a `US` stock, the exchange's own spelling
  on KASE and AIX. **There is no instrument table.** Whether it is a stock, an
  ETF, a bond or a coin goes in the transaction's `note`.
- `market: enum` — `US`, `KASE`, `AIX`; null on a coin. See "Markets".
- `quantity: BigDecimal` — `NUMERIC(28,10)`. Fractional on purpose: a crypto
  quantity is rarely whole.
- `unitPrice: BigDecimal` — `NUMERIC(28,10)`, the price of one unit **in the
  account's currency**. Ten decimals because a coin can cost a fraction of a
  cent.

`amount` is **derived**: `quantity × unitPrice`, rounded half-up to four
decimals. It is rejected if supplied, on create and on edit. A trade whose
total rounds to zero is rejected.

### Ticker format

Enforced on create and on edit (400 on `ticker` or `market`). The ticker and
the market together are what match a holding to its price with no instrument
table. The frontend must apply the same rules.

| What | `market` | Format | Example | Where it is accepted |
|------|----------|--------|---------|----------------------|
| A coin | none — rejected if sent | `COIN/CUR`, `CUR` = the account's currency | `GRAM/USD` | any `CRYPTO` or `BROKER` account |
| A US stock | `US` | `SYMBOL.US`, stored uppercase | `VEA.US` | a `BROKER` account in USD |
| A KASE or AIX stock | `KASE`, `AIX` | the exchange's own code: letters, digits, `.`, `_`, `-`, up to 32, **case kept** | `HSBK`, `CORE_KZ`, `CORE.K`, `HSBKb2` | a `BROKER` account in the currency that market quotes it in |

**The `/` is what makes a ticker a coin, not the account's type.** The first
version went by account type, and the first look at live data showed the
owner's coins sitting in an account typed `BROKER` (created before `CRYPTO`
existed): they would have been sent to the stock API and could not have been
renamed. A `CRYPTO` account takes coins only; a `BROKER` account takes both.

The `.US` suffix stays on US tickers (the owner's choice, 2026-12-08), even
though `market` now says the same thing.

**Without a `market`** a stock trade is read by the rules of 2026-10-09, so
the bot and the frontend keep working until they send one: `SYMBOL.EXCHANGE`
in a non-KZT account is `US`, a plain ticker (letters and digits) in a KZT
account is `KASE`. The market so read is stored on the trade, and the currency
rule below still applies. A trade stored before `V15` has a null `market`;
the app reads it the same way (`legacyMarket` in `Tickers.kt`), and
`db/backfill-trade-markets.sql` fills the column in by those rules — a
one-off the owner runs by hand, not a migration.

### Currency

An asset is bought in the currency of the account it is bought from, and
**only from an account in the currency its market quotes it in** (the owner's
rule, 2026-12-08): a USD stock from a USD account, a KZT one from a KZT
account. There is no instrument-to-account conversion. How it is checked:

- `US` is always USD, so a `US` trade needs a USD account (400 on `market`).
- On KASE and AIX each listing has its own currency — KASE quotes `HSBK` in
  KZT and `CORE_KZ` in USD; AIX lists Solidcore twice, `CORE` in USD and
  `CORE.K` in KZT — so the market is **asked when the trade is entered**
  (create, a `PATCH` of `ticker` or `market`, a rename): one free call, see
  "Markets". A different currency is a 400 on `ticker` ("CORE_KZ is quoted in
  USD on KASE: buy it from a USD account"), and so is a ticker the market does
  not list, which catches typos. The market's own spelling is what is stored,
  so `hsbkb2` is saved as `HSBKb2`.
- **If the market cannot be asked** (down, timed out, changed its answer) the
  trade is accepted as written: these endpoints must never block anything. A
  listing whose currency the market leaves blank is accepted too.
- A coin is quoted in the account's currency by its spelling, as before.

`exchangeRate` is the existing transaction field with its existing meaning —
KZT per 1 unit of the account's currency — and the existing rule: required for
a non-KZT account, 1 for a KZT one. So every trade records what it cost in KZT
at the time (`amountKzt`).

### Markets

| `market` | What | Price from | Currency |
|----------|------|-----------|----------|
| `US` | US exchanges (NYSE, NASDAQ, AMEX) | API Ninjas, under its daily cap | USD |
| `KASE` | Kazakhstan Stock Exchange | kase.kz — see "KASE" | per listing |
| `AIX` | Astana International Exchange | AIX's market-watch backend — see "AIX" | per listing |

`GET /api/v1/market-data/markets` lists them for the trade form's picker, as
`{code, name, currency}`; `currency` is set only where it is fixed (`USD` for
`US`), so the form can offer `US` to USD accounts only. The list is code, not
data: each market needs its own price source, so a new one is a new enum
value with its client.

A ticker can trade on two markets (`HSBK` is on KASE and AIX), so prices are
kept per market (`market_quotes.market`), and a holding is one per account,
**market** and ticker. A sale must come from the holding on its own market.

### Accounts

- A `TRADE` is only valid on an account of type `BROKER` or `CRYPTO`.
  `CRYPTO` is a new account type for an exchange or wallet; it behaves like
  `BROKER` in every respect.
- Account currencies stay three letters, so a crypto account holding a
  stablecoin is recorded as `USD`.
- A broker or crypto account's operation form offers Income, Expense,
  Transfer and Trade. A dividend is an `INCOME` on the account it lands in,
  and a broker fee is an `EXPENSE` there, each with a category the owner
  creates (the backend seeds none). A trade's commission and a dividend's tax
  can be entered on the trade or the dividend itself, which records the
  `EXPENSE` for them — see "Commission and dividend tax". (Until 2026-11-19
  the form offered only Transfer and Trade; the backend always accepted both
  types here.) `reconcile` works as on any account.

### The three sides

- `BUY` — debits the account by `amount`.
- `SELL` — credits the account by `amount`. Rejected when `quantity` exceeds
  what the account holds of that ticker.
- `OPENING` — an asset **already held before tracking began**. It counts toward
  the holding at the price entered, and moves **no cash**, because that cash
  left before the ledger started. This is how existing ETFs and crypto are
  brought in: one `OPENING` per ticker per account, with the quantity held and
  the average price paid. `occurredOn` may be any past date.

### Editing and deleting

- `PATCH` accepts `ticker`, `market`, `quantity`, `unitPrice`, `exchangeRate`,
  `occurredOn` and `note`. A changed quantity or price re-derives `amount` and
  re-applies the balance difference. A changed ticker or market re-checks both,
  asking the market again. Type, side and account are immutable — delete and
  recreate.
- A correction or a delete that would leave **more of a ticker sold than
  bought** in the account is a `409`: the sale's cash would otherwise stay in
  the balance with nothing sold. Correct or delete the sale first.
- The trade fields, `market` included, are rejected on any transaction that
  is not a `TRADE`.

## Commission and dividend tax

Decided with the owner on 2026-12-12, one question at a time. Until then a
fee was an `EXPENSE` the owner entered separately by hand; now the form takes
it with the trade or the dividend, and the backend records that `EXPENSE`.

### What is entered

- **`commission` on a `BUY` or `SELL`**, optional, in the account's currency.
  - On a **stock** it is **per share**: the expense is `commission × quantity`.
    10 shares at a commission of 0.5 is an expense of 5.
  - On a **coin** (a ticker with `/`, in any account) it is the **total** for
    the trade. Told apart by the ticker, as everywhere else, not by account type.
  - Rejected on an `OPENING`, which moves no cash.
- **`tax` on an `INCOME` in a `BROKER` account**, optional, an amount (not a
  percentage) in the account's currency. The `INCOME`'s `amount` is the
  **gross** dividend; the tax may not exceed it. Rejected on any other type,
  and on an `INCOME` in any other account type — there are no dividends on
  crypto.
- **`commissionCategoryId` / `taxCategoryId`**, optional: one of the owner's
  `EXPENSE` categories for the recorded expense. Left out, the expense is
  uncategorised. Rejected without a commission or tax to go with it.

Zero means none: a `commission` or `tax` of 0 records no expense. Negative is
a 400. The expense amount is rounded to four decimals, and a commission that
rounds to zero is a 400.

### What is recorded

The trade or the dividend as before, plus one `EXPENSE` on the same account
with the commission or tax total, and **the parent's date, currency and
exchange rate**. The expense carries `parent_id`, the transaction it belongs to.

- **Cash:** a `BUY` debits `amount + commission total`, a `SELL` credits
  `amount − commission total`, a dividend leaves `gross − tax` in the account —
  each as the sum of the two transactions, not by changing the parent's
  `amount`.
- **Holdings:** the commission is not part of a holding's cost or average
  price; only the trade's `quantity × unitPrice` is.
- **Reports and budgets:** the expense is an ordinary `EXPENSE`, so it counts
  in the monthly summary, in its category's budget, and in the export. The
  dividend counts as income at its gross.

### Tied to its parent

- **Deleting** the trade or dividend deletes its expense.
- **`PATCH` on the parent** keeps the expense in step: a new `quantity`,
  `commission` or `tax` recomputes it, a new `occurredOn` moves it, a new
  `exchangeRate` re-converts it. Setting `commission` or `tax` to 0 removes the
  expense; setting one where there was none creates it. `commissionCategoryId`
  / `taxCategoryId` on the parent's `PATCH` set or (explicit `null`) clear the
  expense's category.
- **The expense itself** cannot be deleted directly (409), and its `amount`,
  `exchangeRate` and `occurredOn` cannot be changed directly (400): change the
  parent. Its category, note and topic can be edited like any expense's.

Fees recorded by hand as separate expenses before this stay as they are; they
are not linked to anything.

## Holdings

Derived on read from the trades, never stored — the same reasoning as budget
usage and goal progress. One holding per **account, market and ticker**, each
carrying its `market` (null for a coin):

- `quantity` — bought and opening quantities, less sold.
- `cost` / `costKzt` — what the units still held cost, in the account's
  currency and in KZT. KZT cost uses **each purchase's own rate**.
- `averagePrice` / `averagePriceKzt` — cost divided by quantity.

Cost basis is a **weighted average**, replayed oldest first: a sale takes its
share of the cost with it and leaves the average price of what remains
unchanged. Not FIFO — simpler, and adequate without per-lot tax reporting.
Realised gain on a sale is not reported anywhere yet.

A position sold down to nothing is not listed. Holdings of a soft-deleted
account are not listed.

Because `cost` is a sum of amounts already rounded to four decimals, the
average price of a tiny crypto quantity can differ from the price typed in the
last few decimals (61000.4965 rather than 61000.5). Display it rounded.

## Sharing

- `GET /api/v1/accounts/{id}/holdings` is readable by a viewer of a shared
  account: sharing a broker account shares what is in it, as it already shares
  the balance and the history (decided 2026-10-06).
- `GET /api/v1/investments` is **own-only**. An account shared with the caller
  never contributes to it, by the Phase 8 rule that a shared resource adds
  nothing to the viewer's own figures.
- Every write path resolves the account with `getOwnedBy`, as everywhere else.

## API

| Method | Path                              | Purpose |
|--------|-----------------------------------|---------|
| POST   | `/api/v1/transactions`            | record a trade: `type=TRADE`, `accountId`, `tradeSide`, `ticker`, `market` (a stock), `quantity`, `unitPrice`, `exchangeRate` (non-KZT account), optional `commission`, `commissionCategoryId`, `occurredOn`, `note`. A dividend: `type=INCOME` on a `BROKER` account, optional `tax`, `taxCategoryId` |
| PATCH  | `/api/v1/transactions/{id}`       | correct `ticker`, `market`, `quantity`, `unitPrice`, `exchangeRate`, `commission`, `commissionCategoryId`, `occurredOn`, `note`; on a dividend also `tax`, `taxCategoryId` |
| DELETE | `/api/v1/transactions/{id}`       | soft delete; the balance is reversed and holdings recompute |
| GET    | `/api/v1/investments`             | every holding across the caller's own accounts, with totals |
| GET    | `/api/v1/accounts/{id}/holdings`  | the same shape for one account; readable by a viewer |

`TransactionResponse` gained `tradeSide`, `ticker`, `market`, `quantity` and
`unitPrice`, null on anything that is not a trade; `market` is null on a coin
too, and read the old way for a trade stored without one. The XLSX export
gained a `Market` column after `Ticker`.

It also gained `commission` (as entered: per share on a stock, the total on a
coin; null when none), `tax` (null when none) and `parentId` (set only on the
`EXPENSE` recording a commission or tax — the frontend greys out its delete,
amount, rate and date). The export gained `Commission` and `Tax` columns after
`Unit price`.

Both holdings endpoints return:

```json
{
  "holdings": [
    {
      "ticker": "VOO.US", "market": "US",
      "accountId": "…", "accountName": "Freedom USD", "accountType": "BROKER",
      "currency": "USD",
      "quantity": 2,
      "averagePrice": 110, "averagePriceKzt": 55866.67,
      "cost": 220, "costKzt": 111733.33
    }
  ],
  "totalsByCurrency": [{ "currency": "USD", "cost": 220, "costKzt": 111733.33 }],
  "totalCostKzt": 111733.33
}
```

Totals are grouped by currency; currencies are only ever added together in KZT.

## Market data — current value

Built 2026-10-09 (migration `V10`) and run that day against the real API with
the owner's key, on a throwaway database.

The owner chose **API Ninjas** (`api-ninjas.com`), called through a **Feign
client**, with **at most 30 requests a day to each of its three APIs**. It was
the service's only outbound dependency until KASE prices were added on
2026-10-13 — see "KASE" below.

| What | Ticker as stored | Call | Quote stored as |
|------|------------------|------|-----------------|
| Exchange rate | — | `GET /v1/exchangerate?pair=USD_KZT` | `CURRENCY` / `USD`, price = KZT per 1 USD |
| Stock, ETF, bond | `VEA.US` | `GET /v1/stockprice?ticker=VEA` | `STOCK` / `VEA.US`, in the currency the API reports |
| Coin | `BTC/USD` | `GET /v1/cryptoprice?symbol=BTCUSDT` | `CRYPTO` / `BTC/USD`, currency `USD` |

- **Which API a ticker goes to**: a pair (`GRAM/USD`) is a coin; a stock goes
  to API Ninjas only when its market is `US` — see "Markets".
- **A dollar coin pair is asked for against USDT** — the owner's rule: "USD is
  USDT in that case". `BTC/USD` → `BTCUSDT`.
- **A US ticker is sent without its suffix** (`VEA.US` → `VEA`); any other
  exchange suffix is sent as written (`HSBK.IL`), which is the API's own
  spelling for non-US listings.
- **A quote only values a holding in the same currency.** A stock the API
  quotes in GBP, held in a USD account, gets no value rather than a wrong one.
- **What is fetched:** every `US` stock anyone still holds, whatever the
  account's currency; every coin held in a non-KZT account; and every currency
  other than KZT that any live account is in. Rates are fetched for all account
  types, not only investment ones, so Phase 6 can use them.
- **KASE and AIX stocks are never sent**, and neither are coins in a KZT
  account, because the answer is known to be "unknown" and would cost a call a
  day — see below.

### What the real API returned (2026-10-09, free plan)

| Asked | Result |
|-------|--------|
| `USD_KZT`, `EUR_KZT` | rate returned |
| `VEA` | 69.86 USD, exchange AMEX |
| `VEA.US` | 400 — hence the suffix is stripped |
| `BTCUSDT`, `ETHUSDT`, `ETHUSD` | price returned |
| `TONUSDT`, `TONUSD`, `TONUSDC`, `TONBTC`, `TONCOINUSDT` | 400 — not available under that name |
| `GRAMUSDT`, `GRAMUSD` | price returned (1.398). The owner says TON was renamed GRAM; that it is the same asset is their statement, not something this API confirms |
| `KZTO`, `HSBK`, `KZTO.KZ` | 400 — **KASE is not covered** |
| `HSBK.IL`, `HSBK.L` | returned, but these are the London GDR (USD / GBP), a different instrument from the KASE share |
| `KSPI` | returned (NASDAQ, USD) |

So for this owner today: rates, US-listed stocks and ETFs, and coins are
priced — TON under its new name, `GRAM/USD` — and **everything held in the KZT
broker account is not and will not be** from this provider. The owner first
left KASE unpriced (2026-10-09), then on 2026-10-13 found a source for it:

### KASE

Stocks on market `KASE` are priced by the Kazakhstan Stock Exchange's own
site, since 2026-10-13 (until `V15`: every stock in a KZT account).

- **Call:** `GET https://kase.kz/api/instruments/securities/{TICKER}/`, the
  JSON endpoint kase.kz's pages load. No key. The ticker is sent as stored
  (`HSBK`, `KZTO`, `KASXF`); an unknown one is a 404. Case does not matter to
  it, and its `code` field is its own spelling (`HSBKB2` answers as `HSBKb2`).
  Its search (`?search=`) shows how many codes it has: bonds like `HSBKb2`
  (USD), `HSBK-12.25`, `HSBKe5_USD` — hence the wider ticker format.
- **Asked on entry** too: the same call, for `code` and `currency_type`. A
  blank `currency_type` (some listings have one) is "not known".
- **What is stored:** `close_price` (the last deal, `price`, when there is no
  close) in `currency_type`, as a `STOCK` quote with market and exchange
  `KASE` — the same `market_quotes` row a US stock gets, so holdings, totals
  and `unpriced` pick it up with no other change.
- **What is asked for:** every stock anyone holds on `KASE`, in any account.
- Some listings have no price at all: `CORE_KZ` (Solidcore, main market AIX)
  came back with `close_price` and `price` null on 2026-12-08, so it counts as
  `failed` and shows cost only. On AIX the same share is priced.
- **When:** a scheduled run at **18:30 Almaty** (`app.market-data.
  kase-refresh-cron`), after the trading day, which always fetches and so
  replaces a price taken earlier that day with the close. The 08:00 run, the
  run after startup and `POST /market-data/refresh` also ask KASE, but only
  for a ticker with no quote from today.
- **Not at the weekend** (the owner's choice, 2026-10-20): KASE trades Monday
  to Friday, so on Saturday and Sunday a ticker with a quote from Friday or
  later is not asked for, by any run — the 18:30 one included. A ticker with
  none still is.
- **No cap and no usage row:** there is no quota to protect, and it is one
  call per ticker held.
- **Works without `API_NINJAS_KEY`.** `configured` in the refresh answer still
  means the API Ninjas key, so it can be `false` with `updated` above zero.

**It must not be depended on.** The endpoint is undocumented and can change or
disappear without notice. Decided by the owner: if it stops working, nothing
may break. Each ticker fails on its own (`failed` in the refresh answer, a
warning in the log), the refresh still answers 200, and the holding keeps its
last stored price with its `priceAsOf`, or shows cost only if it never had
one. Checked on 2026-10-13 by pointing the client at a dead address.

### AIX

Stocks on market `AIX` are priced by the Astana International Exchange's own
market-watch backend, since 2026-12-08 — the endpoint the owner gave.

- **Call:** `GET https://market-backend.aixkz.com/api/table/mw-main-records?search={TICKER}`
  (`app.market-data.aix-base-url`). No key. It is a search, case ignored, over
  code and issuer: `CORE` answers both `CORE` (USD) and `CORE.K` (KZT), so the
  row whose `secCode` equals the ticker, case aside, is the one used. An
  unknown ticker is `[]`, not a 404 — "not listed" either way.
- **What is stored:** `icp`, the closing price (`lastTrade` when there is
  none), in the row's `currency`, as a `STOCK` quote with market and exchange
  `AIX`. On 2026-12-08: `CORE` 9.70 USD, `CORE.K` 4 636.60 KZT (no `icp`).
- **Asked on entry** for `secCode` and `currency`, like KASE.
- **When, how often, and what failure does:** exactly as KASE — the 18:30 run
  asks both exchanges, nothing at the weekend once a Friday price is held, no
  cap, works without `API_NINJAS_KEY`, and it **must not be depended on**: an
  undocumented endpoint, each ticker failing on its own.

### Renaming a ticker

An asset can change its name (TON → GRAM), and a price is looked up by ticker,
so `POST /api/v1/accounts/{id}/holdings/rename` with `{"from": "TON/USD",
"to": "GRAM/USD"}` rewrites the ticker on **every** trade of it in that
account in one step — one at a time would split the holding in two. Owner
only. The holding stays on its market: `to` must be in that market's format,
and on KASE and AIX the market is asked about it, as on entry. `from` is
matched as written, case aside, so rows that predate the format can still be
renamed. An optional `market` (2026-12-08, asked for by the frontend for the
owner) renames only the holding on that market — a 400 on `from` when the
ticker is not traded there, a 400 on `market` for a coin; without it, a ticker
held on two markets in the account is a 409. A `to` already
traded on that market in the account is a 409: merging two histories could not be undone by
renaming back. It answers with the account's holdings. The new name has no
price until the next refresh.

### The cap

`app.market-data.daily-limit` (30) applies to each API separately and is
counted in the `market_data_usage` table, one row per API per day, so it holds
across restarts and manual refreshes. A call is counted **before** it is made:
a request that fails has still spent quota. When there are more symbols than
the cap allows, the never-fetched and then the stalest go first, so the next
day continues where this one stopped.

A symbol already fetched **today** is not asked for again (`upToDate` in the
refresh answer): the source moves once a day, so a second ask buys the same
answer. A symbol that failed has no quote from today, so it is retried on each
refresh, within the cap.

**US stocks follow their market** (the owner's choice, 2026-10-20). Wall
Street closes at 01:00–02:00 Almaty time, so each weekday's close is there the
next morning, Tuesday to Saturday. On Sunday and Monday a stock with a quote
from Saturday or later is `upToDate` and costs no call; one last fetched on
Friday (Saturday's fetch failed or the app was down) is still asked for.
Coins trade every day and rates are kept daily, so both are asked for every
day as before. Exchange holidays are not known: one costs a call that repeats
the last close.

API Ninjas' own free-plan limits are 3,000 requests a month and 100 an hour;
90 a day at most is 2,700 a month.

### When

- A scheduled job, daily at 08:00 `Asia/Almaty` (`app.market-data.refresh-cron`).
  Once a day is all the free plan is worth: it serves the last session's
  closing price and a once-daily rate.
- Once more about 20 seconds after every start, so a deploy made after 08:00
  does not leave the instance without prices until the next morning (which is
  exactly what the first deploy did). It costs nothing on a later restart the
  same day, since what was fetched today is not asked for again.
- `POST /api/v1/market-data/refresh` runs the same refresh on demand, under the
  same cap.
- **Reading never calls the API.** Holdings are valued from stored quotes only.

### Storage and failure

`market_quotes` holds the **latest** quote per kind, market and symbol
(`market` null for rates and coins, and on stock quotes stored before `V15`,
which are read as `KASE` when their exchange says so and `US` otherwise, and
get their market on the next fetch), overwritten on each refresh — no price history (a trend is Phase 6's job, and it snapshots totals).
A failed call, an unknown symbol or an answer with no price leaves the previous
quote in place: stale and dated beats absent. Every holding carries
`priceAsOf` so staleness is visible.

With no `API_NINJAS_KEY` API Ninjas is off: it is never called, the refresh
reports `configured: false`, and everything but KASE and AIX stocks reports cost only.

**Plan terms:** the API Ninjas pricing page lists the free plan as
non-commercial, attribution required, and "data caching not allowed". Storing
the latest quote is what a daily cap requires. **Decided by the owner on
2026-10-09: this is acceptable**, because the app is a private household tool
and not a public or production service. Revisit only if it is ever opened up
beyond the family.

### What it adds to the API

Each holding gains `price`, `priceAsOf`, `exchange`, `value`, `valueKzt`,
`gain`, `gainKzt`. `exchange` is where the stock trades as the price API names
it (`AMEX` for `VEA.US`) — display only, stored from the same call that
fetched the price, and null for coins and for anything unpriced (the owner's
choice on 2026-10-09 over a hand-typed field). All null until a price in the
holding's currency exists; `valueKzt`
and `gainKzt` also need the currency's rate. `valueKzt` uses the **latest**
rate while `costKzt` used each purchase's own, so `gainKzt` reflects the
exchange rate moving as well as the price.

`totalsByCurrency` rows gain `value`, `valueKzt`, `gain`, `gainKzt` and
`unpriced`; the response gains `totalValueKzt`, `totalGainKzt` and `unpriced`.
**The market totals cover only the holdings that have a price, and `unpriced`
counts the ones left out.** Some holdings are never priced (TON, a KASE listing
with no price), and they must not blank the total for everything else. Two
consequences the frontend has to respect:

- when `unpriced > 0`, show that the value is partial — "N holdings not priced";
- the gain of a total is its `gain` field, **not** `value − cost`: `cost`
  covers every holding and `value` only the priced ones.

A market total is null only when nothing in it is priced.

| Method | Path                           | Purpose |
|--------|--------------------------------|---------|
| GET    | `/api/v1/market-data/markets`  | the markets a stock can be bought on, `{code, name, currency}` |
| GET    | `/api/v1/market-data/rates`    | latest KZT rate per currency, with `fetchedAt` |
| POST   | `/api/v1/market-data/refresh`  | fetch now; returns `{configured, updated, upToDate, failed, overBudget}` |

## Deferred, not rejected

- **Realised gain** on a sale.
- **Price history**, and pre-filling a transaction's rate from the stored one.
- **Corporate actions** (splits, ticker changes). A ticker can be corrected
  per trade; a split means editing quantities and prices by hand.
