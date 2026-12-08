package com.familyfinance.crm.service

import com.familyfinance.crm.ALMATY
import com.familyfinance.crm.account
import com.familyfinance.crm.client.AixClient
import com.familyfinance.crm.client.AixRecord
import com.familyfinance.crm.client.ApiNinjasClient
import com.familyfinance.crm.client.CryptoPriceQuote
import com.familyfinance.crm.client.ExchangeRateQuote
import com.familyfinance.crm.client.KaseClient
import com.familyfinance.crm.client.KaseSecurity
import com.familyfinance.crm.client.StockPriceQuote
import com.familyfinance.crm.config.AppProperties
import com.familyfinance.crm.domain.AccountType
import com.familyfinance.crm.domain.Market
import com.familyfinance.crm.domain.MarketDataUsage
import com.familyfinance.crm.domain.MarketQuote
import com.familyfinance.crm.domain.QuoteKind
import com.familyfinance.crm.domain.TradeSide
import com.familyfinance.crm.domain.Transaction
import com.familyfinance.crm.domain.TransactionType
import com.familyfinance.crm.fixedClock
import com.familyfinance.crm.repository.AccountRepository
import com.familyfinance.crm.repository.MarketDataUsageRepository
import com.familyfinance.crm.repository.MarketQuoteRepository
import com.familyfinance.crm.repository.TransactionRepository
import com.familyfinance.crm.user
import feign.FeignException
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class MarketDataServiceImplTest {
    private val client = mockk<ApiNinjasClient>()
    private val kaseClient = mockk<KaseClient>()
    private val aixClient = mockk<AixClient>()
    private val quoteRepository = mockk<MarketQuoteRepository>()
    private val usageRepository = mockk<MarketDataUsageRepository>()
    private val transactionRepository = mockk<TransactionRepository>()
    private val accountRepository = mockk<AccountRepository>()
    private val today = LocalDate.of(2026, 9, 10)

    init {
        every { quoteRepository.findAllByKindOrderBySymbol(any()) } returns emptyList()
        every { quoteRepository.save(any<MarketQuote>()) } answers { firstArg() }
        every { usageRepository.findByKindAndDay(any(), any()) } returns null
        every { usageRepository.save(any<MarketDataUsage>()) } answers { firstArg() }
        every { transactionRepository.findAllTrades() } returns emptyList()
        every { accountRepository.findActiveCurrencies() } returns listOf("KZT")
        every { kaseClient.security(any()) } returns KaseSecurity(closePrice = BigDecimal("100"), currencyType = "KZT")
        every { aixClient.records(any()) } returns emptyList()
    }

    @Test
    fun `does nothing without an API key`() {
        every { accountRepository.findActiveCurrencies() } returns listOf("USD")

        val report = service(apiKey = "").refresh()

        assertFalse(report.configured)
        verify(exactly = 0) { client.exchangeRate(any()) }
    }

    @Test
    fun `fetches the KZT rate of every foreign account currency and none for KZT itself`() {
        every { accountRepository.findActiveCurrencies() } returns listOf("KZT", "USD")
        every { client.exchangeRate("USD_KZT") } returns ExchangeRateQuote(BigDecimal("512.34"))
        val saved = slot<MarketQuote>()
        every { quoteRepository.save(capture(saved)) } answers { firstArg() }

        service().refresh()

        assertEquals(BigDecimal("512.34"), saved.captured.price)
        verify(exactly = 1) { client.exchangeRate(any()) }
    }

    @Test
    fun `stops calling an API once its daily cap is reached`() {
        every { accountRepository.findActiveCurrencies() } returns listOf("USD", "EUR", "GBP")
        every { client.exchangeRate(any()) } returns ExchangeRateQuote(BigDecimal("500"))

        val report = service(dailyLimit = 2).refresh()

        assertEquals(1, report.overBudget)
        verify(exactly = 2) { client.exchangeRate(any()) }
    }

    @Test
    fun `calls already made today count toward the cap`() {
        every { accountRepository.findActiveCurrencies() } returns listOf("USD")
        every { usageRepository.findByKindAndDay(QuoteKind.CURRENCY, today) } returns
            MarketDataUsage(kind = QuoteKind.CURRENCY, day = today, calls = 2)

        val report = service(dailyLimit = 2).refresh()

        assertEquals(1, report.overBudget)
        verify(exactly = 0) { client.exchangeRate(any()) }
    }

    @Test
    fun `a refresh started while another is running waits for it, so together they stay within the cap`() {
        every { accountRepository.findActiveCurrencies() } returns listOf("USD", "EUR")
        storeUsageLikeTheDatabase()
        val firstCallStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { client.exchangeRate(any()) } answers {
            firstCallStarted.countDown()
            release.await(5, TimeUnit.SECONDS)
            ExchangeRateQuote(BigDecimal("500"))
        }
        val service = service(dailyLimit = 2)

        val first = thread { service.refresh() }
        firstCallStarted.await(5, TimeUnit.SECONDS)
        val second = thread { service.refresh() }
        second.join(SECOND_REFRESH_HEAD_START_MS)
        release.countDown()
        first.join()
        second.join()

        verify(exactly = 2) { client.exchangeRate(any()) }
    }

    @Test
    fun `when the cap cannot cover everything, the stalest quote is refreshed first`() {
        every { accountRepository.findActiveCurrencies() } returns listOf("USD", "EUR")
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.CURRENCY) } returns
            listOf(rate("EUR", fetchedAt = "2026-09-08T03:00:00Z"), rate("USD", fetchedAt = "2026-09-09T03:00:00Z"))
        every { client.exchangeRate(any()) } returns ExchangeRateQuote(BigDecimal("600"))

        service(dailyLimit = 1).refresh()

        verify(exactly = 1) { client.exchangeRate("EUR_KZT") }
    }

    @Test
    fun `a quote already fetched today is not asked for again`() {
        every { accountRepository.findActiveCurrencies() } returns listOf("USD")
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.CURRENCY) } returns
            listOf(rate("USD", fetchedAt = "2026-09-10T03:00:00Z"))

        val report = service().refresh()

        assertEquals(1, report.upToDate)
        verify(exactly = 0) { client.exchangeRate(any()) }
    }

    @Test
    fun `holdings in a KZT account are never sent to the price API`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))

        service().refresh()

        verify(exactly = 0) { client.stockPrice(any()) }
    }

    @Test
    fun `a stock held in a KZT account is priced by KASE at its closing price`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))
        every { kaseClient.security("HSBK") } returns
            KaseSecurity(closePrice = BigDecimal("374.0"), price = BigDecimal("375.5"), currencyType = "KZT")
        val saved = slot<MarketQuote>()
        every { quoteRepository.save(capture(saved)) } answers { firstArg() }

        service().refreshLocalMarkets()

        assertEquals(
            listOf(QuoteKind.STOCK, "HSBK", BigDecimal("374.0"), "KZT", "KASE"),
            saved.captured.let { listOf(it.kind, it.symbol, it.price, it.currency, it.exchange) },
        )
    }

    @Test
    fun `the last deal is used when KASE gives no closing price`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))
        every { kaseClient.security("HSBK") } returns KaseSecurity(price = BigDecimal("375.5"), currencyType = "KZT")
        val saved = slot<MarketQuote>()
        every { quoteRepository.save(capture(saved)) } answers { firstArg() }

        service().refreshLocalMarkets()

        assertEquals(BigDecimal("375.5"), saved.captured.price)
    }

    @Test
    fun `KASE is asked without an API Ninjas key`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))

        val report = service(apiKey = "").refresh()

        assertEquals(false to 1, report.configured to report.updated)
    }

    @Test
    fun `a coin in a KZT account is not sent to KASE`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.CRYPTO, "BTC/KZT", currency = "KZT"))

        service().refreshLocalMarkets()

        verify(exactly = 0) { kaseClient.security(any()) }
    }

    @Test
    fun `a KASE outage is a failed ticker, not an exception`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))
        every { kaseClient.security(any()) } throws mockk<FeignException>(relaxed = true)

        val report = service().refreshLocalMarkets()

        assertEquals(1, report.failed)
    }

    @Test
    fun `a KASE outage leaves the previous price in place`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.STOCK) } returns
            listOf(kaseQuote("HSBK", fetchedAt = "2026-09-09T13:30:00Z"))
        every { kaseClient.security(any()) } throws mockk<FeignException>(relaxed = true)

        service().refreshLocalMarkets()

        verify(exactly = 0) { quoteRepository.save(any<MarketQuote>()) }
    }

    @Test
    fun `one ticker KASE does not know does not stop the others`() {
        every { transactionRepository.findAllTrades() } returns
            listOf(
                opening(AccountType.BROKER, "GONE", currency = "KZT"),
                opening(AccountType.BROKER, "HSBK", currency = "KZT"),
            )
        every { kaseClient.security("GONE") } throws mockk<FeignException>(relaxed = true)

        val report = service().refreshLocalMarkets()

        assertEquals(1 to 1, report.failed to report.updated)
    }

    @Test
    fun `a KASE answer without a price is a failure, not a quote`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))
        every { kaseClient.security("HSBK") } returns KaseSecurity()

        val report = service().refreshLocalMarkets()

        assertEquals(1, report.failed)
    }

    @Test
    fun `an ordinary refresh does not ask KASE again for a ticker fetched today`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.STOCK) } returns
            listOf(kaseQuote("HSBK", fetchedAt = "2026-09-10T04:00:00Z"))

        val report = service().refresh()

        assertEquals(1, report.upToDate)
        verify(exactly = 0) { kaseClient.security(any()) }
    }

    @Test
    fun `the after-close run replaces a price fetched earlier the same day`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.STOCK) } returns
            listOf(kaseQuote("HSBK", fetchedAt = "2026-09-10T04:00:00Z"))

        val report = service().refreshLocalMarkets()

        assertEquals(1, report.updated)
    }

    @Test
    fun `the after-close run asks only KASE`() {
        every { accountRepository.findActiveCurrencies() } returns listOf("USD")

        service().refreshLocalMarkets()

        verify(exactly = 0) { client.exchangeRate(any()) }
    }

    @Test
    fun `the after-close run on a Saturday keeps a KASE price from Friday`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.STOCK) } returns
            listOf(kaseQuote("HSBK", fetchedAt = "2026-10-16T13:30:00Z"))

        val report = service(on = SATURDAY).refreshLocalMarkets()

        assertEquals(1, report.upToDate)
        verify(exactly = 0) { kaseClient.security(any()) }
    }

    @Test
    fun `an ordinary refresh on a Sunday does not ask KASE for a ticker fetched on Friday`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.STOCK) } returns
            listOf(kaseQuote("HSBK", fetchedAt = "2026-10-16T13:30:00Z"))

        service(on = SUNDAY).refresh()

        verify(exactly = 0) { kaseClient.security(any()) }
    }

    @Test
    fun `on a Saturday a US stock fetched on Friday is fetched again, for Friday's close`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "VOO.US"))
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.STOCK) } returns
            listOf(usQuote("VOO.US", fetchedAt = "2026-10-16T03:00:00Z"))
        every { client.stockPrice("VOO") } returns StockPriceQuote(price = BigDecimal("600"), currency = "USD")

        service(on = SATURDAY).refresh()

        verify(exactly = 1) { client.stockPrice("VOO") }
    }

    @Test
    fun `on a Monday a US stock fetched on Saturday is not asked for again`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "VOO.US"))
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.STOCK) } returns
            listOf(usQuote("VOO.US", fetchedAt = "2026-10-17T03:00:00Z"))

        val report = service(on = MONDAY).refresh()

        assertEquals(1, report.upToDate)
        verify(exactly = 0) { client.stockPrice(any()) }
    }

    @Test
    fun `on a Monday a US stock last fetched on Friday is fetched, since Saturday's fetch was missed`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "VOO.US"))
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.STOCK) } returns
            listOf(usQuote("VOO.US", fetchedAt = "2026-10-16T03:00:00Z"))
        every { client.stockPrice("VOO") } returns StockPriceQuote(price = BigDecimal("600"), currency = "USD")

        service(on = MONDAY).refresh()

        verify(exactly = 1) { client.stockPrice("VOO") }
    }

    @Test
    fun `a coin is still fetched on a Sunday`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.CRYPTO, "BTC/USD"))
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.CRYPTO) } returns
            listOf(
                MarketQuote(
                    kind = QuoteKind.CRYPTO,
                    symbol = "BTC/USD",
                    price = BigDecimal("61000"),
                    currency = "USD",
                    fetchedAt = Instant.parse("2026-10-17T03:00:00Z"),
                ),
            )
        every { client.cryptoPrice("BTCUSDT") } returns CryptoPriceQuote(BigDecimal("61000.5"))

        service(on = SUNDAY).refresh()

        verify(exactly = 1) { client.cryptoPrice("BTCUSDT") }
    }

    @Test
    fun `a failed call keeps the previous quote and still counts against the cap`() {
        every { accountRepository.findActiveCurrencies() } returns listOf("USD")
        every { client.exchangeRate(any()) } throws mockk<FeignException>(relaxed = true)
        val usage = slot<MarketDataUsage>()
        every { usageRepository.save(capture(usage)) } answers { firstArg() }

        val report = service().refresh()

        assertEquals(1, report.failed)
        assertEquals(1, usage.captured.calls)
        verify(exactly = 0) { quoteRepository.save(any<MarketQuote>()) }
    }

    @Test
    fun `an answer with no price is a failure, not a quote`() {
        every { accountRepository.findActiveCurrencies() } returns listOf("USD")
        every { client.exchangeRate(any()) } returns ExchangeRateQuote(null)

        val report = service().refresh()

        assertEquals(1, report.failed)
    }

    @Test
    fun `a coin held in a crypto account is priced against the dollar stablecoin and stored as dollars`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.CRYPTO, "BTC/USD"))
        every { client.cryptoPrice("BTCUSDT") } returns CryptoPriceQuote(BigDecimal("61000.5"))
        val saved = slot<MarketQuote>()
        every { quoteRepository.save(capture(saved)) } answers { firstArg() }

        service().refresh()

        assertEquals(QuoteKind.CRYPTO to "USD", saved.captured.kind to saved.captured.currency)
    }

    @Test
    fun `a ticker held in a broker account is priced by the stock API in the currency it reports`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "VOO.US"))
        every { client.stockPrice("VOO") } returns StockPriceQuote(price = BigDecimal("600"), currency = "usd", exchange = "AMEX")
        val saved = slot<MarketQuote>()
        every { quoteRepository.save(capture(saved)) } answers { firstArg() }

        service().refresh()

        assertEquals("USD" to "AMEX", saved.captured.currency to saved.captured.exchange)
    }

    // Markets: a stock trade says where it trades, and that, not the account's currency, says who prices it.

    @Test
    fun `a stock on AIX is priced by AIX at its closing price, from its own row of the search`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "CORE", market = Market.AIX))
        every { aixClient.records("CORE") } returns
            listOf(
                AixRecord(secCode = "CORE.K", currency = "KZT", icp = null, lastTrade = BigDecimal("4636.6")),
                AixRecord(secCode = "CORE", currency = "USD", icp = BigDecimal("9.7"), lastTrade = BigDecimal("9.75")),
            )
        val saved = slot<MarketQuote>()
        every { quoteRepository.save(capture(saved)) } answers { firstArg() }

        service().refreshLocalMarkets()

        assertEquals(
            listOf(Market.AIX, "CORE", BigDecimal("9.7"), "USD", "AIX"),
            saved.captured.let { listOf(it.market, it.symbol, it.price, it.currency, it.exchange) },
        )
    }

    @Test
    fun `the last deal is used when AIX gives no closing price`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "CORE.K", "KZT", Market.AIX))
        every { aixClient.records("CORE.K") } returns
            listOf(AixRecord(secCode = "CORE.K", currency = "KZT", lastTrade = BigDecimal("4636.6")))
        val saved = slot<MarketQuote>()
        every { quoteRepository.save(capture(saved)) } answers { firstArg() }

        service().refreshLocalMarkets()

        assertEquals(BigDecimal("4636.6"), saved.captured.price)
    }

    @Test
    fun `a ticker AIX's search does not return exactly is a failure`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "CORE", market = Market.AIX))
        every { aixClient.records("CORE") } returns listOf(AixRecord(secCode = "CORE.K", currency = "KZT", icp = BigDecimal("4600")))

        val report = service().refreshLocalMarkets()

        assertEquals(1, report.failed)
    }

    @Test
    fun `a KASE share held in a USD account is priced by KASE, not API Ninjas`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "CORE_KZ", market = Market.KASE))

        service().refresh()

        verify(exactly = 1) { kaseClient.security("CORE_KZ") }
        verify(exactly = 0) { client.stockPrice(any()) }
    }

    @Test
    fun `a US stock held in a KZT account is asked of API Ninjas, never of KASE`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "VWO.US", currency = "KZT"))
        every { client.stockPrice("VWO") } returns StockPriceQuote(price = BigDecimal("50"), currency = "USD")

        service().refresh()

        verify(exactly = 1) { client.stockPrice("VWO") }
        verify(exactly = 0) { kaseClient.security(any()) }
    }

    @Test
    fun `one ticker's KASE and AIX prices are kept apart`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", "KZT", Market.AIX))
        val onKase = kaseQuote("HSBK", fetchedAt = "2026-09-10T04:00:00Z")
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.STOCK) } returns listOf(onKase)
        every { aixClient.records("HSBK") } returns listOf(AixRecord(secCode = "HSBK", currency = "KZT", icp = BigDecimal("378.8")))
        val saved = slot<MarketQuote>()
        every { quoteRepository.save(capture(saved)) } answers { firstArg() }

        service().refresh()

        assertEquals(false to Market.AIX, (saved.captured === onKase) to saved.captured.market)
    }

    @Test
    fun `a KASE quote stored before markets existed is updated in place and gets its market`() {
        every { transactionRepository.findAllTrades() } returns listOf(opening(AccountType.BROKER, "HSBK", currency = "KZT"))
        val stored = kaseQuote("HSBK", fetchedAt = "2026-09-09T13:30:00Z")
        every { quoteRepository.findAllByKindOrderBySymbol(QuoteKind.STOCK) } returns listOf(stored)
        val saved = slot<MarketQuote>()
        every { quoteRepository.save(capture(saved)) } answers { firstArg() }

        service().refreshLocalMarkets()

        assertEquals(true to Market.KASE, (saved.captured === stored) to saved.captured.market)
    }

    @Test
    fun `KASE's own spelling and currency are what a lookup reports`() {
        every { kaseClient.security("hsbkb2") } returns KaseSecurity(code = "HSBKb2", currencyType = "USD")

        assertEquals(Listing.Found(code = "HSBKb2", currency = "USD"), service().lookUp(Market.KASE, "hsbkb2"))
    }

    @Test
    fun `a ticker KASE answers with a 404 is not listed`() {
        every { kaseClient.security("NOPE") } throws mockk<FeignException.NotFound>(relaxed = true)

        assertEquals(Listing.NotListed, service().lookUp(Market.KASE, "NOPE"))
    }

    @Test
    fun `a KASE that cannot be reached leaves a lookup unknown rather than failing it`() {
        every { kaseClient.security(any()) } throws mockk<FeignException>(relaxed = true)

        assertEquals(Listing.Unknown, service().lookUp(Market.KASE, "HSBK"))
    }

    @Test
    fun `a blank KASE currency is reported as not known`() {
        every { kaseClient.security("HSBKb25") } returns KaseSecurity(code = "HSBKb25", currencyType = "")

        assertEquals(Listing.Found(code = "HSBKb25", currency = null), service().lookUp(Market.KASE, "HSBKb25"))
    }

    @Test
    fun `an AIX lookup picks the exact code out of the search, case aside`() {
        every { aixClient.records("core") } returns
            listOf(AixRecord(secCode = "CORE", currency = "USD"), AixRecord(secCode = "CORE.K", currency = "KZT"))

        assertEquals(Listing.Found(code = "CORE", currency = "USD"), service().lookUp(Market.AIX, "core"))
    }

    @Test
    fun `a ticker missing from AIX's search is not listed`() {
        every { aixClient.records("ZZZQ") } returns emptyList()

        assertEquals(Listing.NotListed, service().lookUp(Market.AIX, "ZZZQ"))
    }

    @Test
    fun `the US market is never asked on entry, since every call spends quota`() {
        assertEquals(Listing.Unknown, service().lookUp(Market.US, "VOO.US"))
        verify(exactly = 0) { client.stockPrice(any()) }
    }

    private fun opening(
        accountType: AccountType,
        ticker: String,
        currency: String = "USD",
        market: Market? = null,
    ) = Transaction(
        type = TransactionType.TRADE,
        amount = BigDecimal("100.0000"),
        currency = currency,
        exchangeRate = BigDecimal("500"),
        amountKzt = BigDecimal("50000.0000"),
        toAmount = null,
        occurredOn = today,
        account = account(user(), currency = currency, type = accountType),
        toAccount = null,
        category = null,
        note = null,
        tradeSide = TradeSide.OPENING,
        ticker = ticker,
        market = market,
        quantity = BigDecimal("1"),
        unitPrice = BigDecimal("100"),
    )

    /** Each read returns a fresh copy of the last saved count, as a database read would. */
    private fun storeUsageLikeTheDatabase() {
        val saved = AtomicReference<Int?>(null)
        every { usageRepository.findByKindAndDay(QuoteKind.CURRENCY, today) } answers {
            saved.get()?.let { MarketDataUsage(kind = QuoteKind.CURRENCY, day = today, calls = it) }
        }
        every { usageRepository.save(any<MarketDataUsage>()) } answers {
            firstArg<MarketDataUsage>().also { saved.set(it.calls) }
        }
    }

    private fun service(
        apiKey: String = "key",
        dailyLimit: Int = 30,
        on: LocalDate = today,
    ) = MarketDataServiceImpl(
        client = client,
        kaseClient = kaseClient,
        aixClient = aixClient,
        quoteRepository = quoteRepository,
        usageRepository = usageRepository,
        transactionRepository = transactionRepository,
        accountRepository = accountRepository,
        properties =
            AppProperties(
                timezone = ALMATY,
                jwt = AppProperties.JwtProperties(secret = "0123456789abcdef0123456789abcdef", expiryDays = 30),
                marketData = AppProperties.MarketDataProperties(apiKey = apiKey, dailyLimit = dailyLimit),
            ),
        clock = fixedClock(on),
    )

    private fun usQuote(
        ticker: String,
        fetchedAt: String,
    ) = MarketQuote(
        kind = QuoteKind.STOCK,
        symbol = ticker,
        price = BigDecimal("590"),
        currency = "USD",
        fetchedAt = Instant.parse(fetchedAt),
        exchange = "AMEX",
    )

    private fun kaseQuote(
        ticker: String,
        fetchedAt: String,
    ) = MarketQuote(
        kind = QuoteKind.STOCK,
        symbol = ticker,
        price = BigDecimal("370"),
        currency = "KZT",
        fetchedAt = Instant.parse(fetchedAt),
        exchange = "KASE",
    )

    private fun rate(
        currency: String,
        fetchedAt: String,
    ) = MarketQuote(
        kind = QuoteKind.CURRENCY,
        symbol = currency,
        price = BigDecimal("500"),
        currency = "KZT",
        fetchedAt = Instant.parse(fetchedAt),
    )
}

/**
 * Long enough for an unguarded second refresh to read the count and reach the
 * API while the first is still mid-call; a guarded one just waits it out.
 */
private const val SECOND_REFRESH_HEAD_START_MS = 300L

private val SATURDAY = LocalDate.of(2026, 10, 17)
private val SUNDAY = LocalDate.of(2026, 10, 18)
private val MONDAY = LocalDate.of(2026, 10, 19)
