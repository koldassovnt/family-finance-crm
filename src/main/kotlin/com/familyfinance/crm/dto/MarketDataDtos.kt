package com.familyfinance.crm.dto

import com.familyfinance.crm.domain.Market
import java.math.BigDecimal
import java.time.Instant

/** What one refresh did, counted in symbols. `updated` and `failed` each cost one call; the other two cost none. */
data class MarketRefreshResponse(
    /** False when no API Ninjas key is set; only KASE and AIX, which need none, were asked. */
    val configured: Boolean,
    val updated: Int,
    /** Already fetched today, so not asked for again. */
    val upToDate: Int,
    /** Asked for and not obtained: unknown symbol, API error or timeout. The previous quote, if any, was kept. */
    val failed: Int,
    /** Not asked for, because that API's daily cap was already reached. */
    val overBudget: Int,
)

/** One market a stock can be bought on, for the trade form's picker. */
data class MarketResponse(
    /** What a trade's `market` is set to. */
    val code: Market,
    val name: String,
    /**
     * The one currency everything on this market is quoted in, so the only
     * accounts it can be bought from are in it — `USD` for `US`. Null where
     * each listing has its own (KASE, AIX): the market is asked on entry.
     */
    val currency: String?,
)

data class ExchangeRateResponse(
    val currency: String,
    /** KZT per one unit of [currency]. */
    val rateKzt: BigDecimal,
    val fetchedAt: Instant,
)
