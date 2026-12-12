-- Phase 5 — commission and dividend tax: a trade can carry its commission and
-- a dividend (an INCOME on a broker account) its withheld tax. Each is booked
-- as its own EXPENSE, which points back at the transaction it belongs to, so
-- it counts in reports and budgets and stays out of a holding's cost.

ALTER TABLE transactions
    -- As entered: per share on a stock, the trade's total on a coin. Ten
    -- decimals, like unit_price, since a per-share commission can be tiny.
    ADD COLUMN commission NUMERIC(28, 10),
    ADD COLUMN tax        NUMERIC(19, 4),
    ADD COLUMN parent_id  UUID REFERENCES transactions (id),
    -- Zero means none and is stored as null. OPENING moves no cash, so it has none.
    ADD CONSTRAINT transactions_commission_check
        CHECK (commission IS NULL OR (type = 'TRADE' AND trade_side IN ('BUY', 'SELL') AND commission > 0)),
    ADD CONSTRAINT transactions_tax_check
        CHECK (tax IS NULL OR (type = 'INCOME' AND tax > 0)),
    -- Only the EXPENSE recording a commission or tax has a parent.
    ADD CONSTRAINT transactions_parent_check
        CHECK (parent_id IS NULL OR type = 'EXPENSE');

-- At most one live expense per parent, and the index the parent lookup uses.
-- Partial is enough: rows are only ever soft-deleted, and every read filters
-- on is_deleted.
CREATE UNIQUE INDEX transactions_parent_uk
    ON transactions (parent_id) WHERE parent_id IS NOT NULL AND is_deleted = FALSE;
