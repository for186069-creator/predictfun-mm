package com.predictfun.mm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaperEngineTest {
    private fun book(bid: Double = 0.50, ask: Double = 0.60) =
        Book(77L, listOf(Level(bid, 100.0)), listOf(Level(ask, 100.0)), 1L)

    private fun trade(
        id: String,
        side: String,
        price: Double,
        shares: Double,
        time: Long,
        makers: List<MatchMakerFill> = listOf(
            MatchMakerFill(side, price, 100.0, 1, "yes-token", "signer", "order")
        )
    ) = MarketTrade(
        id, 77L, price, shares, "2026-12-13T00:00:00Z", time,
        if (side.equals("bid", true)) "Ask" else "Bid",
        price, 1, "yes-token", makers, "0x$id"
    )

    @Test
    fun quotesStayInsideSpreadAndMatchRequiredExample() {
        val engine = PaperEngine()
        val state = engine.start(book(0.66, 0.68), 5.0, 0.0, 25.0, 4, 5.0)
        assertTrue(state.bidQuote!! > 0.66)
        assertTrue(state.askQuote!! < 0.68)
        assertTrue(state.askQuote!! > state.bidQuote!!)
        assertEquals(5.0, state.startingInventoryShares, 1e-9)
    }

    @Test
    fun tradeThroughBidAndAskCreateCappedEstimatedFillsAndPnl() {
        val engine = PaperEngine()
        val start = engine.start(book(), 5.0, 100.0, 25.0, 4, 0.0)
        val bid = start.bidQuote!!
        val t0 = System.currentTimeMillis() + 1000L

        val afterBuy = engine.onMarketTrades(listOf(trade("buy-1", "Bid", bid - 0.01, 2.0, t0)))
        val ask = afterBuy.askQuote!!
        assertEquals(2.0, afterBuy.inventory, 1e-9)
        assertEquals(1, afterBuy.fills.size)
        assertEquals("BUY", afterBuy.fills[0].side)
        assertEquals(2.0 * bid * 0.01, afterBuy.feesPaid, 1e-9)

        val afterSell = engine.onMarketTrades(listOf(trade("sell-1", "Ask", ask + 0.01, 2.0, t0 + 1000L)))
        assertEquals(0.0, afterSell.inventory, 1e-9)
        assertEquals(2, afterSell.fills.size)
        assertEquals("SELL", afterSell.fills[1].side)
        assertTrue(afterSell.realizedPnl > 0.0)
        assertTrue(afterSell.feesPaid > afterBuy.feesPaid)
    }

    @Test
    fun exactPricePublicMakerMatchIsNotCountedBecauseQueuePriorityIsUnknown() {
        val engine = PaperEngine()
        val start = engine.start(book(), 5.0, 0.0, 25.0, 4, 0.0)
        val time = System.currentTimeMillis() + 1000L
        val event = trade("same-price", "Bid", start.bidQuote!!, 2.0, time)
        val state = engine.onMarketTrades(listOf(event))
        assertTrue(state.fills.isEmpty())
        assertEquals(0.0, state.inventory, 1e-9)
    }

    @Test
    fun duplicateAndMultiMakerEventsDoNotCreateExtraFills() {
        val engine = PaperEngine()
        val start = engine.start(book(), 5.0, 0.0, 25.0, 4, 0.0)
        val time = System.currentTimeMillis() + 1000L
        val single = trade("same-id", "Bid", start.bidQuote!! - 0.01, 1.0, time)
        val multi = trade(
            "multi-id", "Bid", start.bidQuote!!, 10.0, time + 1L,
            listOf(
                MatchMakerFill("Bid", start.bidQuote, 10.0, 1, "yes", "a", "a"),
                MatchMakerFill("Bid", start.bidQuote, 10.0, 1, "yes", "b", "b")
            )
        )
        val state = engine.onMarketTrades(listOf(single, single, multi))
        assertEquals(1, state.fills.size)
        assertEquals(1.0, state.inventory, 1e-9)
    }


    @Test
    fun noOutcomeBidIsNormalizedToYesAskAndCanEstimateSell() {
        val engine = PaperEngine()
        val start = engine.start(book(), 5.0, 0.0, 25.0, 4, 5.0)
        val yesAsk = start.askQuote!!
        val noBidPrice = 1.0 - (yesAsk + 0.01)
        val maker = MatchMakerFill("Bid", noBidPrice, 2.0, 2, "no-token", "signer", "no-bid")
        val event = trade("no-bid-sell", "Bid", noBidPrice, 2.0, System.currentTimeMillis() + 1000L, listOf(maker))
        val state = engine.onMarketTrades(listOf(event))
        assertEquals(3.0, state.inventory, 1e-9)
        assertEquals("SELL", state.fills.single().side)
        assertEquals(yesAsk, state.fills.single().price, 0.000001)
    }

    @Test
    fun noOutcomeAskIsNormalizedToYesBidAndCanEstimateBuy() {
        val engine = PaperEngine()
        val start = engine.start(book(), 5.0, 0.0, 25.0, 4, 0.0)
        val yesBid = start.bidQuote!!
        val noAskPrice = 1.0 - (yesBid - 0.01)
        val maker = MatchMakerFill("Ask", noAskPrice, 2.0, 2, "no-token", "signer", "no-ask")
        val event = trade("no-ask-buy", "Ask", noAskPrice, 2.0, System.currentTimeMillis() + 1000L, listOf(maker))
        val state = engine.onMarketTrades(listOf(event))
        assertEquals(2.0, state.inventory, 1e-9)
        assertEquals("BUY", state.fills.single().side)
        assertEquals(yesBid, state.fills.single().price, 0.000001)
    }

    @Test
    fun paperStopsOnMarketSwitch() {
        val engine = PaperEngine()
        engine.start(book(), 5.0, 0.0)
        val other = Book(78L, listOf(Level(0.5, 10.0)), listOf(Level(0.6, 10.0)), 2L)
        val state = engine.onBook(other, 5.0, 0.0)
        assertFalse(state.running)
        assertTrue(state.note.contains("другой рынок"))
    }

    @Test
    fun makerBuyAmountIsConvertedFromUsdtToShares() {
        assertEquals(10.0, makerAmountToShares("Bid", "4300000000000000000", "430000000000000000")!!, 1e-9)
        assertEquals(10.0, makerAmountToShares("Ask", "10000000000000000000", "430000000000000000")!!, 1e-9)
        assertEquals(null, makerAmountToShares("Unknown", "1000000000000000000", "500000000000000000"))
    }

    @Test
    fun quoteRoundingUsesMarketDecimalPrecision() {
        val engine = PaperEngine()
        val state = engine.start(book(0.66, 0.70), 5.0, 0.0, 25.0, 3, 12.5)
        assertEquals(0.664, state.bidQuote!!, 0.000001)
        assertEquals(0.696, state.askQuote!!, 0.000001)
    }

    @Test
    fun markLossDoesNotActAsOrdinaryStopAndSellSideRemainsForInventoryReduction() {
        val engine = PaperEngine()
        val start = engine.start(book(), 5.0, 0.0, 5.0, 4, 0.0)
        val time = System.currentTimeMillis() + 1000L
        val afterBuy = engine.onMarketTrades(listOf(trade("risk-buy", "Bid", start.bidQuote!! - 0.01, 5.0, time)))
        assertEquals(5.0, afterBuy.inventory, 1e-9)
        assertEquals(null, afterBuy.bidQuote)
        assertTrue(afterBuy.askQuote != null)

        val fallingBook = Book(77L, listOf(Level(0.10, 100.0)), listOf(Level(0.20, 100.0)), 2L)
        val repriced = engine.onBook(fallingBook, 5.0, 0.0, 4)
        assertTrue(repriced.running)
        assertEquals(null, repriced.bidQuote)
        assertTrue(repriced.askQuote != null)
    }

    @Test
    fun inventorySkewsBidAwayAndAskTowardTheMarket() {
        val engine = PaperEngine()
        val start = engine.start(book(), 5.0, 0.0, 25.0, 4, 12.5)
        val time = System.currentTimeMillis() + 1000L
        val afterBuy = engine.onMarketTrades(listOf(trade("skew-buy", "Bid", start.bidQuote!! - 0.01, 5.0, time)))
        assertTrue(afterBuy.bidQuote!! < start.bidQuote!!)
        assertTrue(afterBuy.askQuote!! < start.askQuote!!)
    }

    @Test
    fun startingInventoryCreatesBothQuotesAndCannotSellBelowZero() {
        val engine = PaperEngine()
        val start = engine.start(book(), 5.0, 0.0, 25.0, 4, 3.0)
        assertTrue(start.bidQuote != null)
        val firstAsk = start.askQuote!!
        assertEquals(3.0, start.inventory, 1e-9)
        assertEquals(0.0, start.equityPnl!!, 1e-9)

        val time = System.currentTimeMillis() + 1000L
        val afterFirstSell = engine.onMarketTrades(
            listOf(trade("initial-sell-1", "Ask", firstAsk + 0.01, 2.0, time))
        )
        assertEquals(1.0, afterFirstSell.inventory, 1e-9)
        assertTrue(afterFirstSell.askQuote != null)

        val secondAsk = afterFirstSell.askQuote!!
        val afterSecondSell = engine.onMarketTrades(
            listOf(trade("initial-sell-2", "Ask", secondAsk + 0.01, 10.0, time + 2000L))
        )
        assertEquals(0.0, afterSecondSell.inventory, 1e-9)
        assertEquals(null, afterSecondSell.askQuote)
        assertTrue(afterSecondSell.inventory >= 0.0)
    }

    @Test
    fun belowTargetInventoryMakesBidMoreCompetitiveAndAskLessCompetitive() {
        val lowInventoryEngine = PaperEngine()
        val neutralEngine = PaperEngine()
        val low = lowInventoryEngine.start(book(), 5.0, 0.0, 25.0, 4, 2.5)
        val neutral = neutralEngine.start(book(), 5.0, 0.0, 25.0, 4, 12.5)

        assertTrue(low.bidQuote!! > neutral.bidQuote!!)
        assertTrue(low.askQuote!! > neutral.askQuote!!)
    }

    @Test
    fun oneSidedBookAutomaticallyStopsPaper() {
        val engine = PaperEngine()
        engine.start(book(), 5.0, 0.0, 25.0, 4, 0.0)
        val oneSided = Book(77L, listOf(Level(0.50, 10.0)), emptyList(), 2L)
        val state = engine.onBook(oneSided, 5.0, 0.0)
        assertFalse(state.running)
        assertTrue(state.note.contains("Нет двухстороннего стакана"))
        assertEquals(null, state.bidQuote)
        assertEquals(null, state.askQuote)
    }

    @Test(expected = IllegalArgumentException::class)
    fun startRejectsCrossedBook() {
        PaperEngine().start(book(0.60, 0.50), 5.0, 0.0)
    }
}
