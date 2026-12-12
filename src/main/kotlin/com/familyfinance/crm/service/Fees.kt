package com.familyfinance.crm.service

import com.familyfinance.crm.domain.Transaction
import com.familyfinance.crm.domain.TransactionType
import com.familyfinance.crm.exception.invalidField
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * What the `EXPENSE` booking this transaction's commission or tax comes to,
 * in the account's currency, or null when it has none — see the Phase 5 doc,
 * "Commission and dividend tax".
 */
fun Transaction.feeAmount(): BigDecimal? =
    when (type) {
        TransactionType.TRADE -> {
            commission?.let {
                commissionTotal(
                    ticker = checkNotNull(ticker) { "A TRADE always has a ticker" },
                    quantity = checkNotNull(quantity) { "A TRADE always has a quantity" },
                    commission = it,
                )
            }
        }

        TransactionType.INCOME -> {
            tax
        }

        TransactionType.EXPENSE, TransactionType.TRANSFER, TransactionType.ADJUSTMENT -> {
            null
        }
    }

/** Per share on a stock; on a coin, whose quantity is rarely whole, the trade's total. */
fun commissionTotal(
    ticker: String,
    quantity: BigDecimal,
    commission: BigDecimal,
): BigDecimal {
    val total =
        (if (isCoinPair(ticker)) commission else commission.multiply(quantity))
            .setScale(MONEY_SCALE, RoundingMode.HALF_UP)
    if (total.signum() == 0) throw invalidField("commission", "is too small: its total rounds to zero")
    return total
}

/**
 * A commission or tax as entered. Zero means there is none, so it comes back
 * null; a negative figure, or one finer than its column holds, is rejected.
 */
fun optionalFee(
    value: BigDecimal,
    field: String,
    scale: Int,
): BigDecimal? {
    if (value.signum() < 0) throw invalidField(field, "must not be negative")
    if (value.stripTrailingZeros().scale() > scale) {
        throw invalidField(field, "must have at most $scale decimal places")
    }
    return value.takeIf { it.signum() > 0 }
}
