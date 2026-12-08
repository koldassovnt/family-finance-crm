package com.familyfinance.crm.service

import com.familyfinance.crm.domain.Market
import com.familyfinance.crm.domain.MarketQuote
import com.familyfinance.crm.dto.MarketRefreshResponse

interface MarketDataService {
    /**
     * Fetches the price of every asset held and the KZT rate of every currency
     * an account is in, stalest first, stopping each API at its daily cap; and
     * from KASE and AIX, the price of any stock traded there not yet fetched
     * today. Stocks are left alone while their market is shut: a US stock on
     * Sunday and Monday once it has Saturday's fetch, a KASE or AIX one at the
     * weekend once it has Friday's. Safe to call at any time: what the cap does
     * not allow today is left for tomorrow, and a failed call keeps the
     * previous quote.
     */
    fun refresh(): MarketRefreshResponse

    /**
     * Fetches the closing price of every stock held on KASE and on AIX,
     * replacing a price fetched earlier the same day. Run after the exchanges
     * close; at the weekend it only fills in a ticker with no price from
     * Friday on. Never throws for a KASE or AIX failure: those endpoints are
     * undocumented, and a holding they cannot price keeps what it had.
     */
    fun refreshLocalMarkets(): MarketRefreshResponse

    /** The latest KZT rate of each currency, as last fetched. */
    fun rates(): List<MarketQuote>

    /**
     * What [market] says about [ticker], asked when a trade is entered: one
     * call to KASE or AIX, which cost nothing. `US` is never asked, since every
     * call there spends the day's quota. Never throws: a market that cannot be
     * reached is [Listing.Unknown].
     */
    fun lookUp(
        market: Market,
        ticker: String,
    ): Listing
}
