package com.predictfun.mm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

data class MarketAssessment(
    val market: Market, val book: Book, val recentMatchCount: Int,
    val recentVolumeShares: Double, val bidDepthShares: Double, val askDepthShares: Double,
    val spread: Double, val score: Double, val eligible: Boolean, val reason: String,
    val rejectionReasons: List<String> = emptyList()
)

object MarketScanner {
    const val WINDOW_MS = 30L * 60L * 1000L
    const val MAX_MARKETS_PER_SCAN = 25
    const val MIN_SPREAD = 0.015
    const val MAX_SPREAD = 0.05
    private const val PRICE_EPSILON = 1e-9

    fun assess(market: Market, book: Book, trades: List<MarketTrade>, nowMs: Long): MarketAssessment {
        val bid = book.bids.maxByOrNull { it.price }
        val ask = book.asks.minByOrNull { it.price }
        val spread = if (bid != null && ask != null) ask.price - bid.price else Double.NaN
        val bidDepth = book.bids.sortedByDescending { it.price }.take(3).sumOf { it.shares }
        val askDepth = book.asks.sortedBy { it.price }.take(3).sumOf { it.shares }
        val recent = trades.filter { it.executedAtMs > 0L && it.executedAtMs <= nowMs && nowMs - it.executedAtMs <= WINDOW_MS }
        val volume = recent.sumOf { it.shares?.takeIf { s -> s.isFinite() && s > 0.0 } ?: 0.0 }
        val reasons = buildList {
            if (bid == null || ask == null) add("Нет двухстороннего стакана")
            if (bid != null && ask != null) {
                if (!spread.isFinite() || spread <= 0.0 || bid.price >= ask.price) add("Некорректный/пересечённый стакан")
                if (bid.price <= 0.0 || ask.price >= 1.0) add("Крайняя цена BID/ASK")
                if (spread.isFinite() && spread < MIN_SPREAD - PRICE_EPSILON) add("Спред ниже минимальных 1.5 п.п.")
                if (spread.isFinite() && spread > MAX_SPREAD + PRICE_EPSILON) add("Спред выше 5 п.п.")
            }
            if (bidDepth < 20.0) add("Мало глубины BID: %.3f/20 shares".format(java.util.Locale.US, bidDepth))
            if (askDepth < 20.0) add("Мало глубины ASK: %.3f/20 shares".format(java.util.Locale.US, askDepth))
            if (recent.size < 3) add("Мало сделок за 30 минут: " + recent.size + "/3")
            if (volume < 10.0) add("Малый объём за 30 минут: " + "%.2f".format(java.util.Locale.US, volume) + "/10 shares")
        }
        val eligible = reasons.isEmpty()
        val reason = if (eligible) "Прошёл все фильтры" else reasons.joinToString(" · ")
        val spreadScore = if (spread.isFinite()) ((spread - MIN_SPREAD) / (MAX_SPREAD - MIN_SPREAD)).coerceIn(0.0, 1.0) * 25.0 else 0.0
        val activityScore = (recent.size.coerceAtMost(10) / 10.0) * 30.0
        val volumeScore = (volume / 100.0).coerceIn(0.0, 1.0) * 20.0
        val depthScore = (minOf(bidDepth, askDepth) / 200.0).coerceIn(0.0, 1.0) * 25.0
        val score = if (eligible) spreadScore + activityScore + volumeScore + depthScore else 0.0
        return MarketAssessment(market, book, recent.size, volume, bidDepth, askDepth, spread, score, eligible, reason, reasons)
    }

    suspend fun scan(key: String, markets: List<Market>, nowMs: Long = System.currentTimeMillis(),
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> }): List<MarketAssessment> {
        val candidates = markets.take(MAX_MARKETS_PER_SCAN)
        val results = mutableListOf<MarketAssessment>()
        candidates.forEachIndexed { index, market ->
            onProgress(index + 1, candidates.size, market.title)
            try {
                val book = PredictApi.book(key, market.id)
                val trades = PredictApi.marketMatches(key, market.id)
                results += assess(market, book, trades, nowMs)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                val empty = Book(market.id, emptyList(), emptyList(), 0L)
                results += assess(market, empty, emptyList(), nowMs).copy(reason = "Ошибка данных: " + (t.message ?: "сеть"))
            }
            delay(220)
        }
        return results.sortedWith(compareByDescending<MarketAssessment> { it.eligible }.thenByDescending { it.score }.thenByDescending { it.recentMatchCount })
    }
}