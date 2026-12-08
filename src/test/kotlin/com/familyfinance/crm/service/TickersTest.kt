package com.familyfinance.crm.service

import com.familyfinance.crm.account
import com.familyfinance.crm.domain.AccountType
import com.familyfinance.crm.domain.Market
import com.familyfinance.crm.exception.ValidationException
import com.familyfinance.crm.user
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

class TickersTest {
    private val owner = user()
    private val crypto = account(owner, currency = "USD", type = AccountType.CRYPTO)
    private val usdBroker = account(owner, currency = "USD", type = AccountType.BROKER)
    private val kztBroker = account(owner, currency = "KZT", type = AccountType.BROKER)

    @Test
    fun `a coin is written as a pair quoted in the account's currency`() {
        assertEquals("TON/USD", normalizeTicker(" ton/usd ", crypto))
    }

    @Test
    fun `rejects a coin written without what it is quoted in`() {
        assertThrows<ValidationException> { normalizeTicker("TON", crypto) }
    }

    @Test
    fun `rejects a coin quoted in a currency other than the account's`() {
        assertThrows<ValidationException> { normalizeTicker("TON/EUR", crypto) }
    }

    @Test
    fun `a stock in a foreign-currency broker account carries its exchange`() {
        assertEquals("VEA.US", normalizeTicker("vea.us", usdBroker))
    }

    @Test
    fun `rejects a stock without an exchange in a foreign-currency broker account`() {
        assertThrows<ValidationException> { normalizeTicker("VEA", usdBroker) }
    }

    @Test
    fun `a coin pair is accepted in a foreign-currency broker account`() {
        assertEquals("GRAM/USD", normalizeTicker("gram/usd", usdBroker))
    }

    @Test
    fun `a crypto account takes coins only`() {
        assertThrows<ValidationException> { normalizeTicker("VEA.US", crypto) }
    }

    @Test
    fun `a stock in a KZT broker account is the plain ticker`() {
        assertEquals("HSBK", normalizeTicker("hsbk", kztBroker))
    }

    @Test
    fun `rejects an exchange suffix in a KZT broker account`() {
        assertThrows<ValidationException> { normalizeTicker("HSBK.US", kztBroker) }
    }

    // With a market picked.

    @Test
    fun `a US stock keeps its suffix and is uppercased`() {
        assertEquals(TradeAsset("VEA.US", Market.US), normalizeAsset("vea.us", Market.US, usdBroker))
    }

    @Test
    fun `rejects a US stock without its suffix`() {
        assertThrows<ValidationException> { normalizeAsset("VEA", Market.US, usdBroker) }
    }

    @Test
    fun `rejects a US stock in a KZT account`() {
        val error = assertThrows<ValidationException> { normalizeAsset("VWO.US", Market.US, kztBroker) }

        assertEquals(setOf("market"), error.fieldErrors.keys)
    }

    @Test
    fun `a KASE or AIX code keeps the market's spelling, punctuation and case included`() {
        assertEquals(TradeAsset("HSBKb2", Market.KASE), normalizeAsset(" HSBKb2 ", Market.KASE, usdBroker))
    }

    @Test
    fun `an AIX code may carry a dot`() {
        assertEquals(TradeAsset("CORE.K", Market.AIX), normalizeAsset("CORE.K", Market.AIX, kztBroker))
    }

    @Test
    fun `rejects a market on a coin`() {
        val error = assertThrows<ValidationException> { normalizeAsset("GRAM/USD", Market.US, usdBroker) }

        assertEquals(setOf("market"), error.fieldErrors.keys)
    }

    @Test
    fun `a crypto account takes no stock even with a market`() {
        assertThrows<ValidationException> { normalizeAsset("CORE", Market.AIX, crypto) }
    }

    @Test
    fun `without a market a plain ticker in a KZT account is a KASE share`() {
        assertEquals(TradeAsset("HSBK", Market.KASE), normalizeAsset("hsbk", null, kztBroker))
    }

    @Test
    fun `without a market a suffixed ticker is a US stock`() {
        assertEquals(TradeAsset("VEA.US", Market.US), normalizeAsset("vea.us", null, usdBroker))
    }

    @Test
    fun `a stored US ticker in a KZT account is read as a US stock`() {
        assertEquals(Market.US, legacyMarket("VWO.US", kztBroker))
    }

    @Test
    fun `a stored coin has no market`() {
        assertEquals(null, legacyMarket("BTC/USD", usdBroker))
    }

    @Test
    fun `a market's own spelling replaces what was typed`() {
        val asset = resolveAsset("hsbkb2", Market.KASE, usdBroker) { _, _ -> Listing.Found(code = "HSBKb2", currency = "USD") }

        assertEquals("HSBKb2", asset.ticker)
    }

    @Test
    fun `rejects a listing quoted in another currency than the account's`() {
        assertThrows<ValidationException> {
            resolveAsset("CORE", Market.AIX, kztBroker) { _, _ -> Listing.Found(code = "CORE", currency = "USD") }
        }
    }

    @Test
    fun `a listing whose currency the market does not give is taken as it is`() {
        val asset = resolveAsset("HSBKb25", Market.KASE, kztBroker) { _, _ -> Listing.Found(code = "HSBKb25", currency = null) }

        assertEquals(TradeAsset("HSBKb25", Market.KASE), asset)
    }

    @Test
    fun `a coin is never looked up`() {
        val asset = resolveAsset("gram/usd", null, usdBroker) { _, _ -> error("a coin has no market to ask") }

        assertEquals(TradeAsset("GRAM/USD", null), asset)
    }

    @Test
    fun `a dollar coin pair is asked for against the dollar stablecoin`() {
        assertEquals("TONUSDT", cryptoApiSymbol("TON/USD"))
    }

    @Test
    fun `a US stock is asked for without its suffix`() {
        assertEquals("VEA", stockApiSymbol("VEA.US"))
    }

    @Test
    fun `a stock on any other exchange keeps its suffix`() {
        assertEquals("HSBK.IL", stockApiSymbol("HSBK.IL"))
    }
}
