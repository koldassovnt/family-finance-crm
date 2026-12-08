package com.familyfinance.crm.service

import com.familyfinance.crm.domain.Transaction
import com.familyfinance.crm.domain.User
import com.familyfinance.crm.dto.RenameTickerRequest
import com.familyfinance.crm.exception.ConflictException
import com.familyfinance.crm.exception.invalidField
import com.familyfinance.crm.repository.MarketQuoteRepository
import com.familyfinance.crm.repository.TransactionRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class InvestmentServiceImpl(
    private val transactionRepository: TransactionRepository,
    private val quoteRepository: MarketQuoteRepository,
    private val accountService: AccountService,
    private val marketDataService: MarketDataService,
) : InvestmentService {
    @Transactional(readOnly = true)
    override fun portfolio(owner: User): List<ValuedHolding> = valued(transactionRepository.findTradesByOwner(owner))

    @Transactional(readOnly = true)
    override fun accountHoldings(
        accountId: UUID,
        reader: User,
    ): List<ValuedHolding> {
        // A read path, so a viewer of this account is a legitimate caller.
        val account = accountService.getReadableBy(accountId, reader).resource
        return valued(transactionRepository.findTradesByAccount(account))
    }

    @Transactional
    override fun renameTicker(
        accountId: UUID,
        owner: User,
        request: RenameTickerRequest,
    ): List<ValuedHolding> {
        // A write path: the owner only, never a viewer.
        val account = accountService.getOwnedBy(accountId, owner)
        val from = request.from.trim()
        if (request.market != null && isCoinPair(from)) throw invalidField("market", "is not valid for a coin")
        val trades = transactionRepository.findTradesByAccount(account)
        // Case aside: KASE answers `hsbkb2` as `HSBKb2`, and older rows were stored uppercase.
        val named = trades.filter { it.ticker.equals(from, ignoreCase = true) }
        if (named.isEmpty()) throw invalidField("from", "is not a ticker traded in this account")
        val renamed =
            request.market?.let { market ->
                named
                    .filter { marketOf(it) == market }
                    .ifEmpty { throw invalidField("from", "is not traded on $market in this account") }
            } ?: named
        val markets = renamed.map(::marketOf).distinct()
        if (markets.size > 1) {
            throw ConflictException("$from is held on ${markets.joinToString(" and ")} in this account; a rename cannot tell which")
        }
        // A rename keeps the holding on its market, which is asked about the new name.
        val to = resolveAsset(request.to, markets.first(), account, marketDataService::lookUp)
        if (trades.any { it !in renamed && it.ticker == to.ticker && marketOf(it) == to.market }) {
            // Merging two histories cannot be undone by renaming back.
            throw ConflictException("${to.ticker} is already traded in this account; a rename cannot merge two tickers")
        }
        renamed.forEach {
            it.ticker = to.ticker
            it.market = to.market
        }
        return valued(trades)
    }

    /** Reads only what is stored: viewing a portfolio never spends an API call. */
    private fun valued(trades: List<Transaction>): List<ValuedHolding> {
        val quotes = QuoteBook(quoteRepository.findAll())
        return holdingsOf(trades).map(quotes::value)
    }
}
