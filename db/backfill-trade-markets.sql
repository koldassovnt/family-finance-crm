-- One-off: give every stock trade and stock quote stored before markets were
-- picked (V15) the market the app already reads for it, so the column says
-- what the app means. Not a Flyway migration on purpose: the owner reviews it
-- and runs it by hand, after the V15 deploy. Safe to skip, and safe to run
-- twice — it only touches rows whose market is still null.
--
-- The rules are the app's own, from `legacyMarket` and `marketOf` in
-- `service/Tickers.kt`:
--   trade, coin pair (has a '/')                        -> stays null
--   trade, SYMBOL.EXCHANGE (e.g. VEA.US), any account   -> US
--   trade, plain ticker in a KZT account (e.g. HSBK)    -> KASE
--   trade, plain ticker in any other account            -> US
--   STOCK quote with exchange KASE                       -> KASE
--   any other STOCK quote (came from API Ninjas)         -> US
--
-- Run:   psql -v ON_ERROR_STOP=1 -f db/backfill-trade-markets.sql
-- It prints what it changed, then drops itself.

CREATE OR REPLACE PROCEDURE backfill_trade_markets()
LANGUAGE plpgsql
AS $$
DECLARE
    us_trades   INTEGER;
    kase_trades INTEGER;
    kase_quotes INTEGER;
    us_quotes   INTEGER;
BEGIN
    UPDATE transactions t
       SET market = 'US', updated_at = now()
      FROM accounts a
     WHERE a.id = t.account_id
       AND t.type = 'TRADE'
       AND t.market IS NULL
       AND position('/' IN t.ticker) = 0
       AND (t.ticker ~ '^[A-Z0-9^-]{1,20}\.[A-Z]{1,6}$' OR a.currency <> 'KZT');
    GET DIAGNOSTICS us_trades = ROW_COUNT;

    -- What is left without a market and is not a coin: plain tickers in KZT accounts.
    UPDATE transactions t
       SET market = 'KASE', updated_at = now()
      FROM accounts a
     WHERE a.id = t.account_id
       AND t.type = 'TRADE'
       AND t.market IS NULL
       AND position('/' IN t.ticker) = 0
       AND a.currency = 'KZT';
    GET DIAGNOSTICS kase_trades = ROW_COUNT;

    UPDATE market_quotes
       SET market = 'KASE', updated_at = now()
     WHERE kind = 'STOCK' AND market IS NULL AND exchange = 'KASE';
    GET DIAGNOSTICS kase_quotes = ROW_COUNT;

    UPDATE market_quotes
       SET market = 'US', updated_at = now()
     WHERE kind = 'STOCK' AND market IS NULL;
    GET DIAGNOSTICS us_quotes = ROW_COUNT;

    RAISE NOTICE 'trades: % set to US, % set to KASE; stock quotes: % set to KASE, % set to US',
        us_trades, kase_trades, kase_quotes, us_quotes;
END
$$;

BEGIN;
CALL backfill_trade_markets();

-- What is still without a market should be coins only.
SELECT 'trades still without a market' AS check, ticker, count(*)
  FROM transactions
 WHERE type = 'TRADE' AND market IS NULL
 GROUP BY ticker
 ORDER BY ticker;

SELECT 'stocks by market' AS check, t.market, a.currency AS account_currency, t.ticker, count(*)
  FROM transactions t
  JOIN accounts a ON a.id = t.account_id
 WHERE t.type = 'TRADE' AND t.market IS NOT NULL
 GROUP BY t.market, a.currency, t.ticker
 ORDER BY t.market, a.currency, t.ticker;
COMMIT;

DROP PROCEDURE backfill_trade_markets();
