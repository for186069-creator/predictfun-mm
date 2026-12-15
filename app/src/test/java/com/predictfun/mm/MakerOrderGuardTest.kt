package com.predictfun.mm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MakerOrderGuardTest {
    private fun validate(
        side: String = "BUY",
        type: String = "LIMIT",
        postOnly: Boolean = true,
        feeBps: Int = 0,
        price: Double = 0.6617,
        bid: Double = 0.6600,
        ask: Double = 0.6800
    ) = MakerOrderGuard.validate(side, type, postOnly, feeBps, price, bid, ask)

    @Test fun allowsOnlyZeroFeePostOnlyLimitInsideSpread() {
        assertTrue(validate().allowed)
        assertTrue(validate(side = "SELL", price = 0.6782).allowed)
    }

    @Test fun rejectsTakerOrNonLimitOrders() {
        assertFalse(validate(postOnly = false).allowed)
        assertFalse(validate(type = "MARKET").allowed)
        assertFalse(validate(type = "FAK").allowed)
    }

    @Test fun rejectsAnyNonzeroFeeRate() {
        assertFalse(validate(feeBps = 1).allowed)
        assertFalse(validate(feeBps = 200).allowed)
    }

    @Test fun rejectsQuotesAtOrOutsideBestPrices() {
        assertFalse(validate(price = 0.6600).allowed)
        assertFalse(validate(price = 0.6800).allowed)
        assertFalse(validate(price = 0.6900).allowed)
    }

    @Test fun rejectsMalformedBooksAndPrices() {
        assertFalse(validate(price = Double.NaN).allowed)
        assertFalse(validate(bid = 0.70, ask = 0.60).allowed)
        assertFalse(validate(side = "BID").allowed)
    }
}
