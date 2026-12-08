package com.familyfinance.crm.service

import com.familyfinance.crm.client.AixClient
import com.familyfinance.crm.client.AixRecord
import com.familyfinance.crm.client.ApiNinjasClient
import com.familyfinance.crm.client.KaseClient
import com.familyfinance.crm.config.AppProperties
import com.familyfinance.crm.domain.BASE_CURRENCY
import com.familyfinance.crm.domain.CURRENCY_CODE_LENGTH
import com.familyfinance.crm.domain.Market
import com.familyfinance.crm.domain.MarketDataUsage
import com.familyfinance.crm.domain.MarketQuote
import com.familyfinance.crm.domain.QuoteKind
import com.familyfinance.crm.dto.MarketRefreshResponse
import com.familyfinance.crm.repository.AccountRepository
import com.familyfinance.crm.repository.MarketDataUsageRepository
import com.familyfinance.crm.repository.MarketQuoteRepository
import com.familyfinance.crm.repository.TransactionRepository
import feign.FeignException
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Deliberately **not** `@Transactional`: a refresh makes up to ninety HTTP
 * calls, and holding a database connection open across them would tie the
 * pool to a third party's response time. Each save commits on its own, which
 * is also what makes the call count survive a refresh that dies halfway.
 *
 * Refreshes run one at a time. Each reads the day's call count once and counts
 * on from it in memory, so two at once (the startup run and a manual one, or
 * two people pressing refresh) would each spend up to the cap and fetch the
 * same symbols. A JVM lock is enough because only one instance ever runs.
 */
@Service
class MarketDataServiceImpl(
    private val client: ApiNinjasClient,
    private val kaseClient: KaseClient,
    private val aixClient: AixClient,
    private val quoteRepository: MarketQuoteRepository,
    private val usageRepository: MarketDataUsageRepository,
    private val transactionRepository: TransactionRepository,
    private val accountRepository: AccountRepository,
    private val properties: AppProperties,
    private val clock: Clock,
) : MarketDataService {
    private val log = LoggerFactory.getLogger(javaClass)
    private val refreshLock = ReentrantLock()

    // A caller that waits on the lock finds the first run's quotes and count
    // already saved, so its own run asks only for what is still missing.
    // Without an API key only KASE and AIX, which need none, are asked.
    override fun refresh(): MarketRefreshResponse =
        refreshLock.withLock {
            val holdings = holdingsOf(transactionRepository.findAllTrades())
            val fromApiNinjas =
                if (properties.marketData.isConfigured) {
                    wantedSymbols(holdings).flatMap { (kind, symbols) -> refreshKind(kind, symbols) }
                } else {
                    emptyList()
                }
            report(fromApiNinjas + refreshLocalMarkets(holdings, afterClose = false))
        }

    override fun refreshLocalMarkets(): MarketRefreshResponse =
        refreshLock.withLock {
            report(refreshLocalMarkets(holdingsOf(transactionRepository.findAllTrades()), afterClose = true))
        }

    private fun report(outcomes: List<Outcome>) =
        MarketRefreshResponse(
            configured = properties.marketData.isConfigured,
            updated = outcomes.count { it == Outcome.UPDATED },
            upToDate = outcomes.count { it == Outcome.UP_TO_DATE },
            failed = outcomes.count { it == Outcome.FAILED },
            overBudget = outcomes.count { it == Outcome.OVER_BUDGET },
        ).also { log.info("Market data refresh: {}", it) }

    override fun rates(): List<MarketQuote> = quoteRepository.findAllByKindOrderBySymbol(QuoteKind.CURRENCY)

    override fun lookUp(
        market: Market,
        ticker: String,
    ): Listing =
        try {
            when (market) {
                Market.US -> {
                    Listing.Unknown
                }

                Market.KASE -> {
                    kaseClient
                        .security(
                            ticker,
                        ).let { Listing.Found(code = spelling(it.code, ticker), currency = currencyCode(it.currencyType)) }
                }

                Market.AIX -> {
                    aixRecord(ticker)?.let { Listing.Found(code = spelling(it.secCode, ticker), currency = currencyCode(it.currency)) }
                        ?: Listing.NotListed
                }
            }
        } catch (_: FeignException.NotFound) {
            Listing.NotListed
        } catch (e: FeignException) {
            log.warn("Could not ask {} about {}: HTTP {} {}", market, ticker, e.status(), e.message)
            Listing.Unknown
        }

    /** What is worth an API Ninjas call: assets someone still holds, and currencies some account is in. */
    private fun wantedSymbols(holdings: List<Holding>): Map<QuoteKind, Set<String>> =
        mapOf(
            QuoteKind.CURRENCY to accountRepository.findActiveCurrencies().filterNot(::isBaseCurrency).toSet(),
            QuoteKind.STOCK to holdings.tickersOn(Market.US).toSet(),
            QuoteKind.CRYPTO to holdings.coinsPricedByApiNinjas(),
        )

    /**
     * Stocks traded on KASE and AIX are priced by the exchanges themselves. No
     * key and no quota, so no cap; the once-a-day rule still applies, except
     * to the run [afterClose], which exists to replace whatever was fetched
     * earlier in the day with the closing price. Neither trades at the
     * weekend, so then a price from Friday on is kept, after the close too.
     *
     * Both endpoints are undocumented and may vanish: every ticker fails on
     * its own, and a failure only leaves the holding with its previous price.
     */
    private fun refreshLocalMarkets(
        holdings: List<Holding>,
        afterClose: Boolean,
    ): List<Outcome> {
        val stocks = quoteRepository.findAllByKindOrderBySymbol(QuoteKind.STOCK)
        val today = LocalDate.now(clock)
        val replaceToday = afterClose && today.dayOfWeek in LOCAL_TRADING_DAYS
        val currentSince = lastOf(LOCAL_TRADING_DAYS, onOrBefore = today)
        return LOCAL_MARKETS.flatMap { market ->
            val known = stocks.filter { marketOf(it) == market }.associateBy { it.symbol }
            holdings.tickersOn(market).map { ticker ->
                if (!replaceToday && known[ticker].isFromOrAfter(currentSince)) {
                    Outcome.UP_TO_DATE
                } else {
                    fetchAndStore(QuoteKind.STOCK, market, ticker, known[ticker]) { fetchFromLocalMarket(market, ticker) }
                }
            }
        }
    }

    private fun fetchFromLocalMarket(
        market: Market,
        ticker: String,
    ): Fetched? =
        when (market) {
            Market.KASE -> {
                val security = kaseClient.security(ticker)
                (security.closePrice ?: security.price)?.let { price ->
                    security.currencyType?.let { Fetched(price, it.uppercase(), market.name) }
                }
            }

            Market.AIX -> {
                aixRecord(ticker)?.let { record ->
                    (record.icp ?: record.lastTrade)?.let { price ->
                        record.currency?.let { Fetched(price, it.uppercase(), market.name) }
                    }
                }
            }

            Market.US -> {
                error("US stocks are priced by API Ninjas, under its daily cap")
            }
        }

    /** AIX answers a search, so the ticker's own row is picked out of it. */
    private fun aixRecord(ticker: String): AixRecord? =
        aixClient.records(ticker).firstOrNull { it.secCode.equals(ticker, ignoreCase = true) }

    private fun refreshKind(
        kind: QuoteKind,
        symbols: Set<String>,
    ): List<Outcome> {
        val market = apiNinjasMarket(kind)
        val known =
            quoteRepository.findAllByKindOrderBySymbol(kind).filter { marketOf(it) == market }.associateBy { it.symbol }
        val today = LocalDate.now(clock)
        val usage = usageRepository.findByKindAndDay(kind, today) ?: MarketDataUsage(kind = kind, day = today, calls = 0)
        val currentSince =
            when (kind) {
                QuoteKind.STOCK -> lastOf(US_CLOSE_MORNINGS, onOrBefore = today)

                // Coins trade every day; rates are asked daily by the owner's choice.
                QuoteKind.CURRENCY, QuoteKind.CRYPTO -> today
            }
        // Never fetched first, then stalest: when there are more symbols than
        // the cap allows, tomorrow's refresh picks up where today's stopped.
        return symbols
            .sortedBy { known[it]?.fetchedAt ?: Instant.MIN }
            .map { symbol ->
                if (known[symbol].isFromOrAfter(currentSince)) {
                    // The source moves at most once a day, so asking again buys the same answer.
                    Outcome.UP_TO_DATE
                } else if (usage.calls >= properties.marketData.dailyLimit) {
                    Outcome.OVER_BUDGET
                } else {
                    // Counted before the call: a request that fails still spent quota.
                    usage.calls += 1
                    usageRepository.save(usage)
                    fetchAndStore(kind, market, symbol, known[symbol]) { fetch(kind, symbol) }
                }
            }
    }

    private fun MarketQuote?.isFromOrAfter(day: LocalDate): Boolean = this != null && LocalDate.ofInstant(fetchedAt, clock.zone) >= day

    private fun fetchAndStore(
        kind: QuoteKind,
        market: Market?,
        symbol: String,
        existing: MarketQuote?,
        fetch: () -> Fetched?,
    ): Outcome {
        val fetched =
            try {
                fetch()
            } catch (e: FeignException) {
                log.warn("No {} quote for {}: HTTP {} {}", kind, symbol, e.status(), e.message)
                null
            }
        if (fetched == null || fetched.price.signum() <= 0 || fetched.currency.length != CURRENCY_CODE_LENGTH) {
            // The previous quote, if any, stays: stale and dated beats absent.
            return Outcome.FAILED
        }
        val quote =
            existing?.apply {
                price = fetched.price
                currency = fetched.currency
                exchange = fetched.exchange
                // A quote stored before markets existed gets the one it was found under.
                this.market = market
                fetchedAt = clock.instant()
            } ?: MarketQuote(
                kind = kind,
                symbol = symbol,
                price = fetched.price,
                currency = fetched.currency,
                exchange = fetched.exchange,
                market = market,
                fetchedAt = clock.instant(),
            )
        quoteRepository.save(quote)
        return Outcome.UPDATED
    }

    private fun fetch(
        kind: QuoteKind,
        symbol: String,
    ): Fetched? =
        when (kind) {
            QuoteKind.CURRENCY -> {
                client.exchangeRate("${symbol}_$BASE_CURRENCY").exchangeRate?.let { Fetched(it, BASE_CURRENCY) }
            }

            QuoteKind.STOCK -> {
                val quote = client.stockPrice(stockApiSymbol(symbol))
                quote.price?.let { price ->
                    quote.currency?.let { Fetched(price, it.uppercase(), quote.exchange?.take(MAX_EXCHANGE_LENGTH)) }
                }
            }

            // Quoted in a dollar stablecoin and recorded as dollars, the same
            // way a crypto account's own currency is — see `phase-5-investments.md`.
            QuoteKind.CRYPTO -> {
                client.cryptoPrice(cryptoApiSymbol(symbol)).price?.let { Fetched(it, cryptoQuoteCurrency(symbol)) }
            }
        }

    private data class Fetched(
        val price: BigDecimal,
        val currency: String,
        val exchange: String? = null,
    )

    private enum class Outcome { UPDATED, UP_TO_DATE, FAILED, OVER_BUDGET }
}

/** The stocks held on [market], each once. */
private fun List<Holding>.tickersOn(market: Market): List<String> = filter { it.market == market }.map { it.ticker }.distinct().sorted()

/**
 * Coins held in a KZT account are left out: API Ninjas does not cover
 * KZT-quoted coins, so asking would spend a call every day on an answer that
 * is always "unknown". Checked with a real key on 2026-10-09.
 */
private fun List<Holding>.coinsPricedByApiNinjas(): Set<String> =
    filter { it.quoteKind == QuoteKind.CRYPTO && !isBaseCurrency(it.currency) }.map { it.ticker }.toSet()

/** The market an API Ninjas quote of [kind] is stored under: `US` for a stock, none for a coin or a rate. */
private fun apiNinjasMarket(kind: QuoteKind): Market? =
    when (kind) {
        QuoteKind.STOCK -> Market.US
        QuoteKind.CRYPTO, QuoteKind.CURRENCY -> null
    }

/** The market's own spelling of a ticker, when it gave one that fits the column. */
private fun spelling(
    code: String?,
    asked: String,
): String = code?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_TICKER_LENGTH } ?: asked

/** KASE answers `""` for a security it gives no currency; that is "not known", not a currency. */
private fun currencyCode(raw: String?): String? = raw?.trim()?.uppercase()?.takeIf { it.length == CURRENCY_CODE_LENGTH }

/**
 * The last day on or before [onOrBefore] that falls on one of [days]: a quote
 * fetched since then is still current, because the market has not traded since.
 * Holidays are not known, so one costs a call that repeats the price.
 */
private fun lastOf(
    days: Set<DayOfWeek>,
    onOrBefore: LocalDate,
): LocalDate = generateSequence(onOrBefore) { it.minusDays(1) }.first { it.dayOfWeek in days }

/**
 * Almaty mornings that bring a new US close. Wall Street closes at 01:00 or
 * 02:00 here, so each weekday's close is there the next morning: Saturday's
 * fetch has Friday's, and Sunday's or Monday's would only repeat it.
 */
private val US_CLOSE_MORNINGS =
    setOf(DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY, DayOfWeek.SATURDAY)

/** The markets priced by the exchanges' own sites, both open Monday to Friday. */
private val LOCAL_MARKETS = listOf(Market.KASE, Market.AIX)

private val LOCAL_TRADING_DAYS =
    setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)

private const val MAX_EXCHANGE_LENGTH = 32

/** Matches the `ticker` and `symbol` columns. */
private const val MAX_TICKER_LENGTH = 32
