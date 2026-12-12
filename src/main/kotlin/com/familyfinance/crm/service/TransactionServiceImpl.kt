package com.familyfinance.crm.service

import com.familyfinance.crm.domain.Account
import com.familyfinance.crm.domain.AccountType
import com.familyfinance.crm.domain.BASE_CURRENCY
import com.familyfinance.crm.domain.Category
import com.familyfinance.crm.domain.CategoryKind
import com.familyfinance.crm.domain.Market
import com.familyfinance.crm.domain.TradeSide
import com.familyfinance.crm.domain.Transaction
import com.familyfinance.crm.domain.TransactionType
import com.familyfinance.crm.domain.User
import com.familyfinance.crm.dto.CreateTransactionRequest
import com.familyfinance.crm.dto.MonthlySummaryResponse
import com.familyfinance.crm.dto.ReconcileRequest
import com.familyfinance.crm.dto.UpdateTransactionRequest
import com.familyfinance.crm.dto.toSummary
import com.familyfinance.crm.exception.ConflictException
import com.familyfinance.crm.exception.CurrencyMismatchException
import com.familyfinance.crm.exception.NotFoundException
import com.familyfinance.crm.exception.invalidField
import com.familyfinance.crm.repository.TransactionRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import java.util.Optional
import java.util.UUID

@Service
class TransactionServiceImpl(
    private val transactionRepository: TransactionRepository,
    private val accountService: AccountService,
    private val categoryService: CategoryService,
    private val topicService: TopicService,
    private val marketDataService: MarketDataService,
    private val clock: Clock,
) : TransactionService {
    @Transactional
    override fun create(
        owner: User,
        request: CreateTransactionRequest,
    ): Transaction {
        val type = request.type ?: throw invalidField("type", "is required")
        if (type == TransactionType.ADJUSTMENT) {
            throw invalidField(
                "type",
                "cannot be created directly — use POST /api/v1/accounts/{id}/reconcile",
            )
        }
        val accountId = request.accountId ?: throw invalidField("accountId", "is required")
        // A trade's amount is derived from its quantity and price, never supplied.
        val amount = if (type == TransactionType.TRADE) null else requirePositive(request.amount, "amount")
        val account = accountService.getOwnedBy(accountId, owner)
        val occurredOn = resolveOccurredOn(request.occurredOn)

        val transaction =
            when (type) {
                TransactionType.INCOME, TransactionType.EXPENSE -> {
                    buildSimple(
                        type = type,
                        amount = checkNotNull(amount),
                        rate = resolveExchangeRate(request.exchangeRate, account),
                        account = account,
                        occurredOn = occurredOn,
                        request = request,
                        owner = owner,
                    )
                }

                TransactionType.TRANSFER -> {
                    buildTransfer(
                        amount = checkNotNull(amount),
                        account = account,
                        occurredOn = occurredOn,
                        request = request,
                        owner = owner,
                    )
                }

                TransactionType.TRADE -> {
                    buildTrade(
                        rate = resolveExchangeRate(request.exchangeRate, account),
                        account = account,
                        occurredOn = occurredOn,
                        request = request,
                    )
                }

                TransactionType.ADJUSTMENT -> {
                    error("ADJUSTMENT is rejected above")
                }
            }

        val saved = transactionRepository.save(transaction)
        saved.applyToBalances(APPLY)
        saved.feeAmount()?.let { feeAmount ->
            // Only the one that matches the type got past the build above.
            val categoryId = request.commissionCategoryId ?: request.taxCategoryId
            bookFee(
                parent = saved,
                amount = feeAmount,
                category = categoryId?.let { resolveCategory(it, TransactionType.EXPENSE, owner) },
            )
        }
        return saved
    }

    @Transactional
    override fun update(
        id: UUID,
        owner: User,
        request: UpdateTransactionRequest,
    ): Transaction {
        val transaction = getOwned(id, owner)
        if (transaction.parent != null) rejectOnFee(request)
        val hadFee = transaction.commission != null || transaction.tax != null

        val newAmount =
            when (transaction.type) {
                TransactionType.TRADE -> {
                    resolveTradePatch(request, transaction)
                }

                TransactionType.ADJUSTMENT -> {
                    rejectTradeFields(request.ticker, request.quantity, request.unitPrice, market = request.market)
                    rejectCommission(request.commission, request.commissionCategoryId)
                    request.amount?.let(::requireNonZeroAmount)
                }

                TransactionType.INCOME, TransactionType.EXPENSE, TransactionType.TRANSFER -> {
                    rejectTradeFields(request.ticker, request.quantity, request.unitPrice, market = request.market)
                    rejectCommission(request.commission, request.commissionCategoryId)
                    request.amount?.let { requirePositive(it, "amount") }
                }
            }
        val newToAmount = resolveToAmountPatch(request, transaction)
        if (newAmount != null || newToAmount != null) {
            // Both sides move in one reverse/apply pair, so a cross-currency
            // transfer never sits half-corrected. Type and accounts are
            // immutable here, so this only touches the accounts it already has.
            transaction.applyToBalances(REVERSE)
            newAmount?.let { transaction.amount = it }
            newToAmount?.let { transaction.toAmount = it }
            transaction.applyToBalances(APPLY)
        }
        request.exchangeRate?.let { newRate ->
            transaction.exchangeRate = validateExchangeRate(newRate, transaction.currency)
        }
        if (newAmount != null || request.exchangeRate != null) {
            transaction.amountKzt = toKzt(transaction.amount, transaction.exchangeRate)
        }
        // A lower gross must still cover the tax already withheld from it.
        if (request.tax != null || (transaction.tax != null && newAmount != null)) {
            transaction.tax =
                resolveTax(
                    tax = request.tax ?: transaction.tax,
                    type = transaction.type,
                    account = transaction.account,
                    amount = transaction.amount,
                )
        }

        request.occurredOn?.let { transaction.occurredOn = resolveOccurredOn(it) }
        request.categoryId?.let { categoryId ->
            transaction.category =
                categoryId.orElse(null)?.let { resolveCategory(it, transaction.type, owner) }
        }
        request.topicId?.let { topicId ->
            val newTopic = topicId.orElse(null)
            if (newTopic != null && transaction.type !in TOPIC_TYPES) {
                throw invalidField("topicId", "is only valid for an INCOME or EXPENSE")
            }
            transaction.topic = newTopic?.let { topicService.getOwnedBy(it, owner) }
        }
        request.note?.let { transaction.note = it.orElse(null)?.let({ requireMaxLength(it, "note") }) }
        if (request.ticker != null || request.market != null || request.quantity != null) {
            requireNothingOversold(transaction.account)
        }
        // Last, so the expense follows the parent's final amount, rate and date.
        val feeCategoryId = request.commissionCategoryId ?: request.taxCategoryId
        if (hadFee || transaction.commission != null || transaction.tax != null || feeCategoryId != null) {
            syncFee(parent = transaction, owner = owner, categoryId = feeCategoryId)
        }
        return transaction
    }

    @Transactional
    override fun softDelete(
        id: UUID,
        owner: User,
    ) {
        val transaction = getOwned(id, owner)
        if (transaction.parent != null) {
            throw ConflictException(
                "This expense is the commission or tax of another transaction; delete or correct that one instead",
            )
        }
        // A hidden transaction must not leave a balance that assumes it happened.
        transaction.applyToBalances(REVERSE)
        transaction.isDeleted = true
        if (transaction.commission != null || transaction.tax != null) {
            transactionRepository.findByParent(transaction)?.let(::dropFee)
        }
        if (transaction.type == TransactionType.TRADE) requireNothingOversold(transaction.account)
    }

    @Transactional(readOnly = true)
    override fun history(
        accountId: UUID,
        reader: User,
        from: LocalDate,
        to: LocalDate,
    ): List<Transaction> {
        // A read path, so a viewer of this account is a legitimate caller. Every
        // other method here keeps getOwnedBy, because every other one writes.
        val account = accountService.getReadableBy(accountId, reader).resource
        val range = historyRange(from = from, to = to)
        return transactionRepository.findHistory(account = account, from = range.from, to = range.to)
    }

    @Transactional(readOnly = true)
    override fun list(
        owner: User,
        from: LocalDate,
        to: LocalDate,
        accountId: UUID?,
        categoryId: UUID?,
        topicId: UUID?,
    ): List<Transaction> {
        val range = historyRange(from = from, to = to)
        // Resolved only to 404 on an id that isn't the caller's; the query
        // filters on the id itself.
        accountId?.let { accountService.getOwnedBy(it, owner) }
        categoryId?.let { categoryService.getOwnedBy(it, owner) }
        topicId?.let { topicService.getOwnedBy(it, owner) }
        return transactionRepository.findForOwner(
            owner = owner,
            from = range.from,
            to = range.to,
            accountId = accountId,
            categoryId = categoryId,
            topicId = topicId,
        )
    }

    @Transactional(readOnly = true)
    override fun monthlySummary(
        owner: User,
        month: YearMonth,
    ): MonthlySummaryResponse {
        val range = monthRange(month)
        // Only INCOME and EXPENSE are queried: TRANSFER just moves money between
        // the caller's own accounts, and ADJUSTMENT is a correction, not spending.
        val totalIncome = transactionRepository.sumByType(owner, TransactionType.INCOME, range.from, range.to)
        val totalExpense = transactionRepository.sumByType(owner, TransactionType.EXPENSE, range.from, range.to)
        return MonthlySummaryResponse(
            month = month.toString(),
            currency = BASE_CURRENCY,
            from = range.from,
            to = range.to,
            totalIncome = totalIncome,
            totalExpense = totalExpense,
            net = totalIncome - totalExpense,
            expenseByCategory =
                transactionRepository
                    .sumByCategory(owner, TransactionType.EXPENSE, range.from, range.to)
                    .map { it.toSummary() },
            incomeByCategory =
                transactionRepository
                    .sumByCategory(owner, TransactionType.INCOME, range.from, range.to)
                    .map { it.toSummary() },
        )
    }

    @Transactional
    override fun reconcile(
        accountId: UUID,
        owner: User,
        request: ReconcileRequest,
    ): Transaction {
        val actualBalance = request.actualBalance ?: throw invalidField("actualBalance", "is required")
        val account = accountService.getOwnedBy(accountId, owner)
        val delta = actualBalance - account.balance
        if (delta.signum() == 0) {
            throw invalidField("actualBalance", "already matches the tracked balance; nothing to correct")
        }
        val rate = resolveExchangeRate(request.exchangeRate, account)
        val saved =
            transactionRepository.save(
                Transaction(
                    type = TransactionType.ADJUSTMENT,
                    amount = delta,
                    currency = account.currency,
                    exchangeRate = rate,
                    amountKzt = toKzt(delta, rate),
                    toAmount = null,
                    occurredOn = resolveOccurredOn(request.occurredOn),
                    account = account,
                    toAccount = null,
                    // An ADJUSTMENT carries no category — it isn't spending.
                    category = null,
                    note = request.note?.let({ requireMaxLength(it, "note") }),
                ),
            )
        saved.applyToBalances(APPLY)
        return saved
    }

    private fun buildSimple(
        type: TransactionType,
        amount: BigDecimal,
        rate: BigDecimal,
        account: Account,
        occurredOn: LocalDate,
        request: CreateTransactionRequest,
        owner: User,
    ): Transaction {
        if (request.toAccountId != null) {
            throw invalidField("toAccountId", "is only valid for a TRANSFER")
        }
        if (request.toAmount != null) {
            throw invalidField("toAmount", "is only valid for a cross-currency TRANSFER")
        }
        rejectTradeFields(request.ticker, request.quantity, request.unitPrice, request.tradeSide, request.market)
        rejectCommission(request.commission, request.commissionCategoryId)
        val tax = resolveTax(tax = request.tax, type = type, account = account, amount = amount)
        requireFeeFor("taxCategoryId", request.taxCategoryId, fee = tax, feeName = "tax")
        return Transaction(
            type = type,
            amount = amount,
            currency = account.currency,
            exchangeRate = rate,
            amountKzt = toKzt(amount, rate),
            toAmount = null,
            occurredOn = occurredOn,
            account = account,
            toAccount = null,
            category = request.categoryId?.let { resolveCategory(it, type, owner) },
            topic = request.topicId?.let { topicService.getOwnedBy(it, owner) },
            note = request.note?.let({ requireMaxLength(it, "note") }),
            tax = tax,
        )
    }

    private fun buildTransfer(
        amount: BigDecimal,
        account: Account,
        occurredOn: LocalDate,
        request: CreateTransactionRequest,
        owner: User,
    ): Transaction {
        val toAccountId = request.toAccountId ?: throw invalidField("toAccountId", "is required for a TRANSFER")
        if (toAccountId == account.id) {
            throw invalidField("toAccountId", "must differ from accountId")
        }
        if (request.categoryId != null) {
            throw invalidField("categoryId", "is not valid for a TRANSFER")
        }
        if (request.topicId != null) {
            // Attaching one would count the withdrawal and what it paid for.
            throw invalidField("topicId", "is not valid for a TRANSFER")
        }
        rejectTradeFields(request.ticker, request.quantity, request.unitPrice, request.tradeSide, request.market)
        rejectCommission(request.commission, request.commissionCategoryId)
        resolveTax(tax = request.tax, type = TransactionType.TRANSFER, account = account, amount = amount)
        requireFeeFor("taxCategoryId", request.taxCategoryId, fee = null, feeName = "tax")
        val toAccount = accountService.getOwnedBy(toAccountId, owner)
        val toAmount = resolveToAmount(request.toAmount, account, toAccount)
        val rate =
            resolveTransferRate(
                exchangeRate = request.exchangeRate,
                amount = amount,
                account = account,
                toAccount = toAccount,
                toAmount = toAmount,
            )
        return Transaction(
            type = TransactionType.TRANSFER,
            amount = amount,
            currency = account.currency,
            exchangeRate = rate,
            // Describes the source movement; a transfer never reaches a total anyway.
            amountKzt = toKzt(amount, rate),
            toAmount = toAmount,
            occurredOn = occurredOn,
            account = account,
            toAccount = toAccount,
            category = null,
            note = request.note?.let({ requireMaxLength(it, "note") }),
        )
    }

    /**
     * A trade is a ledger row like any other, so buying debits the account
     * through the same apply/reverse path. Only the fields that describe the
     * asset are its own; everything a category or a topic would say about it
     * is rejected, because a trade is not spending.
     */
    private fun buildTrade(
        rate: BigDecimal,
        account: Account,
        occurredOn: LocalDate,
        request: CreateTransactionRequest,
    ): Transaction {
        if (!account.type.holdsAssets) {
            throw invalidField("accountId", "must be a BROKER or CRYPTO account for a TRADE")
        }
        rejectOnTrade("amount", request.amount, "is derived from quantity × unitPrice for a TRADE")
        rejectOnTrade("toAccountId", request.toAccountId)
        rejectOnTrade("toAmount", request.toAmount)
        rejectOnTrade("categoryId", request.categoryId)
        rejectOnTrade("topicId", request.topicId)
        rejectOnTrade("tax", request.tax, "is only valid for an INCOME")
        rejectOnTrade("taxCategoryId", request.taxCategoryId, "is only valid for an INCOME")
        val side = request.tradeSide ?: throw invalidField("tradeSide", "is required for a TRADE")
        val commission = request.commission?.let { resolveCommission(it, side) }
        requireFeeFor("commissionCategoryId", request.commissionCategoryId, fee = commission, feeName = "commission")
        val asset =
            resolveAsset(
                ticker = request.ticker ?: throw invalidField("ticker", "is required for a TRADE"),
                market = request.market,
                account = account,
                lookUp = marketDataService::lookUp,
            )
        val quantity = requireTradeFigure(request.quantity, "quantity")
        val unitPrice = requireTradeFigure(request.unitPrice, "unitPrice")
        if (side == TradeSide.SELL) requireHeld(account, asset, quantity)
        val amount = tradeAmount(quantity, unitPrice)
        return Transaction(
            type = TransactionType.TRADE,
            amount = amount,
            currency = account.currency,
            exchangeRate = rate,
            amountKzt = toKzt(amount, rate),
            toAmount = null,
            occurredOn = occurredOn,
            account = account,
            toAccount = null,
            category = null,
            note = request.note?.let({ requireMaxLength(it, "note") }),
            tradeSide = side,
            ticker = asset.ticker,
            market = asset.market,
            quantity = quantity,
            unitPrice = unitPrice,
            commission = commission,
        )
    }

    /**
     * Books a commission or tax as its own `EXPENSE` on the parent's account,
     * on the parent's date and at its rate, so it counts as spending and stays
     * out of a holding's cost.
     */
    private fun bookFee(
        parent: Transaction,
        amount: BigDecimal,
        category: Category?,
    ) {
        transactionRepository
            .save(
                Transaction(
                    type = TransactionType.EXPENSE,
                    amount = amount,
                    currency = parent.currency,
                    exchangeRate = parent.exchangeRate,
                    amountKzt = toKzt(amount, parent.exchangeRate),
                    toAmount = null,
                    occurredOn = parent.occurredOn,
                    account = parent.account,
                    toAccount = null,
                    category = category,
                    note = null,
                    parent = parent,
                ),
            ).applyToBalances(APPLY)
    }

    /**
     * Brings a parent's commission or tax expense in line with the parent as
     * it now stands: books one that is new, re-books one that changed, drops
     * one set to zero. [categoryId] is the patch's, applied to the expense.
     */
    private fun syncFee(
        parent: Transaction,
        owner: User,
        categoryId: Optional<UUID>?,
    ) {
        val amount = parent.feeAmount()
        if (amount == null && categoryId != null) {
            val (field, feeName) =
                if (parent.type == TransactionType.TRADE) "commissionCategoryId" to "commission" else "taxCategoryId" to "tax"
            throw invalidField(field, "is only valid with a $feeName")
        }
        val fee = transactionRepository.findByParent(parent)
        if (amount == null) {
            fee?.let(::dropFee)
            return
        }
        val category = categoryId?.orElse(null)?.let { resolveCategory(it, TransactionType.EXPENSE, owner) }
        if (fee == null) {
            bookFee(parent = parent, amount = amount, category = category)
            return
        }
        fee.applyToBalances(REVERSE)
        fee.amount = amount
        fee.exchangeRate = parent.exchangeRate
        fee.amountKzt = toKzt(amount, parent.exchangeRate)
        fee.occurredOn = parent.occurredOn
        fee.applyToBalances(APPLY)
        if (categoryId != null) fee.category = category
    }

    private fun dropFee(fee: Transaction) {
        fee.applyToBalances(REVERSE)
        fee.isDeleted = true
    }

    /**
     * A dividend's withheld tax, or null when there is none. The amount it is
     * withheld from is the gross, so it may not exceed it.
     */
    private fun resolveTax(
        tax: BigDecimal?,
        type: TransactionType,
        account: Account,
        amount: BigDecimal,
    ): BigDecimal? {
        val value = tax?.let { optionalFee(it, "tax", MONEY_SCALE) } ?: return null
        if (type != TransactionType.INCOME) throw invalidField("tax", "is only valid for an INCOME")
        if (account.type != AccountType.BROKER) {
            throw invalidField("tax", "is only valid on a BROKER account: it is the tax withheld from a dividend")
        }
        if (value > amount) throw invalidField("tax", "must not exceed the amount, which is the gross dividend")
        return value
    }

    /** Selling more than the account holds would leave a negative position. */
    private fun requireHeld(
        account: Account,
        asset: TradeAsset,
        quantity: BigDecimal,
    ) {
        val held =
            holdingsOf(transactionRepository.findTradesByAccount(account))
                .firstOrNull { it.ticker == asset.ticker && it.market == asset.market }
                ?.quantity ?: BigDecimal.ZERO
        if (quantity > held) {
            throw invalidField(
                "quantity",
                "exceeds the ${held.stripTrailingZeros().toPlainString()} ${asset.ticker} held in this account",
            )
        }
    }

    /**
     * Correcting or deleting a purchase must not strand a sale that depended
     * on it: the sale's cash would stay in the balance with nothing sold.
     */
    private fun requireNothingOversold(account: Account) {
        val oversold =
            positionsOf(transactionRepository.findTradesByAccount(account))
                .firstOrNull { it.quantity.signum() < 0 }
        if (oversold != null) {
            throw ConflictException(
                "This would leave more ${oversold.ticker} sold than bought in this account; " +
                    "correct or delete the sale first",
            )
        }
    }

    /**
     * Applies a trade's own corrections and returns its re-derived amount, or
     * null when neither figure behind it changed. The caller moves the balance.
     */
    private fun resolveTradePatch(
        request: UpdateTransactionRequest,
        trade: Transaction,
    ): BigDecimal? {
        rejectOnTrade("amount", request.amount, "is derived from quantity × unitPrice for a TRADE")
        rejectOnTrade("toAmount", request.toAmount)
        rejectOnTrade("tax", request.tax, "is only valid for an INCOME")
        rejectOnTrade("taxCategoryId", request.taxCategoryId, "is only valid for an INCOME")
        request.commission?.let {
            trade.commission = resolveCommission(it, checkNotNull(trade.tradeSide) { "A TRADE always has a side" })
        }
        if (request.ticker != null || request.market != null) {
            // Either one changed re-checks both, with the market asked again.
            val asset =
                resolveAsset(
                    ticker = request.ticker ?: checkNotNull(trade.ticker) { "A TRADE always has a ticker" },
                    market = request.market ?: trade.market,
                    account = trade.account,
                    lookUp = marketDataService::lookUp,
                )
            trade.ticker = asset.ticker
            trade.market = asset.market
        }
        if (request.quantity == null && request.unitPrice == null) return null
        val quantity = request.quantity?.let { requireTradeFigure(it, "quantity") } ?: trade.quantity
        val unitPrice = request.unitPrice?.let { requireTradeFigure(it, "unitPrice") } ?: trade.unitPrice
        trade.quantity = quantity
        trade.unitPrice = unitPrice
        return tradeAmount(
            quantity = checkNotNull(quantity) { "A TRADE always has a quantity" },
            unitPrice = checkNotNull(unitPrice) { "A TRADE always has a unit price" },
        )
    }

    /**
     * `toAmount` on an edit belongs only to a cross-currency `TRANSFER`, which
     * is exactly the transaction whose two sides are credited independently.
     * Changing such a transfer's `amount` without it would correct the source
     * and leave the destination holding the old figure, so that combination is
     * rejected rather than silently half-applied.
     */
    private fun resolveToAmountPatch(
        request: UpdateTransactionRequest,
        transaction: Transaction,
    ): BigDecimal? {
        // Set at creation for exactly the cross-currency transfers, and nothing else.
        val crossCurrencyTransfer = transaction.toAmount != null
        if (request.toAmount != null && !crossCurrencyTransfer) {
            throw invalidField("toAmount", "is only valid for a cross-currency TRANSFER")
        }
        if (crossCurrencyTransfer && request.amount != null && request.toAmount == null) {
            throw invalidField(
                "toAmount",
                "is required when changing the amount of a cross-currency TRANSFER",
            )
        }
        return request.toAmount?.let { requirePositive(it, "toAmount") }
    }

    /**
     * Cross-currency transfers carry an explicit destination amount; same-currency
     * ones must not — a redundant or missing value is rejected rather than guessed.
     */
    private fun resolveToAmount(
        toAmount: BigDecimal?,
        account: Account,
        toAccount: Account,
    ): BigDecimal? {
        val crossCurrency = account.currency != toAccount.currency
        return when {
            crossCurrency && toAmount == null -> {
                throw CurrencyMismatchException(
                    "toAmount is required: ${account.currency} → ${toAccount.currency}",
                )
            }

            !crossCurrency && toAmount != null -> {
                throw CurrencyMismatchException(
                    "toAmount must be absent when both accounts are in ${account.currency}",
                )
            }

            crossCurrency -> {
                requirePositive(toAmount, "toAmount")
            }

            else -> {
                null
            }
        }
    }

    private fun resolveCategory(
        categoryId: UUID,
        type: TransactionType,
        owner: User,
    ): Category {
        if (type != TransactionType.INCOME && type != TransactionType.EXPENSE) {
            throw invalidField("categoryId", "is only valid for an INCOME or EXPENSE transaction")
        }
        val category = categoryService.getOwnedBy(categoryId, owner)
        val expectedKind =
            if (type == TransactionType.INCOME) CategoryKind.INCOME else CategoryKind.EXPENSE
        if (category.kind != expectedKind) {
            throw invalidField("categoryId", "must be a category of kind ${expectedKind.name} for a ${type.name} transaction")
        }
        return category
    }

    private fun getOwned(
        id: UUID,
        owner: User,
    ): Transaction {
        val transaction =
            transactionRepository.findDetailedById(id)
                ?: throw NotFoundException("Transaction $id was not found")
        if (transaction.account.owner != owner) throw NotFoundException("Transaction $id was not found")
        return transaction
    }

    /** "Today" is today in the app timezone; a transaction records what happened. */
    private fun resolveOccurredOn(occurredOn: LocalDate?): LocalDate {
        val today = LocalDate.now(clock)
        val resolved = occurredOn ?: today
        if (resolved.isAfter(today)) {
            throw invalidField("occurredOn", "must not be in the future")
        }
        return resolved
    }

    /**
     * A KZT account never carries a rate other than 1; anything else must say
     * what it was worth, since no rate source is stored to look it up later.
     */
    private fun resolveExchangeRate(
        exchangeRate: BigDecimal?,
        account: Account,
    ): BigDecimal =
        validateExchangeRate(
            exchangeRate
                ?: if (account.currency == BASE_CURRENCY) {
                    BigDecimal.ONE
                } else {
                    throw invalidField(
                        "exchangeRate",
                        "is required for a ${account.currency} account: give the $BASE_CURRENCY value of 1 ${account.currency}",
                    )
                },
            account.currency,
        )

    /**
     * A transfer's rate may be left out: its KZT value reaches no total, only
     * the list and the export, so asking for it was asking for nothing. Into
     * a KZT account the two sides already say what the money was worth;
     * otherwise the source currency's latest market rate stands in. With
     * neither, it is still required.
     */
    private fun resolveTransferRate(
        exchangeRate: BigDecimal?,
        amount: BigDecimal,
        account: Account,
        toAccount: Account,
        toAmount: BigDecimal?,
    ): BigDecimal =
        when {
            exchangeRate != null || account.currency == BASE_CURRENCY -> {
                resolveExchangeRate(exchangeRate, account)
            }

            toAccount.currency == BASE_CURRENCY -> {
                checkNotNull(toAmount) { "a cross-currency TRANSFER has a toAmount" }
                    .divide(amount, RATE_SCALE, RoundingMode.HALF_UP)
            }

            else -> {
                marketDataService.rates().firstOrNull { it.symbol == account.currency }?.price
                    ?: throw invalidField(
                        "exchangeRate",
                        "is required: there is no market rate for ${account.currency} yet, " +
                            "so give the $BASE_CURRENCY value of 1 ${account.currency}",
                    )
            }
        }

    private fun validateExchangeRate(
        exchangeRate: BigDecimal,
        currency: String,
    ): BigDecimal {
        if (exchangeRate.signum() <= 0) throw invalidField("exchangeRate", "must be greater than zero")
        if (currency == BASE_CURRENCY && exchangeRate.compareTo(BigDecimal.ONE) != 0) {
            throw invalidField("exchangeRate", "must be 1 for a $BASE_CURRENCY account")
        }
        return exchangeRate
    }
}

private const val APPLY = 1
private const val REVERSE = -1

/** As stored: `exchange_rate` is `NUMERIC(19, 6)`. */
private const val RATE_SCALE = 6

/**
 * Moves the balances this transaction touches. [direction] is [APPLY] to book
 * it and [REVERSE] to undo it; the two are exact inverses, which is what makes
 * edit and delete safe.
 */
private fun Transaction.applyToBalances(direction: Int) {
    val signed = amount.multiply(BigDecimal(direction))
    when (type) {
        // ADJUSTMENT is the only type whose amount may be negative; the drift can go either way.
        TransactionType.INCOME, TransactionType.ADJUSTMENT -> {
            account.balance += signed
        }

        TransactionType.EXPENSE -> {
            account.balance -= signed
        }

        TransactionType.TRANSFER -> {
            val destination =
                checkNotNull(toAccount) { "A TRANSFER always has a destination account" }
            account.balance -= signed
            // Cross-currency transfers credit the destination its own amount.
            destination.balance += (toAmount ?: amount).multiply(BigDecimal(direction))
        }

        TransactionType.TRADE -> {
            when (checkNotNull(tradeSide) { "A TRADE always has a side" }) {
                TradeSide.BUY -> account.balance -= signed

                TradeSide.SELL -> account.balance += signed

                // Already held when tracking began, so no cash moves for it.
                TradeSide.OPENING -> Unit
            }
        }
    }
}

/** What a trade moves, in the account's currency. */
private fun tradeAmount(
    quantity: BigDecimal,
    unitPrice: BigDecimal,
): BigDecimal {
    val amount = quantity.multiply(unitPrice).setScale(MONEY_SCALE, RoundingMode.HALF_UP)
    if (amount.signum() == 0) throw invalidField("quantity", "is too small: the trade's total rounds to zero")
    return amount
}

/** Positive, and no finer than the column can hold — a silently rounded quantity would misstate a holding. */
private fun requireTradeFigure(
    value: BigDecimal?,
    field: String,
): BigDecimal {
    val figure = requirePositive(value, field)
    if (figure.stripTrailingZeros().scale() > PRICE_SCALE) {
        throw invalidField(field, "must have at most $PRICE_SCALE decimal places")
    }
    return figure
}

private fun rejectOnTrade(
    field: String,
    value: Any?,
    message: String = "is not valid for a TRADE",
) {
    if (value != null) throw invalidField(field, message)
}

/** The fields that describe an asset belong to a `TRADE` and to nothing else. */
private fun rejectTradeFields(
    ticker: String?,
    quantity: BigDecimal?,
    unitPrice: BigDecimal?,
    tradeSide: TradeSide? = null,
    market: Market? = null,
) {
    val present =
        listOf(
            "tradeSide" to tradeSide,
            "ticker" to ticker,
            "market" to market,
            "quantity" to quantity,
            "unitPrice" to unitPrice,
        ).firstOrNull { it.second != null }
    if (present != null) throw invalidField(present.first, "is only valid for a TRADE")
}

/** A commission belongs to a `BUY` or `SELL` and to nothing else. */
private fun rejectCommission(
    commission: BigDecimal?,
    categoryId: Any?,
) {
    if (commission != null) throw invalidField("commission", "is only valid for a TRADE")
    if (categoryId != null) throw invalidField("commissionCategoryId", "is only valid for a TRADE")
}

/** Null when zero; an `OPENING` moves no cash, so it pays no commission. */
private fun resolveCommission(
    commission: BigDecimal,
    side: TradeSide,
): BigDecimal? {
    val value = optionalFee(commission, "commission", PRICE_SCALE)
    if (value != null && side == TradeSide.OPENING) {
        throw invalidField("commission", "is not valid on an OPENING, which moves no cash")
    }
    return value
}

/** A category for the fee's expense means nothing without a fee to book. */
private fun requireFeeFor(
    field: String,
    categoryId: UUID?,
    fee: BigDecimal?,
    feeName: String,
) {
    if (categoryId != null && fee == null) throw invalidField(field, "is only valid with a $feeName")
}

/**
 * The expense booking a commission or tax takes its amount, rate and date
 * from its parent, so they are changed there; its category, note and topic
 * are its own.
 */
private fun rejectOnFee(request: UpdateTransactionRequest) {
    val message = "is set by the trade or dividend this expense is the commission or tax of; change it there"
    listOf(
        "amount" to request.amount,
        "exchangeRate" to request.exchangeRate,
        "occurredOn" to request.occurredOn,
    ).firstOrNull { it.second != null }
        ?.let { throw invalidField(it.first, message) }
}

private fun toKzt(
    amount: BigDecimal,
    exchangeRate: BigDecimal,
): BigDecimal = amount.multiply(exchangeRate).setScale(MONEY_SCALE, RoundingMode.HALF_UP)

private fun requireNonZeroAmount(amount: BigDecimal): BigDecimal {
    if (amount.signum() == 0) throw invalidField("amount", "must not be zero")
    return amount
}
