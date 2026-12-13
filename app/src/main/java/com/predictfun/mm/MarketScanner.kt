package com.predictfun.mm

import kotlinx.coroutines.delay

data class MarketAssessment(
    val market: Market, val book: Book, val recentMatchCount: Int,
    val recentVolumeShares: Double, val bidDepthShares: Double, val askDepthShares: Double,
    val spread: Double, val score: Double, val eligible: Boolean, val reason: String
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
        val reason = when {
            bid == null || ask == null -> "Нет двухстороннего стакана"
            !spread.isFinite() || spread <= 0.0 -> "Некорректный/пересечённый стакан"
            bid.price <= 0.0 || ask.price >= 1.0 -> "Крайняя цена BID/ASK"
            spread < MIN_SPREAD - PRICE_EPSILON -> "Спред ниже минимальных 1.5 п.п."
            spread > MAX_SPREAD + PRICE_EPSILON -> "Спред выше 5%"
            bidDepth < 20.0 || askDepth < 20.0 -> "Мало глубины: нужно ≥20 shares на каждой стороне"
            recent.size < 3 -> "Мало сделок за 30 минут: " + recent.size + "/3"
            volume < 10.0 -> "Малый объём за 30 минут: " + "%.2f".format(java.util.Locale.US, volume) + "/10 shares"
            else -> "Прошёл фильтры активности, спреда и глубины"
        }
        val eligible = reason.startsWith("Прошёл")
        val spreadScore = if (spread.isFinite()) ((spread - MIN_SPREAD) / (MAX_SPREAD - MIN_SPREAD)).coerceIn(0.0, 1.0) * 25.0 else 0.0
        val activityScore = (recent.size.coerceAtMost(10) / 10.0) * 30.0
        val volumeScore = (volume / 100.0).coerceIn(0.0, 1.0) * 20.0
        val depthScore = (minOf(bidDepth, askDepth) / 200.0).coerceIn(0.0, 1.0) * 25.0
        val score = if (eligible) spreadScore + activityScore + volumeScore + depthScore else 0.0
        return MarketAssessment(market, book, recent.size, volume, bidDepth, askDepth, spread, score, eligible, reason)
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
            } catch (t: Throwable) {
                val empty = Book(market.id, emptyList(), emptyList(), 0L)
                results += assess(market, empty, emptyList(), nowMs).copy(reason = "Ошибка данных: " + (t.message ?: "сеть"))
            }
            delay(220)
        }
        return results.sortedWith(compareByDescending<MarketAssessment> { it.eligible }.thenByDescending { it.score }.thenByDescending { it.recentMatchCount })
    }
}