package com.predictfun.mm

/**
 * Fail-closed validation for any future LIVE order submission.
 *
 * This guard does not sign or submit orders. The execution layer must call it
 * immediately before signing/sending each order and must never retry a rejected
 * post-only order with postOnly=false.
 */
object MakerOrderGuard {
    data class Decision(val allowed: Boolean, val reason: String)

    fun validate(
        side: String,
        orderType: String,
        isPostOnly: Boolean,
        feeRateBps: Int,
        price: Double,
        bestBid: Double,
        bestAsk: Double
    ): Decision {
        if (!side.equals("BUY", true) && !side.equals("SELL", true)) {
            return Decision(false, "Unknown order side")
        }
        if (!orderType.equals("LIMIT", true)) {
            return Decision(false, "Only LIMIT orders are permitted")
        }
        if (!isPostOnly) {
            return Decision(false, "Post-only is mandatory; taker execution is forbidden")
        }
        if (feeRateBps != 0) {
            return Decision(false, "Market/order feeRateBps is not zero")
        }
        if (!price.isFinite() || price <= 0.0 || price >= 1.0 ||
            !bestBid.isFinite() || !bestAsk.isFinite() ||
            bestBid < 0.0 || bestAsk > 1.0 || bestAsk <= bestBid) {
            return Decision(false, "Invalid price or order book")
        }
        if (price <= bestBid || price >= bestAsk) {
            return Decision(false, "Quote must be strictly inside the current spread")
        }
        return Decision(true, "Maker-only order passed: LIMIT + post-only + 0 bps")
    }
}
