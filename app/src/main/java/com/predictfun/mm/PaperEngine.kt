package com.predictfun.mm

import kotlin.math.max
import kotlin.math.min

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
 * Conservative snapshot-based PAPER model.
 * A quote is filled only after the opposite best price trades through it.
 * Book-size reductions are NOT treated as executions because cancellations
 * cannot be distinguished from trades using snapshots alone.
 */
class PaperEngine {
    private var running = false
    private var quoteBid: Double? = null
    private var quoteAsk: Double? = null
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
        quoteBid = book.bids.maxByOrNull { it.price }?.price
        quoteAsk = book.asks.minByOrNull { it.price }?.price
        note = "Котировки выставлены по лучшим ценам. Ожидается проход цены."
        return snapshot()
    }

    @Synchronized
    fun stop(): PaperSnapshot {
        running = false
        quoteBid = null
        quoteAsk = null
        note = "PAPER остановлен; виртуальная позиция сохранена."
        return snapshot()
    }

    @Synchronized
    fun reset(): PaperSnapshot {
        running = false
        quoteBid = null
        quoteAsk = null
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

        val bestBid = book.bids.maxByOrNull { it.price }!!
        val bestAsk = book.asks.minByOrNull { it.price }!!
        mark = midpoint(book)
        quoteBid = bestBid.price
        quoteAsk = bestAsk.price
        if (book.updated > 0) lastBookTime = book.updated
        note = "Живой стакан обновлён. Исполнения не моделируются: публичные book snapshots не подтверждают сделки или очередь."
        return snapshot()
    }

    @Synchronized
    fun snapshot(): PaperSnapshot {
        val equity = mark?.let { cash + inventory * it }
        return PaperSnapshot(
            running, quoteBid, quoteAsk, inventory, cash, feesPaid,
            realizedPnl, mark, equity, fills.toList(), note
        )
    }

    private fun midpoint(book: Book): Double? {
        val bid = book.bids.maxOfOrNull { it.price } ?: return null
        val ask = book.asks.minOfOrNull { it.price } ?: return null
        if (ask < bid) return null
        return (bid + ask) / 2.0
    }
}
