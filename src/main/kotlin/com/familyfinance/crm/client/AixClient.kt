package com.familyfinance.crm.client

import org.springframework.cloud.openfeign.FeignClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import java.math.BigDecimal

/**
 * The Astana International Exchange, which API Ninjas does not cover either.
 * The JSON endpoint behind AIX's market-watch table, given by the owner on
 * 2026-12-08: no key, no documentation, and no promise it stays, like
 * [KaseClient]. See "AIX" in `phase-5-investments.md`.
 */
@FeignClient(name = "aix", url = "\${app.market-data.aix-base-url}")
interface AixClient {
    /**
     * Every security whose code or issuer contains [search], case ignored:
     * `CORE` answers both `CORE` (USD) and `CORE.K` (KZT). An unknown one is
     * an empty list, not a 404.
     */
    @GetMapping("/api/table/mw-main-records")
    fun records(
        @RequestParam("search") search: String,
    ): List<AixRecord>
}

/** Nullable throughout, so a changed or partial answer reads as "no price" instead of failing to parse. */
data class AixRecord(
    val secCode: String? = null,
    val currency: String? = null,
    /** The day's closing price; the one stored. */
    val icp: BigDecimal? = null,
    /** The last deal, used when no closing price is given. */
    val lastTrade: BigDecimal? = null,
)
