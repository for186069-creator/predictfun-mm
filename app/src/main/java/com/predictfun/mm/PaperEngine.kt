package com.predictfun.mm

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.abs

data class PaperFill(
    val side: String,
    val price: Double,
    val shares: Double,
    val fee: Double,
    val timestampMs: Long,
    val reason: String
)

data class PaperSnapshot(
    val running: Boolean,
    val bidQuote: Double?,
    val askQuote: Double?,
    val bidQueueAhead: Double,
    val askQueueAhead: Double,
    val inventory: Double,
    val cash: Double,
    val feesPaid: Double,
    val realizedPnl: Double,
    val markPrice: Double?,
    val equityPnl: Double?,
    val fills: List<PaperFill>,
    val note: String
)

/**
 * Conservative PAPER quote and queue tracker.
 * It estimates volume ahead from the book at quote placement and reduces it
 * only with confirmed maker match events at the exact price and YES outcome.
 * It deliberately does not infer our own fills from public trades.
 */
class PaperEngine {
    private var running = false
    private var quoteBid: Double? = null
    private var quoteAsk: Double? = null
    private var bidQueueAhead = 0.0
    private var askQueueAhead = 0.0
    private var bidQuotePlacedAtMs = 0L
    private var askQuotePlacedAtMs = 0L
    private val seenMatchIds = linkedSetOf<String>()
    private var inventory = 0.0
    private var averageCost = 0.0
    private var cash = 0.0
    private var feesPaid = 0.0
    private var realizedPnl = 0.0
    private var mark: Double? = null
    private val fills = mutableListOf<PaperFill>()
    private var lastBookTime = 0L
    private var lastMarketId = -1L
    private var note = "Остановлен"

    @Synchronized
    fun start(book: Book, quoteSize: Double, feeBps: Double): PaperSnapshot {
        require(quoteSize > 0.0 && quoteSize.isFinite()) { "Размер заявки должен быть больше нуля" }
        require(feeBps >= 0.0 && feeBps <= 1000.0) { "Комиссия должна быть от 0 до 1000 bps" }
        require(book.bids.isNotEmpty() && book.asks.isNotEmpty()) { "Для запуска нужны обе стороны стакана" }
        running = true
        lastMarketId = book.id
        lastBookTime = book.updated
        mark = midpoint(book)
        updateInsideSpreadQuotes(book)
        note = "PAPER-котировки рассчитаны внутри спреда: bid +8.5%, ask -9.0% от ширины спреда."
        return snapshot()
    }

    @Synchronized
    fun stop(): PaperSnapshot {
        running = false
        quoteBid = null
        quoteAsk = null
        bidQueueAhead = 0.0
        askQueueAhead = 0.0
        note = "PAPER остановлен; виртуальная позиция сохранена."
        return snapshot()
    }

    @Synchronized
    fun reset(): PaperSnapshot {
        running = false
        quoteBid = null
        quoteAsk = null
        bidQueueAhead = 0.0
        askQueueAhead = 0.0
        bidQuotePlacedAtMs = 0L
        askQuotePlacedAtMs = 0L
        seenMatchIds.clear()
        inventory = 0.0
        averageCost = 0.0
        cash = 0.0
        feesPaid = 0.0
        realizedPnl = 0.0
        mark = null
        fills.clear()
        lastBookTime = 0L
        lastMarketId = -1L
        note = "PAPER статистика сброшена."
        return snapshot()
    }

    @Synchronized
    fun onBook(book: Book, quoteSize: Double, feeBps: Double): PaperSnapshot {
        require(quoteSize > 0.0 && quoteSize.isFinite()) { "Размер заявки должен быть больше нуля" }
        require(feeBps >= 0.0 && feeBps <= 1000.0) { "Комиссия должна быть от 0 до 1000 bps" }
        if (!running) return snapshot()
        if (book.id != lastMarketId) {
            note = "Выбран другой рынок. Останови и запусти PAPER заново."
            running = false
            quoteBid = null
            quoteAsk = null
            bidQueueAhead = 0.0
            askQueueAhead = 0.0
            return snapshot()
        }
        if (book.bids.isEmpty() || book.asks.isEmpty()) {
            note = "Нет двухстороннего стакана; обновление пропущено."
            return snapshot()
        }
        if (book.updated > 0 && lastBookTime > 0 && book.updated <= lastBookTime) {
            note = "Снимок не новее предыдущего; обновление пропущено."
            return snapshot()
        }

        mark = midpoint(book)
        updateInsideSpreadQuotes(book)
        if (book.updated > 0) lastBookTime = book.updated
        if (quoteBid == null || quoteAsk == null) {
            note = "Спред слишком узкий или некорректный: безопасные внутренние котировки не выставлены."
        } else {
            note = "Живой стакан обновлён. PAPER bid/ask стоят внутри спреда; исполнения пока не моделируются."
        }
        return snapshot()
    }

    @Synchronized
    fun onMarketTrades(trades: List<MarketTrade>): PaperSnapshot {
        if (!running) return snapshot()
        for (trade in trades.sortedBy { it.executedAtMs }) {
            if (trade.id.isBlank() || !seenMatchIds.add(trade.id)) continue
            // The API exposes maker.amount (the maker order size) but only one
            // transaction-level amountFilled. Per-maker fill quantities are not
            // provided. Do not allocate a multi-maker transaction to one order.
            if (trade.makers.size != 1) continue
            val maker = trade.makers.single()
            if (maker.outcomeIndex != 1 || maker.shares == null || maker.price == null ||
                !maker.shares.isFinite() || maker.shares <= 0.0) continue
            val transactionFill = trade.shares ?: continue
            if (!transactionFill.isFinite() || transactionFill <= 0.0) continue
            // With exactly one maker, the transaction fill can be attributed to
            // that maker, capped by its reported order amount.
            val attributableFill = minOf(transactionFill, maker.shares)
            if (attributableFill <= 0.0) continue
            val side = maker.side.lowercase()
            val makerPrice = maker.price
            if (trade.executedAtMs > bidQuotePlacedAtMs &&
                side == "bid" && quoteBid != null &&
                abs(makerPrice - quoteBid!!) < 0.0000005) {
                bidQueueAhead = (bidQueueAhead - attributableFill).coerceAtLeast(0.0)
            }
            if (trade.executedAtMs > askQuotePlacedAtMs &&
                side == "ask" && quoteAsk != null &&
                abs(makerPrice - quoteAsk!!) < 0.0000005) {
                askQueueAhead = (askQueueAhead - attributableFill).coerceAtLeast(0.0)
            }
        }
        note = "Очередь обновляется только по match-событиям с одним maker; многомейкерные сделки пропускаются. PAPER-исполнения не моделируются."
        return snapshot()
    }
    @Synchronized
    fun snapshot(): PaperSnapshot {
        val equity = mark?.let { cash + inventory * it }
        return PaperSnapshot(
            running, quoteBid, quoteAsk, bidQueueAhead, askQueueAhead, inventory, cash, feesPaid,
            realizedPnl, mark, equity, fills.toList(), note
        )
    }

    /**
     * Hardcoded inside-spread placement:
     * BUY moves 8.5% of spread up from best bid.
     * SELL moves 9.0% of spread down from best ask.
     * Tick size: 0.0001.
     * Example: 0.6600 / 0.6800 -> 0.6617 / 0.6782.
     */
    private fun updateInsideSpreadQuotes(book: Book) {
        val bestBid = book.bids.maxOfOrNull { it.price }
        val bestAsk = book.asks.minOfOrNull { it.price }
        if (bestBid == null || bestAsk == null || !bestBid.isFinite() || !bestAsk.isFinite()) {
            quoteBid = null
            quoteAsk = null
            bidQueueAhead = 0.0
            askQueueAhead = 0.0
            return
        }
        val spread = bestAsk - bestBid
        val tick = 0.0001
        if (spread <= 2.0 * tick || bestBid < 0.0 || bestAsk > 1.0) {
            quoteBid = null
            quoteAsk = null
            bidQueueAhead = 0.0
            askQueueAhead = 0.0
            return
        }
        val rawBid = bestBid + spread * 0.085
        val rawAsk = bestAsk - spread * 0.090
        val bid = ceil(rawBid / tick - 1e-9) * tick
        val ask = floor(rawAsk / tick + 1e-9) * tick
        if (bid <= bestBid || ask >= bestAsk || bid >= ask) {
            quoteBid = null
            quoteAsk = null
            bidQueueAhead = 0.0
            askQueueAhead = 0.0
            return
        }
        val bidChanged = quoteBid == null || abs(quoteBid!! - bid) >= 0.0000005
        val askChanged = quoteAsk == null || abs(quoteAsk!! - ask) >= 0.0000005
        quoteBid = bid
        quoteAsk = ask
        if (bidChanged) {
            bidQueueAhead = book.bids.filter { abs(it.price - bid) < 0.0000005 }.sumOf { it.shares }
            bidQuotePlacedAtMs = System.currentTimeMillis()
        }
        if (askChanged) {
            askQueueAhead = book.asks.filter { abs(it.price - ask) < 0.0000005 }.sumOf { it.shares }
            askQuotePlacedAtMs = System.currentTimeMillis()
        }
    }

    private fun midpoint(book: Book): Double? {
        val bid = book.bids.maxOfOrNull { it.price } ?: return null
        val ask = book.asks.minOfOrNull { it.price } ?: return null
        if (ask < bid) return null
        return (bid + ask) / 2.0
    }
}
