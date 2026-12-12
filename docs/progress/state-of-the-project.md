# State of the project

As of **2026-10-15** for the backend (`main` after `6426ef4`). The frontend
section below was last checked on 2026-09-20; that repo moves on its own.

## Backend — every in-scope phase is built

| Phase | Scope | State |
|---|---|---|
| 0/1 | Users, accounts, banks, categories, transaction ledger, reconcile, monthly summary | Built |
| 2 | Budgets (month-versioned limits) and goals | Built |
| 3 | Loans & mortgages | **Dropped** — tracked as ordinary expense categories |
| 4 | Bills and the due-date calendar | Built |
| 5 | Investments — trades on broker and crypto accounts, holdings at cost | Built 2026-10-08, **backend only** |
| 6 | Net worth and reporting | Transaction export to XLSX built; net worth spec'd, not built, and not planned unless asked |
| 7 | Topics — a trip's or renovation's transactions as one view | Built |
| 8 | Sharing a single account/goal/budget/bill/topic with another member, read-only | Built, and built in the frontend too |
| 9 | Planned purchases — a list of things to buy, personal or family, marked bought | Built 2026-10-13, and built in the frontend too |

The original Phase 7 (*Automation & Family Access*) was dropped and its number
reused by topics. Phases 5 and 6 keep theirs.

**Migrations run to `V16`.** V1 initial schema, V2 budgets/goals, V3
transaction exchange rate, V4 budget versions, V5 goal archived + password
rotation, V6 bills, V7 topics, V8 shares, V9 trades, V10 market quotes, V11 a
family flag on transactions (withdrawn and dropped by V12), V12 planned
purchases, V13 a user's Telegram username, V14 the Telegram user and chat
ids, V15 a stock trade's and a stock quote's market, V16 a trade's commission,
a dividend's tax and the expense's link to them. Live runs `1.8.0` (commission and dividend tax), deployed
2026-12-12 after an on-demand dump (`family_finance-2026-12-12_1820.dump`); `1.7.1` (rename by market) on 2026-12-08
(dump `family_finance-2026-12-08_2226.dump`); `1.7.0` earlier that day (dump `family_finance-2026-12-08_2215.dump`), with `db/backfill-trade-markets.sql` run straight after; `1.6.2` on 2026-10-20, `1.6.1` earlier that day, `1.6.0` on 2026-10-15.

**Tests: 422, all passing** (2026-12-12), unit-only with MockK. Integration tests are
deliberately deferred by the requirements until there is a frontend and a
Telegram bot to test against. The frontend exists and the bot is on its way,
so this is worth revisiting rather than treating as settled.

### Endpoints added most recently

- Commission and dividend tax (2026-12-12, `V16`, deployed as `1.8.0` that
  day): a `BUY`/`SELL` takes `commission` (per share on a stock, the total on
  a coin) and `commissionCategoryId`; an `INCOME` on a `BROKER` account takes
  `tax` and `taxCategoryId`, its amount being the gross. Each is booked as its
  own `EXPENSE` with `parentId`, kept in step with its parent and deleted with
  it; it cannot be deleted or have its amount, rate or date changed on its
  own. `TransactionResponse` gained `commission`, `tax`, `parentId`; the
  export `Commission` and `Tax` columns. See the Phase 5 doc.
- Markets (2026-12-08, `V15`, deployed as `1.7.0` that day): a stock
  `TRADE` takes `market` (`US`, `KASE`, `AIX`), listed by
  `GET /api/v1/market-data/markets`; `TransactionResponse` and each holding
  gained `market`, and the export a `Market` column. A stock may only be
  bought from an account in the currency its market quotes it in; KASE and
  AIX are asked on entry. AIX prices come from its market-watch backend.
  A trade sent without `market` is read the old way, so the bot and frontend
  are unaffected until they send it. `db/backfill-trade-markets.sql` fills
  the column for older rows, run by hand. **Tests: 394.**
- The Telegram bot as a client (2026-10-15, `V14`): `X-Bot-Token` against
  `BOT_API_TOKEN`, `POST /api/v1/bot/link` on `/start`, and
  `GET /api/v1/bot/bills-due?date=` for its 10:00 reminder. With
  `X-Telegram-User-Id` it acts as a linked user on transactions, accounts,
  categories, bills and planned purchases only. The contract was agreed with
  the bot's own session (`finance-tracker-telegram-bot`, Go); the rules are in
  `00-` under auth. Run end to end against a throwaway database.
- Telegram username (2026-10-15, `V13`): `UserResponse` gained a nullable
  `telegramUsername` (stored with its `@`), `POST /api/v1/users` accepts it,
  and `PATCH /api/v1/users/me` `{telegramUsername}` sets or clears your own.
  Unique ignoring case. The frontend edits it on a new profile page.

- Market data (2026-10-09, migration `V10`, deployed that day after an
  on-demand dump, `family_finance-2026-10-09_1150.dump`; run with the real API
  key on a throwaway database first, and the live instance has the key but had
  not yet run a refresh when this was written — the first is the 08:00 job):
  holdings gained `price`, `priceAsOf`, `value`, `valueKzt`, `gain`,
  `gainKzt`, and totals the matching fields plus `unpriced` — all nullable.
  New: `GET /api/v1/market-data/rates`, `POST /api/v1/market-data/refresh`.
  Needs `API_NINJAS_KEY` in `.env`; off without it. Tickers now have a
  required format per account kind (`GRAM/USD`, `VEA.US`, `HSBK`), and
  `POST /api/v1/accounts/{id}/holdings/rename` renames one across an account.
  KASE tickers are priced from kase.kz since 2026-10-13 ("KASE" in the Phase 5 doc).
  **Tests: 268.** Migrations run to `V10`.

- Phase 5 (2026-10-08): `POST /api/v1/transactions` accepts `type=TRADE` with
  `tradeSide`, `ticker`, `quantity`, `unitPrice`; `PATCH` corrects the last
  three. `GET /api/v1/investments` and `GET /api/v1/accounts/{id}/holdings`
  return derived holdings with cost totals per currency. `AccountType` gained
  `CRYPTO`. `TransactionResponse` gained four nullable trade fields, so an
  existing client is unaffected until it sends or reads them. **The frontend
  has none of this yet** and has not been told.

- The `/api/v1/shares` family (Phase 8): `GET` for who one resource is shared
  with (owner only), `POST` to grant, `DELETE` to revoke, plus `/incoming` and
  `/outgoing` across all five types. `GET /api/v1/users` now lists the
  household for the share picker, readable by any member.
- `scope=OWN|SHARED|ALL` on `/accounts`, `/goals`, `/budgets`, `/bills` and
  `/topics`, defaulting to `OWN` so no existing caller changed. Responses in
  those lists carry `access` and, when `VIEWER`, `owner: {id, displayName}`.
- `GET /api/v1/transactions` — the cross-account ledger list. `from`/`to`
  required, one-year cap, optional `accountId`, `categoryId`, `topicId`.
- `GET /api/v1/users/me` — so a client holding a stored token can re-establish
  identity after a reload.
- `PATCH /api/v1/transactions/{id}` now accepts `toAmount`.
- The whole `/api/v1/topics` family (Phase 7).

## Frontend — feature-complete for the current scope

Every phase in its own progress log reads Done: foundation, ledger, budgets
and goals, bills, topics, settings. Pages: login, dashboard, accounts, account
detail, transactions, budgets, goals, bills, topics, topic detail, categories,
users, password.

- Russian UI throughout. Topics are labelled **«Событие»**, not «Тема», which
  reads like a forum thread.
- Money renders at exactly two decimals everywhere (`45 000,00`), while
  `exchangeRate` keeps its own scale-6 precision — rounding a rate of
  `0.004821` to two decimals would show a wrong number rather than a rounded
  one.
- **Dark mode is out of scope** by the user's decision. Light theme only;
  shadcn's dark block is inert because nothing sets the `.dark` class.

## What is actually left

**Phase 8 (sharing) is built on both sides** — see
`../../.claude/requirements/phase-8-sharing.md`, and read it before touching
any access path: this is the feature where a bug is a disclosure rather than a
wrong number, and it is the first crack in the single-owner rule every
`getOwnedBy` depended on.

What that means in the code, so the next session does not have to rediscover it:

- **`getOwnedBy` and `getReadableBy` are deliberately separate on every
  service, and must stay that way.** The first is the only one any write path
  may call; the second also admits viewers. Reusing the read helper in a write
  path is precisely how this turns into a data breach, so neither is a default
  for the other.
- `Readable<T>` is a sealed `Own`/`Shared` pair, and the access badge and the
  owner on a response both come from it — a response cannot claim to be shared
  without saying whose it is.
- `ShareAccessService` (the read side) is what the five resource services
  depend on; `ShareService` (grant/revoke) depends on *them*, so the
  dependency runs one way.
- **A shared budget's usage is its owner's spending**, computed per owner.
  Getting that wrong would answer the wrong question silently rather than fail,
  which is why it has its own test.
- Its three flagged assumptions are now decided in the doc: goal sharing
  discloses the linked account's balance (binary, no percentage-only middle
  ground), `GET /api/v1/users` is open to any member, and deleting a member
  must leave no resolvable path from a live row to their `User`.

Otherwise nothing is half-built. These are open by choice:

1. **Phase 6** (net worth) — spec'd, not built, and dropped from the to-do list by
   the owner on 2026-10-15. Its doc predates how Phase 5 was built and needs
   re-reviewing if it is ever picked up.
2. **Phase 7's open assumption** — one topic per transaction, built that way.
   A join table would let one expense sit in two topics, at the cost of every
   cross-topic total double-counting it.
3. **Integration tests** — see above, and now more pointedly: Phase 8's access
   control was driven by hand against a real Postgres once but has no automated
   Testcontainers pass. That is the first thing to add if sharing is touched.
4. **Two frontend paths never exercised from the UI**, recorded in the
   frontend's `docs/progress/settings.md`: deleting a category blocked by a
   budget or by children (409 both times), and changing a password (doing so
   invalidates the seeded credentials everything else is tested with — the
   `member@example.com` account is the safe way to try it).
5. **Only Phase 8's frontend has actually been seen in a browser.** On
   2026-09-20 the frontend session drove its Phase 8 screens in Chrome as both
   users, at desktop and phone width, and fixed three rendering defects found
   that way. Everything earlier is still "API shapes confirmed, rendering
   traced" rather than watched, so anything visual outside Phase 8 remains
   unverified — and three defects surviving into a browser on the one screen
   set that got there is the argument for not trusting the rest.
6. **The frontend's view is stale here.** This section was last checked on
   2026-09-20; whether the frontend has caught up with Phase 5 (investments,
   market data) or shows the Telegram username is for that repo's progress log
   to say.

It is deployed: this Windows laptop is the production host, running the
compose stack described in `../running-the-service.md`.
