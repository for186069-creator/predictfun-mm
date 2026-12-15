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
    val maxInventoryShares: Double,
    val startingInventoryShares: Double,
    val fills: List<PaperFill>,
    val note: String
)

/**
 * PAPER quote, inventory and accounting simulator.
 * Public maker-match events provide trade flow, not proof of our hypothetical
 * order's queue priority. Fills are estimates and are labeled as such.
 * Multi-maker transactions are ignored because per-maker fill allocation is absent.
 */
class PaperEngine {
    private var running = false
    private var quoteBid: Double? = null
    private var quoteAsk: Double? = null
    private var bidQueueAhead = 0.0
    private var askQueueAhead = 0.0
    private var bidQuotePlacedAtMs = 0L
    private var askQuotePlacedAtMs = 0L
    private var quoteSize = 5.0
    private var maxInventoryShares = 25.0
    private var startingInventoryShares = 0.0
    private var feeRate = 0.0
    private var tickDecimals = 4
    private var bidRemaining = 0.0
    private var askRemaining = 0.0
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
    private var latestBook: Book? = null
    private var note = "Остановлен"

    @Synchronized
    fun start(book: Book, quoteSize: Double, feeBps: Double,
              maxInventoryShares: Double = quoteSize * 5.0,
              tickDecimals: Int = 4,
              initialInventoryShares: Double = quoteSize): PaperSnapshot {
        require(quoteSize > 0.0 && quoteSize.isFinite()) { "Размер заявки должен быть больше нуля" }
        require(feeBps >= 0.0 && feeBps <= 1000.0) { "Комиссия должна быть от 0 до 1000 bps" }
        require(maxInventoryShares >= quoteSize && maxInventoryShares.isFinite()) { "Лимит позиции должен быть не меньше размера одной заявки" }
        require(tickDecimals in 0..6) { "Некорректная точность цены рынка" }
        require(initialInventoryShares >= 0.0 && initialInventoryShares.isFinite() &&
            initialInventoryShares <= maxInventoryShares) { "Стартовый инвентарь должен быть от нуля до лимита позиции" }
        this.tickDecimals = tickDecimals
        require(book.bids.isNotEmpty() && book.asks.isNotEmpty()) { "Для запуска нужны обе стороны стакана" }
        require(midpoint(book) != null) { "Некорректный стакан: ASK должен быть выше BID" }
        this.quoteSize = quoteSize
        this.maxInventoryShares = maxInventoryShares
        feeRate = feeBps / 10_000.0
        running = true
        lastMarketId = book.id
        lastBookTime = book.updated
        latestBook = book
        mark = midpoint(book)
        if (fills.isEmpty() && inventory == 0.0 && cash == 0.0) {
            startingInventoryShares = initialInventoryShares
            inventory = initialInventoryShares
            averageCost = mark ?: 0.0
            cash = -(inventory * averageCost)
        }
        updateInsideSpreadQuotes(book)
        note = "PAPER запущен с виртуальным стартовым инвентарём %.3f shares; обе стороны котируются с учётом позиции.".format(java.util.Locale.US, startingInventoryShares)
        return snapshot()
    }

    @Synchronized
    fun stop(): PaperSnapshot {
        running = false
        quoteBid = null
        quoteAsk = null
        bidRemaining = 0.0
        askRemaining = 0.0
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
        bidRemaining = 0.0
        askRemaining = 0.0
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
        latestBook = null
        startingInventoryShares = 0.0
        note = "PAPER статистика сброшена."
        return snapshot()
    }

    @Synchronized
    fun onBook(book: Book, quoteSize: Double, feeBps: Double, tickDecimals: Int = this.tickDecimals): PaperSnapshot {
        require(quoteSize > 0.0 && quoteSize.isFinite()) { "Размер заявки должен быть больше нуля" }
        require(feeBps >= 0.0 && feeBps <= 1000.0) { "Комиссия должна быть от 0 до 1000 bps" }
        if (!running) return snapshot()
        if (book.id != lastMarketId) {
            running = false
            clearQuotes()
            note = "Выбран другой рынок. PAPER автоматически остановлен."
            return snapshot()
        }
        if (book.bids.isEmpty() || book.asks.isEmpty()) {
            running = false
            clearQuotes()
            note = "Нет двухстороннего стакана. PAPER автоматически остановлен."
            return snapshot()
        }
        if (book.updated > 0 && lastBookTime > 0 && book.updated <= lastBookTime) {
            note = "Снимок не новее предыдущего; обновление пропущено."
            return snapshot()
        }

        require(tickDecimals in 0..6) { "Некорректная точность цены рынка" }
        this.tickDecimals = tickDecimals
        mark = midpoint(book)
        latestBook = book
        if (mark == null) {
            running = false
            clearQuotes()
            note = "Некорректный стакан: ASK не выше BID. PAPER остановлен."
            return snapshot()
        }
        updateInsideSpreadQuotes(book)
        if (book.updated > 0) lastBookTime = book.updated
        note = when {
            quoteBid == null && quoteAsk != null -> "Инвентарь у лимита или BUY временно выключен; оставлен SELL для разгрузки."
            quoteBid != null && quoteAsk == null -> "BUY активен; SELL появится после накопления позиции."
            quoteBid == null && quoteAsk == null -> "Нет допустимых котировок внутри текущего спреда."
            else -> "Котировки пересчитаны с учётом инвентаря; исполнения PAPER остаются оценочными."
        }
        return snapshot()
    }

    @Synchronized
    fun onMarketTrades(trades: List<MarketTrade>): PaperSnapshot {
        if (!running) return snapshot()
        val fillsBefore = fills.size
        for (trade in trades.sortedBy { it.executedAtMs }) {
            if (trade.id.isBlank() || !seenMatchIds.add(trade.id)) continue
            // amountFilled is transaction-level. Multi-maker events cannot be safely
            // allocated to one maker order, so they are deliberately ignored.
            if (trade.executedAtMs <= 0L || trade.makers.size != 1) continue
            val maker = trade.makers.single()
            val rawPrice = maker.price ?: continue
            val makerAmount = maker.shares ?: continue
            val transactionAmount = trade.shares ?: continue
            if (trade.executedAtMs <= 0L || !rawPrice.isFinite() || rawPrice !in 0.0..1.0 ||
                !makerAmount.isFinite() || makerAmount <= 0.0 ||
                !transactionAmount.isFinite() || transactionAmount <= 0.0) continue

            // The API book is priced on YES (indexSet=1). A NO BID is a YES ASK,
            // and a NO ASK is a YES BID at the complementary price.
            val yesPrice: Double
            val yesSide: String
            when (maker.outcomeIndex) {
                1 -> {
                    yesPrice = rawPrice
                    yesSide = maker.side
                }
                2 -> {
                    val factor = Math.pow(10.0, tickDecimals.toDouble())
                    yesPrice = (factor - kotlin.math.round(rawPrice * factor)) / factor
                    yesSide = when {
                        maker.side.equals("bid", true) -> "ask"
                        maker.side.equals("ask", true) -> "bid"
                        else -> continue
                    }
                }
                else -> continue
            }
            // A public fill at exactly our hypothetical price belongs to another maker.
            // Its queue position versus our simulated order is unknowable, so do not count it.
            // A trade-through (execution strictly beyond our quote) is stronger evidence:
            // a resting quote at our better price should have been reached first.
            val flow = transactionAmount
            when {
                yesSide.equals("bid", true) && quoteBid != null &&
                    trade.executedAtMs > bidQuotePlacedAtMs && yesPrice < quoteBid!! - 0.0000005 -> {
                    val room = (maxInventoryShares - inventory).coerceAtLeast(0.0)
                    val qty = minOf(flow, bidRemaining, room)
                    if (qty > 0.0) {
                        recordBuy(qty, quoteBid!!, trade.executedAtMs)
                        bidRemaining = (bidRemaining - qty).coerceAtLeast(0.0)
                        if (askRemaining <= 0.0) {
                            askRemaining = minOf(quoteSize, inventory)
                            askQuotePlacedAtMs = trade.executedAtMs
                            askQueueAhead = 0.0
                        }
                    }
                }
                yesSide.equals("ask", true) && quoteAsk != null &&
                    trade.executedAtMs > askQuotePlacedAtMs && yesPrice > quoteAsk!! + 0.0000005 -> {
                    val qty = minOf(flow, askRemaining, inventory)
                    if (qty > 0.0) {
                        recordSell(qty, quoteAsk!!, trade.executedAtMs)
                        askRemaining = (askRemaining - qty).coerceAtLeast(0.0)
                    }
                }
            }
        }
        if (fills.size > fillsBefore && latestBook != null) {
            // Reprice immediately after inventory changes: reduce the risk-increasing side
            // and make the inventory-reducing side more competitive.
            updateInsideSpreadQuotes(latestBook!!)
        }
        note = "PAPER: " + fills.size + " оценочных исполнений. Учитываются только trade-through; сделки точно по нашей цене пропускаются из-за неизвестной очереди."
        return snapshot()
    }

    private fun recordBuy(qty: Double, price: Double, time: Long) {
        val notional = qty * price
        val fee = notional * feeRate
        val oldCost = inventory * averageCost
        inventory += qty
        averageCost = (oldCost + notional + fee) / inventory
        cash -= notional + fee
        feesPaid += fee
        fills.add(PaperFill("BUY", price, qty, fee, time,
            "Оценка по trade-through ниже виртуального BUY-лимита; точная очередь не моделируется."))
    }

    private fun recordSell(qty: Double, price: Double, time: Long) {
        val notional = qty * price
        val fee = notional * feeRate
        cash += notional - fee
        realizedPnl += notional - fee - averageCost * qty
        inventory = (inventory - qty).coerceAtLeast(0.0)
        if (inventory <= 1e-9) { inventory = 0.0; averageCost = 0.0 }
        feesPaid += fee
        fills.add(PaperFill("SELL", price, qty, fee, time,
            "Оценка по trade-through выше виртуального SELL-лимита; ограничено имеющейся позицией."))
    }

    @Synchronized
    fun snapshot(): PaperSnapshot {
        val equity = mark?.let { cash + inventory * it }
        return PaperSnapshot(
            running, quoteBid, quoteAsk, bidQueueAhead, askQueueAhead, inventory, cash, feesPaid,
            realizedPnl, mark, equity, maxInventoryShares, startingInventoryShares, fills.toList(), note
        )
    }

    /**
     * Inventory-aware maker quoting.
     * At zero inventory only BUY is quoted. As inventory grows, BUY moves
     * away from the market and SELL moves toward it. At the hard inventory
     * cap BUY is disabled while SELL remains available to reduce exposure.
     */
    private fun updateInsideSpreadQuotes(book: Book) {
        val bestBid = book.bids.maxOfOrNull { it.price }
        val bestAsk = book.asks.minOfOrNull { it.price }
        if (bestBid == null || bestAsk == null || !bestBid.isFinite() || !bestAsk.isFinite()) {
            clearQuotes()
            return
        }
        val spread = bestAsk - bestBid
        val tick = Math.pow(10.0, -tickDecimals.toDouble())
        if (spread <= 2.0 * tick || bestBid < 0.0 || bestAsk > 1.0) {
            clearQuotes()
            return
        }

        val inventoryRatio = (inventory / maxInventoryShares).coerceIn(0.0, 1.0)
        val canBuy = inventory < maxInventoryShares - 1e-9
        val canSell = inventory > 1e-9

        val inventoryImbalance = (inventoryRatio - 0.5) * 2.0
        // Below target inventory: compete harder to buy and less hard to sell.
        // Above target inventory: back off bids and make asks more competitive.
        val bidFraction = 0.085 - 0.040 * inventoryImbalance
        val askFraction = 0.090 + 0.050 * inventoryImbalance
        val candidateBid = if (canBuy) ceil((bestBid + spread * bidFraction) / tick - 1e-9) * tick else null
        val candidateAsk = if (canSell) floor((bestAsk - spread * askFraction) / tick + 1e-9) * tick else null

        var bid = candidateBid?.takeIf { it > bestBid && it < bestAsk }
        var ask = candidateAsk?.takeIf { it > bestBid && it < bestAsk }
        // If rounding or an unusually narrow spread makes the quotes cross,
        // sacrifice BUY first: it increases inventory, whereas SELL reduces it.
        if (bid != null && ask != null && bid >= ask) bid = null

        if (bid == null) {
            quoteBid = null
            bidRemaining = 0.0
            bidQueueAhead = 0.0
        } else {
            val changed = quoteBid == null || abs(quoteBid!! - bid) >= 0.0000005 || bidRemaining <= 0.0
            quoteBid = bid
            if (changed) {
                bidQueueAhead = book.bids.filter { abs(it.price - bid) < 0.0000005 }.sumOf { it.shares }
                bidQuotePlacedAtMs = System.currentTimeMillis()
                bidRemaining = minOf(quoteSize, (maxInventoryShares - inventory).coerceAtLeast(0.0))
            }
        }

        if (ask == null) {
            quoteAsk = null
            askRemaining = 0.0
            askQueueAhead = 0.0
        } else {
            val changed = quoteAsk == null || abs(quoteAsk!! - ask) >= 0.0000005 || askRemaining <= 0.0
            quoteAsk = ask
            if (changed) {
                askQueueAhead = book.asks.filter { abs(it.price - ask) < 0.0000005 }.sumOf { it.shares }
                askQuotePlacedAtMs = System.currentTimeMillis()
                askRemaining = minOf(quoteSize, inventory)
            }
        }
    }

    private fun clearQuotes() {
        quoteBid = null; quoteAsk = null
        bidRemaining = 0.0; askRemaining = 0.0
        bidQueueAhead = 0.0; askQueueAhead = 0.0
    }

    private fun midpoint(book: Book): Double? {
        val bid = book.bids.maxOfOrNull { it.price } ?: return null
        val ask = book.asks.minOfOrNull { it.price } ?: return null
        if (ask < bid) return null
        return (bid + ask) / 2.0
    }
}
