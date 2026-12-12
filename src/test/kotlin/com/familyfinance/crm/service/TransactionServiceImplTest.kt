package com.familyfinance.crm.service

import com.familyfinance.crm.account
import com.familyfinance.crm.category
import com.familyfinance.crm.domain.Account
import com.familyfinance.crm.domain.AccountType
import com.familyfinance.crm.domain.CategoryKind
import com.familyfinance.crm.domain.Market
import com.familyfinance.crm.domain.MarketQuote
import com.familyfinance.crm.domain.QuoteKind
import com.familyfinance.crm.domain.ShareAccess
import com.familyfinance.crm.domain.TradeSide
import com.familyfinance.crm.domain.Transaction
import com.familyfinance.crm.domain.TransactionType
import com.familyfinance.crm.dto.CreateTransactionRequest
import com.familyfinance.crm.dto.ReconcileRequest
import com.familyfinance.crm.dto.UpdateTransactionRequest
import com.familyfinance.crm.exception.ConflictException
import com.familyfinance.crm.exception.CurrencyMismatchException
import com.familyfinance.crm.exception.NotFoundException
import com.familyfinance.crm.exception.ValidationException
import com.familyfinance.crm.fixedClock
import com.familyfinance.crm.idValue
import com.familyfinance.crm.repository.TransactionRepository
import com.familyfinance.crm.topic
import com.familyfinance.crm.user
import com.familyfinance.crm.withId
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.Optional
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransactionServiceImplTest {
    private val transactionRepository = mockk<TransactionRepository>()
    private val accountService = mockk<AccountService>()
    private val categoryService = mockk<CategoryService>()
    private val topicService = mockk<TopicService>()
    private val marketDataService = mockk<MarketDataService>()
    private val today = LocalDate.of(2026, 9, 10)
    private val service =
        TransactionServiceImpl(
            transactionRepository = transactionRepository,
            accountService = accountService,
            categoryService = categoryService,
            topicService = topicService,
            marketDataService = marketDataService,
            clock = fixedClock(today),
        )

    private val owner = user()

    /** Everything [TransactionRepository.save] was given, in order. */
    private val saved = mutableListOf<Transaction>()

    init {
        every { transactionRepository.save(any<Transaction>()) } answers { firstArg<Transaction>().withId().also { saved += it } }
        every { marketDataService.lookUp(any(), any()) } returns Listing.Unknown
    }

    @Test
    fun `income increases the account balance`() {
        val account = account(owner, balance = "100")
        every { accountService.getOwnedBy(account.idValue, owner) } returns account

        service.create(owner, request(TransactionType.INCOME, "50", account.idValue))

        assertEquals(BigDecimal("150"), account.balance)
    }

    @Test
    fun `expense decreases the account balance below zero when needed`() {
        val account = account(owner, balance = "20")
        every { accountService.getOwnedBy(account.idValue, owner) } returns account

        service.create(owner, request(TransactionType.EXPENSE, "50", account.idValue))

        assertEquals(BigDecimal("-30"), account.balance)
    }

    @Test
    fun `same-currency transfer moves the amount between both accounts`() {
        val source = account(owner, balance = "100")
        val destination = account(owner, balance = "10")
        every { accountService.getOwnedBy(source.idValue, owner) } returns source
        every { accountService.getOwnedBy(destination.idValue, owner) } returns destination

        val transaction =
            service.create(
                owner,
                request(TransactionType.TRANSFER, "40", source.idValue, toAccountId = destination.id),
            )

        assertEquals(BigDecimal("60"), source.balance)
        assertEquals(BigDecimal("50"), destination.balance)
        assertNull(transaction.toAmount)
    }

    @Test
    fun `cross-currency transfer credits the destination its own amount`() {
        val source = account(owner, balance = "500", currency = "USD")
        val destination = account(owner, balance = "0", currency = "KZT")
        every { accountService.getOwnedBy(source.idValue, owner) } returns source
        every { accountService.getOwnedBy(destination.idValue, owner) } returns destination

        service.create(
            owner,
            request(
                TransactionType.TRANSFER,
                "100",
                source.idValue,
                toAccountId = destination.id,
                toAmount = BigDecimal("48000"),
                exchangeRate = BigDecimal("480"),
            ),
        )

        assertEquals(BigDecimal("400"), source.balance)
        assertEquals(BigDecimal("48000"), destination.balance)
    }

    @Test
    fun `a transfer between two dollar accounts takes the latest market rate when none is given`() {
        val source = account(owner, balance = "500", currency = "USD")
        val destination = account(owner, currency = "USD")
        every { accountService.getOwnedBy(source.idValue, owner) } returns source
        every { accountService.getOwnedBy(destination.idValue, owner) } returns destination
        every { marketDataService.rates() } returns listOf(usdRate("512.5"))

        val transaction =
            service.create(owner, request(TransactionType.TRANSFER, "100", source.idValue, toAccountId = destination.id))

        assertEquals(BigDecimal("512.5") to BigDecimal("51250.0000"), transaction.exchangeRate to transaction.amountKzt)
    }

    @Test
    fun `a transfer between two dollar accounts without a rate is rejected when no market rate is stored`() {
        val source = account(owner, currency = "USD")
        val destination = account(owner, currency = "USD")
        every { accountService.getOwnedBy(source.idValue, owner) } returns source
        every { accountService.getOwnedBy(destination.idValue, owner) } returns destination
        every { marketDataService.rates() } returns emptyList()

        val error =
            assertThrows<ValidationException> {
                service.create(owner, request(TransactionType.TRANSFER, "100", source.idValue, toAccountId = destination.id))
            }

        assertEquals(setOf("exchangeRate"), error.fieldErrors.keys)
    }

    @Test
    fun `a transfer into a KZT account without a rate takes the one its two amounts imply`() {
        val source = account(owner, balance = "500", currency = "USD")
        val destination = account(owner, currency = "KZT")
        every { accountService.getOwnedBy(source.idValue, owner) } returns source
        every { accountService.getOwnedBy(destination.idValue, owner) } returns destination

        val transaction =
            service.create(
                owner,
                request(
                    TransactionType.TRANSFER,
                    "100",
                    source.idValue,
                    toAccountId = destination.id,
                    toAmount = BigDecimal("48035"),
                ),
            )

        assertEquals(BigDecimal("480.350000"), transaction.exchangeRate)
    }

    @Test
    fun `a rate given on a transfer is kept rather than the market one`() {
        val source = account(owner, balance = "500", currency = "USD")
        val destination = account(owner, currency = "USD")
        every { accountService.getOwnedBy(source.idValue, owner) } returns source
        every { accountService.getOwnedBy(destination.idValue, owner) } returns destination

        val transaction =
            service.create(
                owner,
                request(
                    TransactionType.TRANSFER,
                    "100",
                    source.idValue,
                    toAccountId = destination.id,
                    exchangeRate = BigDecimal("480"),
                ),
            )

        assertEquals(BigDecimal("480"), transaction.exchangeRate)
        verify(exactly = 0) { marketDataService.rates() }
    }

    @Test
    fun `rejects a cross-currency transfer without toAmount`() {
        val source = account(owner, currency = "USD")
        val destination = account(owner, currency = "KZT")
        every { accountService.getOwnedBy(source.idValue, owner) } returns source
        every { accountService.getOwnedBy(destination.idValue, owner) } returns destination

        assertThrows<CurrencyMismatchException> {
            service.create(
                owner,
                request(
                    TransactionType.TRANSFER,
                    "100",
                    source.idValue,
                    toAccountId = destination.id,
                    exchangeRate = BigDecimal("480"),
                ),
            )
        }
    }

    @Test
    fun `rejects a redundant toAmount on a same-currency transfer`() {
        val source = account(owner)
        val destination = account(owner)
        every { accountService.getOwnedBy(source.idValue, owner) } returns source
        every { accountService.getOwnedBy(destination.idValue, owner) } returns destination

        assertThrows<CurrencyMismatchException> {
            service.create(
                owner,
                request(
                    TransactionType.TRANSFER,
                    "100",
                    source.idValue,
                    toAccountId = destination.id,
                    toAmount = BigDecimal("100"),
                ),
            )
        }
    }

    @Test
    fun `rejects a future occurredOn`() {
        val account = account(owner)
        every { accountService.getOwnedBy(account.idValue, owner) } returns account

        val error =
            assertThrows<ValidationException> {
                service.create(
                    owner,
                    request(TransactionType.EXPENSE, "10", account.idValue, occurredOn = today.plusDays(1)),
                )
            }

        assertEquals(mapOf("occurredOn" to "must not be in the future"), error.fieldErrors)
    }

    @Test
    fun `rejects a zero amount`() {
        val account = account(owner)
        every { accountService.getOwnedBy(account.idValue, owner) } returns account

        assertThrows<ValidationException> {
            service.create(owner, request(TransactionType.EXPENSE, "0", account.idValue))
        }
    }

    @Test
    fun `rejects creating an ADJUSTMENT directly`() {
        val error =
            assertThrows<ValidationException> {
                service.create(owner, request(TransactionType.ADJUSTMENT, "10", UUID.randomUUID()))
            }

        assertTrue(error.message.contains("reconcile"))
    }

    @Test
    fun `rejects an income transaction categorised as an expense`() {
        val account = account(owner)
        val expenseCategory = category(owner, kind = CategoryKind.EXPENSE)
        every { accountService.getOwnedBy(account.idValue, owner) } returns account
        every { categoryService.getOwnedBy(expenseCategory.idValue, owner) } returns expenseCategory

        assertThrows<ValidationException> {
            service.create(
                owner,
                request(TransactionType.INCOME, "10", account.idValue, categoryId = expenseCategory.id),
            )
        }
    }

    @Test
    fun `converts a foreign expense to KZT at the supplied rate`() {
        val usd = account(owner, balance = "1000", currency = "USD")
        every { accountService.getOwnedBy(usd.idValue, owner) } returns usd

        val transaction =
            service.create(
                owner,
                request(TransactionType.EXPENSE, "15", usd.idValue, exchangeRate = BigDecimal("480")),
            )

        assertEquals(BigDecimal("15"), transaction.amount)
        assertEquals("USD", transaction.currency)
        assertEquals(BigDecimal("7200.0000"), transaction.amountKzt)
        assertEquals(BigDecimal("985"), usd.balance)
    }

    @Test
    fun `requires a rate for a foreign-currency account`() {
        val usd = account(owner, currency = "USD")
        every { accountService.getOwnedBy(usd.idValue, owner) } returns usd

        val error =
            assertThrows<ValidationException> {
                service.create(owner, request(TransactionType.EXPENSE, "15", usd.idValue))
            }

        assertEquals(setOf("exchangeRate"), error.fieldErrors.keys)
    }

    @Test
    fun `defaults the rate to 1 for a KZT account`() {
        val account = account(owner, balance = "100")
        every { accountService.getOwnedBy(account.idValue, owner) } returns account

        val transaction = service.create(owner, request(TransactionType.EXPENSE, "30", account.idValue))

        assertEquals(BigDecimal.ONE, transaction.exchangeRate)
        assertEquals(BigDecimal("30.0000"), transaction.amountKzt)
    }

    @Test
    fun `rejects a rate other than 1 on a KZT account`() {
        val account = account(owner)
        every { accountService.getOwnedBy(account.idValue, owner) } returns account

        assertThrows<ValidationException> {
            service.create(
                owner,
                request(TransactionType.EXPENSE, "30", account.idValue, exchangeRate = BigDecimal("480")),
            )
        }
    }

    @Test
    fun `correcting a mistyped rate re-derives the KZT figure`() {
        val usd = account(owner, balance = "1000", currency = "USD")
        every { accountService.getOwnedBy(usd.idValue, owner) } returns usd
        val transaction =
            service.create(
                owner,
                request(TransactionType.EXPENSE, "15", usd.idValue, exchangeRate = BigDecimal("48")),
            )
        every { transactionRepository.findDetailedById(transaction.idValue) } returns transaction

        val updated =
            service.update(
                transaction.idValue,
                owner,
                UpdateTransactionRequest(exchangeRate = BigDecimal("480")),
            )

        assertEquals(BigDecimal("7200.0000"), updated.amountKzt)
        // The account is in USD, so its balance never moved.
        assertEquals(BigDecimal("985"), usd.balance)
    }

    @Test
    fun `deleting an expense restores the balance it removed`() {
        val account = account(owner, balance = "100")
        every { accountService.getOwnedBy(account.idValue, owner) } returns account
        val transaction = service.create(owner, request(TransactionType.EXPENSE, "30", account.idValue))
        every { transactionRepository.findDetailedById(transaction.idValue) } returns transaction

        service.softDelete(transaction.idValue, owner)

        assertEquals(BigDecimal("100"), account.balance)
        assertTrue(transaction.isDeleted)
    }

    @Test
    fun `deleting a cross-currency transfer reverses both sides`() {
        val source = account(owner, balance = "500", currency = "USD")
        val destination = account(owner, balance = "0", currency = "KZT")
        every { accountService.getOwnedBy(source.idValue, owner) } returns source
        every { accountService.getOwnedBy(destination.idValue, owner) } returns destination
        val transaction =
            service.create(
                owner,
                request(
                    TransactionType.TRANSFER,
                    "100",
                    source.idValue,
                    toAccountId = destination.id,
                    toAmount = BigDecimal("48000"),
                    exchangeRate = BigDecimal("480"),
                ),
            )
        every { transactionRepository.findDetailedById(transaction.idValue) } returns transaction

        service.softDelete(transaction.idValue, owner)

        assertEquals(BigDecimal("500"), source.balance)
        assertEquals(BigDecimal("0"), destination.balance)
    }

    @Test
    fun `editing the amount re-applies only the difference`() {
        val account = account(owner, balance = "100")
        every { accountService.getOwnedBy(account.idValue, owner) } returns account
        val transaction = service.create(owner, request(TransactionType.EXPENSE, "30", account.idValue))
        every { transactionRepository.findDetailedById(transaction.idValue) } returns transaction

        service.update(transaction.idValue, owner, UpdateTransactionRequest(amount = BigDecimal("50")))

        assertEquals(BigDecimal("50"), account.balance)
    }

    @Test
    fun `reconcile writes an ADJUSTMENT for the delta and lands on the actual balance`() {
        val account = account(owner, balance = "100")
        every { accountService.getOwnedBy(account.idValue, owner) } returns account

        val adjustment =
            service.reconcile(
                account.idValue,
                owner,
                ReconcileRequest(actualBalance = BigDecimal("80"), note = "bank fee"),
            )

        assertEquals(TransactionType.ADJUSTMENT, adjustment.type)
        assertEquals(BigDecimal("-20"), adjustment.amount)
        assertNull(adjustment.category)
        assertEquals(BigDecimal("80"), account.balance)
    }

    @Test
    fun `reconcile rejects a balance that already matches`() {
        val account = account(owner, balance = "100")
        every { accountService.getOwnedBy(account.idValue, owner) } returns account

        assertThrows<ValidationException> {
            service.reconcile(account.idValue, owner, ReconcileRequest(actualBalance = BigDecimal("100.00")))
        }
    }

    @Test
    fun `editing both amounts of a cross-currency transfer moves each side by its own figure`() {
        val source = account(owner, balance = "1000", currency = "KZT")
        val destination = account(owner, balance = "0", currency = "USD")
        val transfer = crossCurrencyTransfer(source, destination, amount = "478", toAmount = "1")

        service.update(
            transfer.idValue,
            owner,
            UpdateTransactionRequest(amount = BigDecimal("956"), toAmount = BigDecimal("2")),
        )

        assertEquals(BigDecimal("44"), source.balance)
        assertEquals(BigDecimal("2"), destination.balance)
    }

    @Test
    fun `editing only the destination amount leaves the source balance alone`() {
        val source = account(owner, balance = "1000", currency = "KZT")
        val destination = account(owner, balance = "0", currency = "USD")
        val transfer = crossCurrencyTransfer(source, destination, amount = "478", toAmount = "1")

        service.update(transfer.idValue, owner, UpdateTransactionRequest(toAmount = BigDecimal("3")))

        assertEquals(BigDecimal("522"), source.balance)
        assertEquals(BigDecimal("3"), destination.balance)
    }

    @Test
    fun `rejects changing a cross-currency transfer's amount without a destination amount`() {
        val source = account(owner, balance = "1000", currency = "KZT")
        val destination = account(owner, balance = "0", currency = "USD")
        val transfer = crossCurrencyTransfer(source, destination, amount = "478", toAmount = "1")

        assertThrows<ValidationException> {
            service.update(transfer.idValue, owner, UpdateTransactionRequest(amount = BigDecimal("956")))
        }
    }

    @Test
    fun `rejects a destination amount on a transaction that is not a cross-currency transfer`() {
        val account = account(owner, balance = "100")
        val expense = transaction(TransactionType.EXPENSE, account, amount = "50")

        assertThrows<ValidationException> {
            service.update(expense.idValue, owner, UpdateTransactionRequest(toAmount = BigDecimal("10")))
        }
    }

    @Test
    fun `an expense may be attached to a topic on creation`() {
        val account = account(owner, balance = "100")
        val topic = topic(owner)
        every { accountService.getOwnedBy(account.idValue, owner) } returns account
        every { topicService.getOwnedBy(topic.idValue, owner) } returns topic

        val created =
            service.create(
                owner,
                request(TransactionType.EXPENSE, "50", account.idValue, topicId = topic.idValue),
            )

        assertEquals(topic, created.topic)
    }

    @Test
    fun `rejects attaching a transfer to a topic`() {
        val source = account(owner, balance = "100")
        val destination = account(owner)
        val topic = topic(owner)
        every { accountService.getOwnedBy(source.idValue, owner) } returns source
        every { accountService.getOwnedBy(destination.idValue, owner) } returns destination

        assertThrows<ValidationException> {
            service.create(
                owner,
                request(
                    type = TransactionType.TRANSFER,
                    amount = "50",
                    accountId = source.idValue,
                    toAccountId = destination.idValue,
                    topicId = topic.idValue,
                ),
            )
        }
    }

    @Test
    fun `editing a transaction's topic to null detaches it`() {
        val account = account(owner, balance = "100")
        val topic = topic(owner)
        val transaction = transaction(TransactionType.EXPENSE, account, amount = "30")
        transaction.topic = topic

        service.update(
            transaction.idValue,
            owner,
            UpdateTransactionRequest(topicId = Optional.empty()),
        )

        assertNull(transaction.topic)
    }

    @Test
    fun `list without filters queries the whole range with no account or category`() {
        every {
            transactionRepository.findForOwner(owner, today.minusMonths(1), today, null, null, null)
        } returns emptyList()

        service.list(owner = owner, from = today.minusMonths(1), to = today)

        verify { transactionRepository.findForOwner(owner, today.minusMonths(1), today, null, null, null) }
    }

    @Test
    fun `list passes an account filter through once it is confirmed to be the caller's`() {
        val account = account(owner)
        every { accountService.getOwnedBy(account.idValue, owner) } returns account
        every {
            transactionRepository.findForOwner(owner, today, today, account.idValue, null, null)
        } returns emptyList()

        service.list(owner = owner, from = today, to = today, accountId = account.idValue)

        verify { accountService.getOwnedBy(account.idValue, owner) }
    }

    @Test
    fun `list rejects an account that belongs to someone else`() {
        val strangersAccount = UUID.randomUUID()
        every { accountService.getOwnedBy(strangersAccount, owner) } throws NotFoundException("Account was not found")

        assertThrows<NotFoundException> {
            service.list(owner = owner, from = today, to = today, accountId = strangersAccount)
        }
    }

    @Test
    fun `list rejects a range longer than a year`() {
        assertThrows<ValidationException> {
            service.list(owner = owner, from = today.minusYears(1).minusDays(1), to = today)
        }
    }

    private fun crossCurrencyTransfer(
        source: Account,
        destination: Account,
        amount: String,
        toAmount: String,
    ): Transaction {
        every { accountService.getOwnedBy(source.idValue, owner) } returns source
        every { accountService.getOwnedBy(destination.idValue, owner) } returns destination
        return service
            .create(
                owner,
                request(
                    type = TransactionType.TRANSFER,
                    amount = amount,
                    accountId = source.idValue,
                    toAccountId = destination.idValue,
                    toAmount = BigDecimal(toAmount),
                ),
            ).also { every { transactionRepository.findDetailedById(it.idValue) } returns it }
    }

    // Phase 8 — sharing. History is the one read path here; everything else writes.

    @Test
    fun `history is readable by a viewer of the account, since a balance alone explains nothing`() {
        val viewer = user(email = "viewer@example.com")
        val theirs = account(owner)
        val row = transaction(TransactionType.EXPENSE, theirs, "100")
        every { accountService.getReadableBy(theirs.idValue, viewer) } returns
            Readable.Shared(resource = theirs, owner = owner, access = ShareAccess.VIEWER)
        every { transactionRepository.findHistory(theirs, today.minusDays(7), today) } returns listOf(row)

        val history = service.history(theirs.idValue, viewer, today.minusDays(7), today)

        assertEquals(listOf(row), history)
    }

    // Phase 5 — trades. A trade is a ledger row, so it moves cash like one.

    @Test
    fun `buying debits the broker account by quantity times price`() {
        val broker = account(owner, balance = "1000", currency = "USD", type = AccountType.BROKER)

        val trade = trade(broker, TradeSide.BUY, quantity = "2.5", unitPrice = "100", ticker = "VOO.US", exchangeRate = "500")

        assertEquals(BigDecimal("250.0000"), trade.amount)
        assertEquals(BigDecimal("125000.0000"), trade.amountKzt)
        assertEquals(BigDecimal("750.0000"), broker.balance)
    }

    @Test
    fun `a ticker is stored trimmed and uppercase`() {
        val broker = account(owner, balance = "1000", type = AccountType.BROKER)

        val trade = trade(broker, TradeSide.BUY, quantity = "1", unitPrice = "10", ticker = " voo ")

        assertEquals("VOO", trade.ticker)
    }

    @Test
    fun `an opening position moves no cash`() {
        val crypto = account(owner, balance = "40", type = AccountType.CRYPTO)

        trade(crypto, TradeSide.OPENING, quantity = "0.05", unitPrice = "30000000", ticker = "BTC/KZT")

        assertEquals(BigDecimal("40"), crypto.balance)
    }

    @Test
    fun `selling credits the account`() {
        val broker = account(owner, balance = "0", type = AccountType.BROKER)
        val bought = trade(broker, TradeSide.OPENING, quantity = "10", unitPrice = "100")
        every { transactionRepository.findTradesByAccount(broker) } returns listOf(bought)

        trade(broker, TradeSide.SELL, quantity = "4", unitPrice = "150")

        assertEquals(BigDecimal("600.0000"), broker.balance)
    }

    @Test
    fun `rejects selling more than the account holds`() {
        val broker = account(owner, balance = "0", type = AccountType.BROKER)
        val bought = trade(broker, TradeSide.OPENING, quantity = "10", unitPrice = "100")
        every { transactionRepository.findTradesByAccount(broker) } returns listOf(bought)

        val error =
            assertThrows<ValidationException> {
                trade(broker, TradeSide.SELL, quantity = "11", unitPrice = "150")
            }

        assertEquals(setOf("quantity"), error.fieldErrors.keys)
    }

    @Test
    fun `rejects a trade on an account that cannot hold assets`() {
        val bank = account(owner, balance = "1000", type = AccountType.BANK)

        val error =
            assertThrows<ValidationException> {
                trade(bank, TradeSide.BUY, quantity = "1", unitPrice = "10")
            }

        assertEquals(setOf("accountId"), error.fieldErrors.keys)
    }

    @Test
    fun `rejects an amount on a trade, since it is derived`() {
        val broker = account(owner, balance = "1000", type = AccountType.BROKER)
        every { accountService.getOwnedBy(broker.idValue, owner) } returns broker

        val error =
            assertThrows<ValidationException> {
                service.create(
                    owner,
                    tradeRequest(broker, TradeSide.BUY, quantity = "1", unitPrice = "10").copy(amount = BigDecimal("10")),
                )
            }

        assertEquals(setOf("amount"), error.fieldErrors.keys)
    }

    @Test
    fun `rejects a quantity finer than ten decimal places`() {
        val crypto = account(owner, balance = "1000", type = AccountType.CRYPTO)

        val error =
            assertThrows<ValidationException> {
                trade(crypto, TradeSide.BUY, quantity = "0.00000000001", unitPrice = "10", ticker = "BTC/KZT")
            }

        assertEquals(setOf("quantity"), error.fieldErrors.keys)
    }

    @Test
    fun `rejects trade fields on an expense`() {
        val account = account(owner, balance = "100")
        every { accountService.getOwnedBy(account.idValue, owner) } returns account

        val error =
            assertThrows<ValidationException> {
                service.create(
                    owner,
                    request(TransactionType.EXPENSE, "50", account.idValue).copy(ticker = "VOO"),
                )
            }

        assertEquals(setOf("ticker"), error.fieldErrors.keys)
    }

    @Test
    fun `correcting a trade's quantity re-applies the balance difference`() {
        val broker = account(owner, balance = "1000", type = AccountType.BROKER)
        val trade = trade(broker, TradeSide.BUY, quantity = "2", unitPrice = "100")
        every { transactionRepository.findTradesByAccount(broker) } returns listOf(trade)

        service.update(trade.idValue, owner, UpdateTransactionRequest(quantity = BigDecimal("3")))

        assertEquals(BigDecimal("300.0000"), trade.amount)
        assertEquals(BigDecimal("700.0000"), broker.balance)
    }

    @Test
    fun `rejects editing a trade's amount directly`() {
        val broker = account(owner, balance = "1000", type = AccountType.BROKER)
        val trade = trade(broker, TradeSide.BUY, quantity = "2", unitPrice = "100")

        assertThrows<ValidationException> {
            service.update(trade.idValue, owner, UpdateTransactionRequest(amount = BigDecimal("300")))
        }
    }

    @Test
    fun `deleting a purchase returns its cash`() {
        val broker = account(owner, balance = "1000", type = AccountType.BROKER)
        val trade = trade(broker, TradeSide.BUY, quantity = "2", unitPrice = "100")
        every { transactionRepository.findTradesByAccount(broker) } returns emptyList()

        service.softDelete(trade.idValue, owner)

        assertEquals(BigDecimal("1000.0000"), broker.balance)
    }

    @Test
    fun `rejects deleting a purchase that a later sale depends on`() {
        val broker = account(owner, balance = "1000", type = AccountType.BROKER)
        val bought = trade(broker, TradeSide.BUY, quantity = "2", unitPrice = "100")
        every { transactionRepository.findTradesByAccount(broker) } returns listOf(bought)
        val sold = trade(broker, TradeSide.SELL, quantity = "2", unitPrice = "120")
        // What is left once the purchase is gone: a sale of something never bought.
        every { transactionRepository.findTradesByAccount(broker) } returns listOf(sold)

        assertThrows<ConflictException> { service.softDelete(bought.idValue, owner) }
    }

    @Test
    fun `rejects shrinking a purchase below what was later sold`() {
        val broker = account(owner, balance = "1000", type = AccountType.BROKER)
        val bought = trade(broker, TradeSide.BUY, quantity = "2", unitPrice = "100")
        every { transactionRepository.findTradesByAccount(broker) } returns listOf(bought)
        val sold = trade(broker, TradeSide.SELL, quantity = "2", unitPrice = "120")
        every { transactionRepository.findTradesByAccount(broker) } returns listOf(bought, sold)

        assertThrows<ConflictException> {
            service.update(bought.idValue, owner, UpdateTransactionRequest(quantity = BigDecimal("1")))
        }
    }

    // Markets: a stock may only be bought from an account in the currency it is quoted in.

    @Test
    fun `a KASE share quoted in dollars can be bought from a USD account`() {
        val broker = account(owner, balance = "1000", currency = "USD", type = AccountType.BROKER)
        every { marketDataService.lookUp(Market.KASE, "CORE_KZ") } returns Listing.Found(code = "CORE_KZ", currency = "USD")

        val trade =
            trade(broker, TradeSide.BUY, quantity = "1", unitPrice = "10", ticker = "CORE_KZ", exchangeRate = "500", market = Market.KASE)

        assertEquals("CORE_KZ" to Market.KASE, trade.ticker to trade.market)
    }

    @Test
    fun `a KASE share quoted in dollars cannot be bought from a KZT account`() {
        val broker = account(owner, balance = "100000", type = AccountType.BROKER)
        every { marketDataService.lookUp(Market.KASE, "CORE_KZ") } returns Listing.Found(code = "CORE_KZ", currency = "USD")

        val error =
            assertThrows<ValidationException> {
                trade(broker, TradeSide.BUY, quantity = "1", unitPrice = "5000", ticker = "CORE_KZ", market = Market.KASE)
            }

        assertEquals(setOf("ticker"), error.fieldErrors.keys)
    }

    @Test
    fun `a US stock cannot be bought from a KZT account`() {
        val broker = account(owner, balance = "100000", type = AccountType.BROKER)

        val error =
            assertThrows<ValidationException> {
                trade(broker, TradeSide.BUY, quantity = "1", unitPrice = "30000", ticker = "VWO.US", market = Market.US)
            }

        assertEquals(setOf("market"), error.fieldErrors.keys)
    }

    @Test
    fun `a ticker is stored as its market spells it`() {
        val broker = account(owner, balance = "1000", currency = "USD", type = AccountType.BROKER)
        every { marketDataService.lookUp(Market.KASE, "hsbkb2") } returns Listing.Found(code = "HSBKb2", currency = "USD")

        val trade =
            trade(broker, TradeSide.BUY, quantity = "1", unitPrice = "100", ticker = "hsbkb2", exchangeRate = "500", market = Market.KASE)

        assertEquals("HSBKb2", trade.ticker)
    }

    @Test
    fun `rejects a ticker its market does not list`() {
        val broker = account(owner, balance = "1000", type = AccountType.BROKER)
        every { marketDataService.lookUp(Market.AIX, "NOPE") } returns Listing.NotListed

        assertThrows<ValidationException> {
            trade(broker, TradeSide.BUY, quantity = "1", unitPrice = "10", ticker = "NOPE", market = Market.AIX)
        }
    }

    @Test
    fun `a market that cannot be asked does not block the trade`() {
        val broker = account(owner, balance = "1000", type = AccountType.BROKER)

        val trade = trade(broker, TradeSide.BUY, quantity = "1", unitPrice = "10", ticker = "CORE.K", market = Market.AIX)

        assertEquals("CORE.K" to Market.AIX, trade.ticker to trade.market)
    }

    @Test
    fun `a trade sent without a market is stored on the market its ticker implies`() {
        val broker = account(owner, balance = "1000", type = AccountType.BROKER)

        val trade = trade(broker, TradeSide.BUY, quantity = "1", unitPrice = "10", ticker = "hsbk")

        assertEquals("HSBK" to Market.KASE, trade.ticker to trade.market)
    }

    @Test
    fun `an old client's plain KZT ticker is still checked against KASE's currency`() {
        val broker = account(owner, balance = "100000", type = AccountType.BROKER)
        every { marketDataService.lookUp(Market.KASE, "HSBKE1") } returns Listing.Found(code = "HSBKe1", currency = "USD")

        assertThrows<ValidationException> { trade(broker, TradeSide.BUY, quantity = "1", unitPrice = "10", ticker = "HSBKE1") }
    }

    @Test
    fun `a sale is matched to the holding on its own market`() {
        val broker = account(owner, balance = "0", type = AccountType.BROKER)
        val onKase = trade(broker, TradeSide.OPENING, quantity = "10", unitPrice = "100", ticker = "HSBK", market = Market.KASE)
        every { transactionRepository.findTradesByAccount(broker) } returns listOf(onKase)

        val error =
            assertThrows<ValidationException> {
                trade(broker, TradeSide.SELL, quantity = "1", unitPrice = "100", ticker = "HSBK", market = Market.AIX)
            }

        assertEquals(setOf("quantity"), error.fieldErrors.keys)
    }

    @Test
    fun `rejects a market on a coin`() {
        val crypto = account(owner, balance = "1000", currency = "USD", type = AccountType.CRYPTO)

        val error =
            assertThrows<ValidationException> {
                trade(crypto, TradeSide.BUY, quantity = "1", unitPrice = "10", ticker = "BTC/USD", exchangeRate = "500", market = Market.US)
            }

        assertEquals(setOf("market"), error.fieldErrors.keys)
    }

    @Test
    fun `rejects a market on an expense`() {
        val account = account(owner, balance = "100")
        every { accountService.getOwnedBy(account.idValue, owner) } returns account

        val error =
            assertThrows<ValidationException> {
                service.create(owner, request(TransactionType.EXPENSE, "50", account.idValue).copy(market = Market.KASE))
            }

        assertEquals(setOf("market"), error.fieldErrors.keys)
    }

    @Test
    fun `moving a trade to another market asks that market about its ticker`() {
        val broker = account(owner, balance = "1000", type = AccountType.BROKER)
        val trade = trade(broker, TradeSide.BUY, quantity = "1", unitPrice = "100", ticker = "HSBK", market = Market.KASE)
        every { transactionRepository.findTradesByAccount(broker) } returns listOf(trade)
        every { marketDataService.lookUp(Market.AIX, "HSBK") } returns Listing.Found(code = "HSBK", currency = "KZT")

        service.update(trade.idValue, owner, UpdateTransactionRequest(market = Market.AIX))

        verify(exactly = 1) { marketDataService.lookUp(Market.AIX, "HSBK") }
    }

    // Commission and dividend tax: each is booked as its own EXPENSE, tied to its parent.

    @Test
    fun `a stock commission is booked as an expense of commission times quantity`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)

        val trade = tradeWithCommission(broker, TradeSide.BUY, quantity = "10", unitPrice = "100", commission = "0.5")

        val fee = bookedFee()
        assertEquals(
            listOf(TransactionType.EXPENSE, BigDecimal("5.0000"), trade),
            listOf(fee.type, fee.amount, fee.parent),
        )
    }

    @Test
    fun `a commission debits the account on top of the trade, leaving the trade's amount alone`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)

        val trade = tradeWithCommission(broker, TradeSide.BUY, quantity = "10", unitPrice = "100", commission = "0.5")

        assertEquals(BigDecimal("1000.0000") to BigDecimal("995.0000"), trade.amount to broker.balance)
    }

    @Test
    fun `a coin commission is the total for the trade`() {
        val crypto = account(owner, balance = "100000", type = AccountType.CRYPTO)

        tradeWithCommission(crypto, TradeSide.BUY, quantity = "0.002", unitPrice = "30000000", commission = "150", ticker = "BTC/KZT")

        assertEquals(BigDecimal("150.0000"), bookedFee().amount)
    }

    @Test
    fun `a sale's commission is taken from what the sale credits`() {
        val broker = account(owner, balance = "0", type = AccountType.BROKER)
        val bought = trade(broker, TradeSide.OPENING, quantity = "10", unitPrice = "100")
        every { transactionRepository.findTradesByAccount(broker) } returns listOf(bought)

        tradeWithCommission(broker, TradeSide.SELL, quantity = "4", unitPrice = "150", commission = "1")

        assertEquals(BigDecimal("596.0000"), broker.balance)
    }

    @Test
    fun `the commission expense takes the trade's rate and date`() {
        val broker = account(owner, balance = "2000", currency = "USD", type = AccountType.BROKER)

        tradeWithCommission(
            broker,
            TradeSide.BUY,
            quantity = "2",
            unitPrice = "100",
            commission = "1.5",
            ticker = "VOO.US",
            exchangeRate = "500",
        )

        val fee = bookedFee()
        assertEquals(
            listOf(BigDecimal("500"), BigDecimal("1500.0000"), today),
            listOf(fee.exchangeRate, fee.amountKzt, fee.occurredOn),
        )
    }

    @Test
    fun `the commission expense gets the category chosen for it`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)
        val fees = category(owner, kind = CategoryKind.EXPENSE)
        every { categoryService.getOwnedBy(fees.idValue, owner) } returns fees
        every { accountService.getOwnedBy(broker.idValue, owner) } returns broker

        service.create(
            owner,
            tradeRequest(broker, TradeSide.BUY, quantity = "1", unitPrice = "10")
                .copy(commission = BigDecimal("1"), commissionCategoryId = fees.idValue),
        )

        assertEquals(fees, bookedFee().category)
    }

    @Test
    fun `a zero commission books no expense`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)

        val trade = tradeWithCommission(broker, TradeSide.BUY, quantity = "1", unitPrice = "10", commission = "0")

        assertEquals(listOf(trade), saved)
    }

    @Test
    fun `rejects a commission on an opening position, which moves no cash`() {
        val broker = account(owner, balance = "0", type = AccountType.BROKER)

        val error =
            assertThrows<ValidationException> {
                tradeWithCommission(broker, TradeSide.OPENING, quantity = "1", unitPrice = "10", commission = "1")
            }

        assertEquals(setOf("commission"), error.fieldErrors.keys)
    }

    @Test
    fun `rejects a negative commission`() {
        val broker = account(owner, balance = "100", type = AccountType.BROKER)

        val error =
            assertThrows<ValidationException> {
                tradeWithCommission(broker, TradeSide.BUY, quantity = "1", unitPrice = "10", commission = "-1")
            }

        assertEquals(setOf("commission"), error.fieldErrors.keys)
    }

    @Test
    fun `rejects a commission category without a commission`() {
        val broker = account(owner, balance = "100", type = AccountType.BROKER)
        every { accountService.getOwnedBy(broker.idValue, owner) } returns broker

        val error =
            assertThrows<ValidationException> {
                service.create(
                    owner,
                    tradeRequest(broker, TradeSide.BUY, quantity = "1", unitPrice = "10").copy(commissionCategoryId = UUID.randomUUID()),
                )
            }

        assertEquals(setOf("commissionCategoryId"), error.fieldErrors.keys)
    }

    @Test
    fun `rejects a commission on an expense`() {
        val account = account(owner, balance = "100")
        every { accountService.getOwnedBy(account.idValue, owner) } returns account

        val error =
            assertThrows<ValidationException> {
                service.create(owner, request(TransactionType.EXPENSE, "50", account.idValue).copy(commission = BigDecimal("1")))
            }

        assertEquals(setOf("commission"), error.fieldErrors.keys)
    }

    @Test
    fun `a dividend's tax is booked as an expense, leaving the net in the account`() {
        val broker = account(owner, balance = "0", type = AccountType.BROKER)

        val dividend = dividend(broker, amount = "100", tax = "15")

        val fee = bookedFee()
        assertEquals(
            listOf(BigDecimal("15"), dividend, BigDecimal("85")),
            listOf(fee.amount, fee.parent, broker.balance),
        )
    }

    @Test
    fun `rejects a tax on an income outside a broker account`() {
        val crypto = account(owner, balance = "0", type = AccountType.CRYPTO)

        val error = assertThrows<ValidationException> { dividend(crypto, amount = "100", tax = "15") }

        assertEquals(setOf("tax"), error.fieldErrors.keys)
    }

    @Test
    fun `rejects a tax larger than the gross dividend`() {
        val broker = account(owner, balance = "0", type = AccountType.BROKER)

        val error = assertThrows<ValidationException> { dividend(broker, amount = "10", tax = "15") }

        assertEquals(setOf("tax"), error.fieldErrors.keys)
    }

    @Test
    fun `rejects a tax on an expense`() {
        val broker = account(owner, balance = "100", type = AccountType.BROKER)
        every { accountService.getOwnedBy(broker.idValue, owner) } returns broker

        val error =
            assertThrows<ValidationException> {
                service.create(owner, request(TransactionType.EXPENSE, "50", broker.idValue).copy(tax = BigDecimal("1")))
            }

        assertEquals(setOf("tax"), error.fieldErrors.keys)
    }

    @Test
    fun `correcting a trade's quantity re-books its commission`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)
        val trade = tradeWithCommission(broker, TradeSide.BUY, quantity = "10", unitPrice = "100", commission = "0.5")
        val fee = bookedFee()
        every { transactionRepository.findByParent(trade) } returns fee
        every { transactionRepository.findTradesByAccount(broker) } returns listOf(trade)

        service.update(trade.idValue, owner, UpdateTransactionRequest(quantity = BigDecimal("12")))

        assertEquals(BigDecimal("6.0000") to BigDecimal("794.0000"), fee.amount to broker.balance)
    }

    @Test
    fun `moving a trade's date moves its commission`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)
        val trade = tradeWithCommission(broker, TradeSide.BUY, quantity = "10", unitPrice = "100", commission = "0.5")
        val fee = bookedFee()
        every { transactionRepository.findByParent(trade) } returns fee

        service.update(trade.idValue, owner, UpdateTransactionRequest(occurredOn = today.minusDays(3)))

        assertEquals(today.minusDays(3), fee.occurredOn)
    }

    @Test
    fun `setting a commission to zero removes its expense`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)
        val trade = tradeWithCommission(broker, TradeSide.BUY, quantity = "10", unitPrice = "100", commission = "0.5")
        val fee = bookedFee()
        every { transactionRepository.findByParent(trade) } returns fee

        service.update(trade.idValue, owner, UpdateTransactionRequest(commission = BigDecimal.ZERO))

        assertEquals(listOf(true, null, BigDecimal("1000.0000")), listOf(fee.isDeleted, trade.commission, broker.balance))
    }

    @Test
    fun `adding a commission to a trade that had none books one`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)
        val trade = trade(broker, TradeSide.BUY, quantity = "10", unitPrice = "100")
        every { transactionRepository.findByParent(trade) } returns null

        service.update(trade.idValue, owner, UpdateTransactionRequest(commission = BigDecimal("0.5")))

        assertEquals(BigDecimal("5.0000") to BigDecimal("995.0000"), bookedFee().amount to broker.balance)
    }

    @Test
    fun `rejects lowering a dividend below the tax withheld from it`() {
        val broker = account(owner, balance = "0", type = AccountType.BROKER)
        val dividend = dividend(broker, amount = "100", tax = "15")

        val error =
            assertThrows<ValidationException> {
                service.update(dividend.idValue, owner, UpdateTransactionRequest(amount = BigDecimal("10")))
            }

        assertEquals(setOf("tax"), error.fieldErrors.keys)
    }

    @Test
    fun `deleting a trade deletes its commission`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)
        val trade = tradeWithCommission(broker, TradeSide.BUY, quantity = "10", unitPrice = "100", commission = "0.5")
        val fee = bookedFee()
        every { transactionRepository.findByParent(trade) } returns fee
        every { transactionRepository.findTradesByAccount(broker) } returns emptyList()

        service.softDelete(trade.idValue, owner)

        assertEquals(true to BigDecimal("2000.0000"), fee.isDeleted to broker.balance)
    }

    @Test
    fun `refuses to delete a commission expense on its own`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)
        tradeWithCommission(broker, TradeSide.BUY, quantity = "10", unitPrice = "100", commission = "0.5")
        val fee = bookedFee()
        every { transactionRepository.findDetailedById(fee.idValue) } returns fee

        assertThrows<ConflictException> { service.softDelete(fee.idValue, owner) }
    }

    @Test
    fun `rejects changing a commission expense's amount directly`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)
        tradeWithCommission(broker, TradeSide.BUY, quantity = "10", unitPrice = "100", commission = "0.5")
        val fee = bookedFee()
        every { transactionRepository.findDetailedById(fee.idValue) } returns fee

        val error =
            assertThrows<ValidationException> {
                service.update(fee.idValue, owner, UpdateTransactionRequest(amount = BigDecimal("7")))
            }

        assertEquals(setOf("amount"), error.fieldErrors.keys)
    }

    @Test
    fun `a commission expense's note can still be edited directly`() {
        val broker = account(owner, balance = "2000", type = AccountType.BROKER)
        tradeWithCommission(broker, TradeSide.BUY, quantity = "10", unitPrice = "100", commission = "0.5")
        val fee = bookedFee()
        every { transactionRepository.findDetailedById(fee.idValue) } returns fee

        service.update(fee.idValue, owner, UpdateTransactionRequest(note = Optional.of("Freedom fee")))

        assertEquals("Freedom fee", fee.note)
    }

    private fun bookedFee(): Transaction = saved.last { it.parent != null }

    private fun tradeWithCommission(
        account: Account,
        side: TradeSide,
        quantity: String,
        unitPrice: String,
        commission: String,
        ticker: String = "VOO",
        exchangeRate: String? = null,
    ): Transaction {
        every { accountService.getOwnedBy(account.idValue, owner) } returns account
        return service
            .create(
                owner,
                tradeRequest(account, side, quantity, unitPrice, ticker, exchangeRate).copy(commission = BigDecimal(commission)),
            ).also { every { transactionRepository.findDetailedById(it.idValue) } returns it }
    }

    private fun dividend(
        account: Account,
        amount: String,
        tax: String,
    ): Transaction {
        every { accountService.getOwnedBy(account.idValue, owner) } returns account
        return service
            .create(owner, request(TransactionType.INCOME, amount, account.idValue).copy(tax = BigDecimal(tax)))
            .also { every { transactionRepository.findDetailedById(it.idValue) } returns it }
    }

    private fun trade(
        account: Account,
        side: TradeSide,
        quantity: String,
        unitPrice: String,
        ticker: String = "VOO",
        exchangeRate: String? = null,
        market: Market? = null,
    ): Transaction {
        every { accountService.getOwnedBy(account.idValue, owner) } returns account
        return service
            .create(owner, tradeRequest(account, side, quantity, unitPrice, ticker, exchangeRate).copy(market = market))
            .also { every { transactionRepository.findDetailedById(it.idValue) } returns it }
    }

    private fun tradeRequest(
        account: Account,
        side: TradeSide,
        quantity: String,
        unitPrice: String,
        ticker: String = "VOO",
        exchangeRate: String? = null,
    ) = CreateTransactionRequest(
        type = TransactionType.TRADE,
        accountId = account.idValue,
        tradeSide = side,
        ticker = ticker,
        quantity = BigDecimal(quantity),
        unitPrice = BigDecimal(unitPrice),
        exchangeRate = exchangeRate?.let(::BigDecimal),
    )

    private fun transaction(
        type: TransactionType,
        account: Account,
        amount: String,
    ): Transaction {
        every { accountService.getOwnedBy(account.idValue, owner) } returns account
        return service
            .create(owner, request(type, amount, account.idValue))
            .also { every { transactionRepository.findDetailedById(it.idValue) } returns it }
    }

    private fun request(
        type: TransactionType,
        amount: String,
        accountId: UUID,
        toAccountId: UUID? = null,
        toAmount: BigDecimal? = null,
        categoryId: UUID? = null,
        topicId: UUID? = null,
        occurredOn: LocalDate? = null,
        exchangeRate: BigDecimal? = null,
    ) = CreateTransactionRequest(
        type = type,
        amount = BigDecimal(amount),
        accountId = accountId,
        toAccountId = toAccountId,
        toAmount = toAmount,
        categoryId = categoryId,
        topicId = topicId,
        occurredOn = occurredOn,
        exchangeRate = exchangeRate,
    )

    private fun usdRate(price: String) =
        MarketQuote(
            kind = QuoteKind.CURRENCY,
            symbol = "USD",
            price = BigDecimal(price),
            currency = "KZT",
            fetchedAt = Instant.parse("2026-09-10T03:00:00Z"),
        )
}
