-- Phase 5 — markets: a stock trade says where it trades (US, KASE, AIX)
-- instead of the account's currency deciding it, so a KASE share priced in
-- USD can sit in a USD account. Schema only: existing rows keep a null
-- market, which the app reads from how the ticker is written, as before.
-- Filling it in for them is a separate script the owner runs by hand.

ALTER TABLE transactions
    ADD COLUMN market VARCHAR(16),
    -- A stock trade only: never on a coin pair, never on anything but a TRADE.
    ADD CONSTRAINT transactions_market_check
        CHECK (
            market IS NULL
            OR (type = 'TRADE'
                AND position('/' IN ticker) = 0
                AND market IN ('US', 'KASE', 'AIX'))
        );

-- One ticker can trade on two markets (HSBK is on KASE and on AIX), so a
-- stock's price is kept per market. Null for rates and coins.
ALTER TABLE market_quotes
    ADD COLUMN market VARCHAR(16),
    ADD CONSTRAINT market_quotes_market_check
        CHECK (market IS NULL OR (kind = 'STOCK' AND market IN ('US', 'KASE', 'AIX')));

DROP INDEX market_quotes_kind_symbol_uk;
CREATE UNIQUE INDEX market_quotes_kind_market_symbol_uk
    ON market_quotes (kind, market, symbol) NULLS NOT DISTINCT WHERE is_deleted = FALSE;
