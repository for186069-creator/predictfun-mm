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
            note = "Нет двухстороннего стакана; проверка исполнения пропущена."
            return snapshot()
        }
        if (book.updated > 0 && lastBookTime > 0 && book.updated <= lastBookTime) {
            note = "Снимок стакана не новее предыдущего; исполнение не засчитано."
            return snapshot()
        }

        val bestBid = book.bids.maxByOrNull { it.price }!!
        val bestAsk = book.asks.minByOrNull { it.price }!!
        val bid = quoteBid
        val ask = quoteAsk
        var events = 0

        // A price-through is stronger evidence than a mere reduction in queue size.
        if (bid != null && bestAsk.price <= bid + 1e-9) {
            val qty = min(quoteSize, bestAsk.shares)
            if (qty > 0.0) {
                recordFill("BUY", bid, qty, feeBps, book.updated, "Лучший ask прошёл цену нашей bid-котировки")
                events++
            }
        }
        if (ask != null && bestBid.price >= ask - 1e-9) {
            val qty = min(quoteSize, bestBid.shares)
            if (qty > 0.0) {
                recordFill("SELL", ask, qty, feeBps, book.updated, "Лучший bid прошёл цену нашей ask-котировки")
                events++
            }
        }

        mark = midpoint(book)
        quoteBid = bestBid.price
        quoteAsk = bestAsk.price
        if (book.updated > 0) lastBookTime = book.updated
        note = if (events == 0) {
            "Исполнений нет. Уменьшение объёма очереди не считается сделкой."
        } else {
            "Оценочные PAPER-исполнения: $events. Это модель price-through, не подтверждённые сделки."
        }
        return snapshot()
    }

    private fun recordFill(side: String, price: Double, qty: Double, feeBps: Double, time: Long, reason: String) {
        val notional = price * qty
        val fee = notional * feeBps / 10_000.0
        if (side == "BUY") {
            if (inventory < 0.0) {
                val closeQty = min(qty, -inventory)
                realizedPnl += (averageCost - price) * closeQty
                inventory += closeQty
                if (inventory >= -1e-9) {
                    inventory = 0.0
                    averageCost = 0.0
                }
                val openQty = qty - closeQty
                if (openQty > 0.0) {
                    inventory = openQty
                    averageCost = price
                }
            } else {
                val newQty = inventory + qty
                averageCost = if (newQty > 0.0) ((inventory * averageCost) + (qty * price)) / newQty else 0.0
                inventory = newQty
            }
            cash -= notional + fee
        } else {
            if (inventory > 0.0) {
                val closeQty = min(qty, inventory)
                realizedPnl += (price - averageCost) * closeQty
                inventory -= closeQty
                if (inventory <= 1e-9) {
                    inventory = 0.0
                    averageCost = 0.0
                }
                val openQty = qty - closeQty
                if (openQty > 0.0) {
                    inventory = -openQty
                    averageCost = price
                }
            } else {
                val newAbsQty = -inventory + qty
                averageCost = if (newAbsQty > 0.0) (((-inventory) * averageCost) + (qty * price)) / newAbsQty else 0.0
                inventory -= qty
            }
            cash += notional - fee
        }
        feesPaid += fee
        fills.add(0, PaperFill(side, price, qty, fee, time, reason))
        while (fills.size > 30) fills.removeAt(fills.lastIndex)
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
