package com.predictfun.mm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarketScannerTest {
    private fun market() = Market(101L, "Test market", "OPEN", 4)
    private fun book(bid: Double = 0.50, ask: Double = 0.52) = Book(
        101L, listOf(Level(bid, 100.0), Level(bid - 0.01, 50.0)),
        listOf(Level(ask, 100.0), Level(ask + 0.01, 50.0)), 100L
    )
    private fun trades(now: Long, count: Int = 3, shares: Double = 5.0) = (1..count).map { i ->
        MarketTrade("tx" + i, 101L, 0.52, shares, "2026-12-13T00:00:00Z", now - i * 60_000L,
            "Ask", 0.52, 1, "yes", emptyList(), "hash" + i)
    }

    @Test fun activeLiquidNarrowSpreadMarketPasses() {
        val now = System.currentTimeMillis()
        val result = MarketScanner.assess(market(), book(), trades(now), now)
        assertTrue(result.eligible)
        assertEquals(3, result.recentMatchCount)
        assertEquals(15.0, result.recentVolumeShares, 1e-9)
        assertTrue(result.score > 0.0)
    }

    @Test fun extremeSpreadIsRejectedEvenWithTrades() {
        val now = System.currentTimeMillis()
        val result = MarketScanner.assess(market(), book(0.02, 0.99), trades(now), now)
        assertFalse(result.eligible)
        assertTrue(result.reason.contains("Спред выше"))
        assertEquals(0.0, result.score, 1e-9)
    }


    @Test fun spreadBelowMinimumIsRejected() {
        val now = System.currentTimeMillis()
        val result = MarketScanner.assess(market(), book(0.50, 0.512), trades(now), now)
        assertFalse(result.eligible)
        assertTrue(result.reason.contains("ниже минимальных 1.5"))
        assertEquals(0.0, result.score, 1e-9)
    }

    @Test fun emptyTradeHistoryIsRejected() {
        val now = System.currentTimeMillis()
        val result = MarketScanner.assess(market(), book(), emptyList(), now)
        assertFalse(result.eligible)
        assertTrue(result.reason.contains("Мало сделок"))
    }

    @Test fun staleTradesDoNotCount() {
        val now = System.currentTimeMillis()
        val stale = trades(now - MarketScanner.WINDOW_MS - 1L)
        val result = MarketScanner.assess(market(), book(), stale, now)
        assertFalse(result.eligible)
        assertEquals(0, result.recentMatchCount)
    }
    @Test fun nonTradingMarketCannotBeEligibleEvenWithLiquidBookAndTrades() {
        val now = System.currentTimeMillis()
        val paused = Market(101L, "Paused test market", "CANCEL_ONLY", 4)
        val result = MarketScanner.assess(paused, book(), trades(now), now)
        assertFalse(result.eligible)
        assertTrue(result.reason.contains("Торговый статус не OPEN"))
    }

    @Test fun assessmentExposesIndependentSpreadAndDepthGates() {
        val now = System.currentTimeMillis()
        val result = MarketScanner.assess(market(), book(), trades(now), now)
        assertTrue(result.hasTwoSidedBook)
        assertTrue(result.spreadInRange)
        assertTrue(result.depthPass)
        assertTrue(result.activityChecked)
    }

    @Test fun insufficientTopThreeDepthIsRejected() {
        val now = System.currentTimeMillis()
        val thin = Book(101L, listOf(Level(0.50, 5.0)), listOf(Level(0.52, 5.0)), now)
        val result = MarketScanner.assess(market(), thin, trades(now), now)
        assertFalse(result.eligible)
        assertFalse(result.depthPass)
        assertTrue(result.reason.contains("Мало глубины"))
    }

}