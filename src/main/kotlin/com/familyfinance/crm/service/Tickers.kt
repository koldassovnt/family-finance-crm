package com.familyfinance.crm.service

import com.familyfinance.crm.domain.Account
import com.familyfinance.crm.domain.AccountType
import com.familyfinance.crm.domain.Market
import com.familyfinance.crm.domain.MarketQuote
import com.familyfinance.crm.domain.QuoteKind
import com.familyfinance.crm.domain.Transaction
import com.familyfinance.crm.exception.invalidField

/** A trade's ticker and, for a stock, the market it trades on; null for a coin. */
data class TradeAsset(
    val ticker: String,
    val market: Market?,
)

/** What a market says about a ticker, asked when a trade is entered. */
sealed interface Listing {
    /** Listed, as [code] — the market's own spelling — and in [currency] when the market says. */
    data class Found(
        val code: String,
        val currency: String?,
    ) : Listing

    data object NotListed : Listing

    /** No answer: the market could not be reached, or there is nobody to ask. */
    data object Unknown : Listing
}

/**
 * How a trade's asset is written — see "Ticker format" and "Markets" in
 * `phase-5-investments.md`:
 *
 * - a coin, in any account that can trade: `COIN/CUR`, quoted in the
 *   account's currency — `GRAM/USD` — and never with a market
 * - a stock on [Market.US]: `SYMBOL.US`, from a USD account
 * - a stock on [Market.KASE] or [Market.AIX]: the market's own code, case
 *   kept — `HSBK`, `CORE_KZ`, `CORE.K`
 *
 * A `CRYPTO` account takes coins only. With no [market], a stock is read the
 * way it was before markets were picked ([normalizeTicker]), so an older
 * client keeps working.
 */
fun normalizeAsset(
    ticker: String,
    market: Market?,
    account: Account,
): TradeAsset {
    val trimmed = requireNonBlankName(ticker, "ticker")
    if (isCoinPair(trimmed) && market != null) {
        throw invalidField("market", "is not valid for a coin: write it as COIN/${account.currency} with no market")
    }
    if (market == null || isCoinPair(trimmed) || account.type == AccountType.CRYPTO) {
        val normalized = normalizeTicker(trimmed, account)
        return TradeAsset(normalized, legacyMarket(normalized, account))
    }
    market.currency?.let { required ->
        if (required != account.currency) {
            throw invalidField("market", "$market stocks are quoted in $required: buy them from a $required account")
        }
    }
    return when (market) {
        Market.US -> {
            val normalized = trimmed.uppercase()
            if (!US_TICKER.matches(normalized)) throw invalidField("ticker", "must end in .US on the US market, e.g. VEA.US")
            TradeAsset(normalized, market)
        }

        Market.KASE, Market.AIX -> {
            if (!LISTED_TICKER.matches(trimmed)) {
                throw invalidField("ticker", "must be the code $market lists it under, e.g. HSBK or CORE_KZ")
            }
            TradeAsset(trimmed, market)
        }
    }
}

/**
 * [normalizeAsset], then the market's own word on the ticker. Only one bought
 * from an account in the currency it is quoted in may be traded, and only one
 * the market lists; it is stored as the market spells it. When the market
 * cannot be asked — `US` has nobody free to ask, and KASE's and AIX's
 * endpoints must never block anything — the ticker is taken as written.
 */
fun resolveAsset(
    ticker: String,
    market: Market?,
    account: Account,
    lookUp: (Market, String) -> Listing,
): TradeAsset {
    val asset = normalizeAsset(ticker, market, account)
    val assetMarket = asset.market ?: return asset
    return when (val listing = lookUp(assetMarket, asset.ticker)) {
        is Listing.Found -> {
            if (listing.currency != null && listing.currency != account.currency) {
                throw invalidField(
                    "ticker",
                    "${listing.code} is quoted in ${listing.currency} on $assetMarket: buy it from a ${listing.currency} account",
                )
            }
            asset.copy(ticker = listing.code)
        }

        Listing.NotListed -> {
            throw invalidField("ticker", "${asset.ticker} is not listed on $assetMarket")
        }

        Listing.Unknown -> {
            asset
        }
    }
}

/**
 * How a ticker was written before a stock's market was picked — one spelling
 * per kind of account, decided on 2026-10-09. Still what a trade sent without
 * a market must follow:
 *
 * - a coin, in any account that can trade: `COIN/CUR`, quoted in the
 *   account's currency — `GRAM/USD`
 * - a stock in a `BROKER` account in any currency but KZT:
 *   `SYMBOL.EXCHANGE` — `VEA.US`
 * - a stock in a `BROKER` account in KZT: the plain local ticker — `HSBK`
 */
fun normalizeTicker(
    ticker: String,
    account: Account,
): String {
    val normalized = requireNonBlankName(ticker, "ticker").uppercase()
    when {
        isCoinPair(normalized) -> {
            if (!COIN_PAIR.matches(normalized)) {
                throw invalidField("ticker", "must be written as COIN/${account.currency}, e.g. GRAM/${account.currency}")
            }
            if (cryptoQuoteCurrency(normalized) != account.currency) {
                throw invalidField("ticker", "must be quoted in the account's currency, ${account.currency}")
            }
        }

        account.type == AccountType.CRYPTO -> {
            throw invalidField("ticker", "must be written as COIN/${account.currency}, e.g. GRAM/${account.currency}")
        }

        isBaseCurrency(account.currency) -> {
            if (!LOCAL_TICKER.matches(normalized)) {
                throw invalidField("ticker", "must be the plain ticker for a KZT account, e.g. HSBK")
            }
        }

        else -> {
            if (!EXCHANGE_TICKER.matches(normalized)) {
                throw invalidField(
                    "ticker",
                    "must include the exchange, e.g. VEA.US, or be a coin pair, e.g. GRAM/${account.currency}",
                )
            }
        }
    }
    return normalized
}

/**
 * The market of a stock trade stored without one, read from how its ticker
 * is written: a plain ticker in a KZT account was a KASE share, anything with
 * an exchange suffix went to the US price API. Null for a coin.
 */
fun legacyMarket(
    ticker: String,
    account: Account,
): Market? =
    when {
        isCoinPair(ticker) -> null
        EXCHANGE_TICKER.matches(ticker) -> Market.US
        isBaseCurrency(account.currency) -> Market.KASE
        else -> Market.US
    }

/** A trade's market: the one picked, or for an older row, [legacyMarket]. */
fun marketOf(trade: Transaction): Market? =
    trade.market ?: legacyMarket(checkNotNull(trade.ticker) { "A TRADE always has a ticker" }, trade.account)

/**
 * A quote's market: the one stored, or for a stock quote stored before
 * markets existed, the source it came from — KASE named itself in
 * `exchange`, and every other stock came from the US price API.
 */
fun marketOf(quote: MarketQuote): Market? =
    quote.market ?: when (quote.kind) {
        QuoteKind.STOCK -> Market.entries.firstOrNull { it.name == quote.exchange } ?: Market.US
        QuoteKind.CRYPTO, QuoteKind.CURRENCY -> null
    }

/** A coin is recognised by the separator between it and what it is quoted in. */
fun isCoinPair(ticker: String): Boolean = PAIR_SEPARATOR in ticker

/**
 * The price API's spelling of a coin pair: joined, and against the dollar
 * stablecoin rather than the dollar — `GRAM/USD` is asked for as `GRAMUSDT`.
 */
fun cryptoApiSymbol(ticker: String): String {
    val quote = cryptoQuoteCurrency(ticker)
    return ticker.substringBefore(PAIR_SEPARATOR) + if (quote == DOLLAR) DOLLAR_STABLECOIN else quote
}

/** The price API lists US tickers bare and every other exchange with its suffix. */
fun stockApiSymbol(ticker: String): String = ticker.removeSuffix(US_SUFFIX)

/** The quote half of a coin pair, which is the currency its price is in. */
fun cryptoQuoteCurrency(ticker: String): String = ticker.substringAfter(PAIR_SEPARATOR)

private const val PAIR_SEPARATOR = "/"
private const val DOLLAR = "USD"
private const val DOLLAR_STABLECOIN = "USDT"
private const val US_SUFFIX = ".US"

private val COIN_PAIR = Regex("^[A-Z0-9]{1,20}/[A-Z]{3}$")
private val EXCHANGE_TICKER = Regex("^[A-Z0-9^-]{1,20}\\.[A-Z]{1,6}$")
private val LOCAL_TICKER = Regex("^[A-Z0-9]{1,20}$")
private val US_TICKER = Regex("^[A-Z0-9^-]{1,20}\\.US$")

/** KASE and AIX codes mix case and punctuation: `HSBKb2`, `CORE_KZ`, `CORE.K`, `HSBK-12.25`. */
private val LISTED_TICKER = Regex("^[A-Za-z0-9._-]{1,32}$")
