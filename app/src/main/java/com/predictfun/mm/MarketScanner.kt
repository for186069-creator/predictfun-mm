package com.predictfun.mm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

data class MarketAssessment(
    val market: Market, val book: Book, val recentMatchCount: Int,
    val recentVolumeShares: Double, val bidDepthShares: Double, val askDepthShares: Double,
    val spread: Double, val score: Double, val eligible: Boolean, val reason: String,
    val rejectionReasons: List<String> = emptyList(),
    val hasTwoSidedBook: Boolean = false,
    val spreadInRange: Boolean = false,
    val depthPass: Boolean = false,
    val activityChecked: Boolean = false,
    val bookReceived: Boolean = false
)

object MarketScanner {
    const val WINDOW_MS = 30L * 60L * 1000L
    const val MIN_SPREAD = 0.015
    const val MAX_SPREAD = 0.05
    private const val MIN_DEPTH = 20.0
    private const val PRICE_EPSILON = 1e-9

    private fun staticAssessment(market: Market, book: Book, received: Boolean): MarketAssessment {
        val bid = book.bids.maxByOrNull { it.price }
        val ask = book.asks.minByOrNull { it.price }
        val twoSided = bid != null && ask != null
        val spread = if (twoSided) ask!!.price - bid!!.price else Double.NaN
        val bidDepth = book.bids.sortedByDescending { it.price }.take(3).sumOf { it.shares }
        val askDepth = book.asks.sortedBy { it.price }.take(3).sumOf { it.shares }
        val spreadPass = twoSided && spread.isFinite() && spread >= MIN_SPREAD - PRICE_EPSILON &&
            spread <= MAX_SPREAD + PRICE_EPSILON && bid!!.price > 0.0 && ask!!.price < 1.0 && bid!!.price < ask!!.price
        val depthPass = bidDepth >= MIN_DEPTH && askDepth >= MIN_DEPTH
        return MarketAssessment(
            market = market, book = book, recentMatchCount = 0, recentVolumeShares = 0.0,
            bidDepthShares = bidDepth, askDepthShares = askDepth, spread = spread,
            score = 0.0, eligible = false, reason = "Ожидается проверка активности",
            hasTwoSidedBook = twoSided, spreadInRange = spreadPass, depthPass = depthPass,
            activityChecked = false, bookReceived = received
        )
    }

    fun assess(market: Market, book: Book, trades: List<MarketTrade>, nowMs: Long): MarketAssessment =
        assess(market, book, trades, nowMs, true)

    private fun assess(market: Market, book: Book, trades: List<MarketTrade>, nowMs: Long, received: Boolean): MarketAssessment {
        val base = staticAssessment(market, book, received)
        val recent = trades.filter { it.executedAtMs > 0L && it.executedAtMs <= nowMs && nowMs - it.executedAtMs <= WINDOW_MS }
        val volume = recent.sumOf { it.shares?.takeIf { s -> s.isFinite() && s > 0.0 } ?: 0.0 }
        val reasons = buildList {
            if (market.status != "OPEN") add("Торговый статус не OPEN: ${market.status}")
            if (!base.hasTwoSidedBook) add("Нет двухстороннего стакана")
            if (base.hasTwoSidedBook && (!base.spread.isFinite() || base.spread <= 0.0 || !base.spreadInRange)) {
                if (base.spread.isFinite() && base.spread < MIN_SPREAD - PRICE_EPSILON) add("Спред ниже минимальных 1.5 п.п.")
                else if (base.spread.isFinite() && base.spread > MAX_SPREAD + PRICE_EPSILON) add("Спред выше 5 п.п.")
                else add("Некорректный/пересечённый стакан или крайняя цена")
            }
            if (base.bidDepthShares < MIN_DEPTH) add("Мало глубины BID: %.3f/20 shares".format(java.util.Locale.US, base.bidDepthShares))
            if (base.askDepthShares < MIN_DEPTH) add("Мало глубины ASK: %.3f/20 shares".format(java.util.Locale.US, base.askDepthShares))
            if (recent.size < 3) add("Мало сделок за 30 минут: ${recent.size}/3")
            if (volume < 10.0) add("Малый объём за 30 минут: " + "%.2f".format(java.util.Locale.US, volume) + "/10 shares")
        }
        val eligible = reasons.isEmpty()
        val spreadScore = if (base.spread.isFinite()) ((base.spread - MIN_SPREAD) / (MAX_SPREAD - MIN_SPREAD)).coerceIn(0.0, 1.0) * 25.0 else 0.0
        val activityScore = (recent.size.coerceAtMost(10) / 10.0) * 30.0
        val volumeScore = (volume / 100.0).coerceIn(0.0, 1.0) * 20.0
        val depthScore = (minOf(base.bidDepthShares, base.askDepthShares) / 200.0).coerceIn(0.0, 1.0) * 25.0
        val score = if (eligible) spreadScore + activityScore + volumeScore + depthScore else 0.0
        return base.copy(
            recentMatchCount = recent.size, recentVolumeShares = volume, score = score,
            eligible = eligible, reason = if (eligible) "Прошёл все фильтры" else reasons.joinToString(" · "),
            rejectionReasons = reasons, activityChecked = true
        )
    }

    suspend fun scan(
        key: String,
        markets: List<Market>,
        nowMs: Long = System.currentTimeMillis(),
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
        onPartial: (List<MarketAssessment>) -> Unit = {}
    ): List<MarketAssessment> {
        val uniqueMarkets = markets.distinctBy { it.id }
        val books = linkedMapOf<Long, Book>()
        val batches = uniqueMarkets.chunked(100)
        batches.forEachIndexed { index, batch ->
            onProgress(index, batches.size, "Загружаю стаканы: пакет ${index + 1}/${batches.size}")
            var attempt = 0
            while (true) {
                try {
                    books.putAll(PredictApi.books(key, batch.map { it.id }))
                    break
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    attempt++
                    if (attempt >= 5) throw t
                    val waitMs = if (t.message.orEmpty().contains("HTTP 429")) 3000L * attempt else 1000L * attempt
                    onProgress(index, batches.size, "Ошибка пакета стаканов; повтор через ${waitMs / 1000}с (${attempt}/4)")
                    delay(waitMs)
                }
            }
            delay(120)
        }

        val preliminary = uniqueMarkets.map { market ->
            staticAssessment(
                market,
                books[market.id] ?: Book(market.id, emptyList(), emptyList(), 0L),
                books.containsKey(market.id)
            )
        }
        val candidates = preliminary.filter {
            it.market.status == "OPEN" && it.hasTwoSidedBook && it.spreadInRange && it.depthPass
        }
        val candidateIds = candidates.map { it.market.id }.toSet()
        val results = preliminary.map { item ->
            if (item.market.id !in candidateIds)
                assess(item.market, item.book, emptyList(), nowMs, item.bookReceived)
            else item
        }.toMutableList()
        onPartial(results.sortedWith(compareByDescending<MarketAssessment> { it.eligible }.thenByDescending { it.score }))
        var checkedCandidates = 0
        candidates.forEach { item ->
            var attempt = 0
            while (true) {
                try {
                    val trades = PredictApi.marketMatches(key, item.market.id, nowMs - WINDOW_MS)
                    val assessed = assess(item.market, item.book, trades, nowMs, item.bookReceived)
                    val position = results.indexOfFirst { it.market.id == item.market.id }
                    if (position >= 0) results[position] = assessed
                    checkedCandidates++
                    onProgress(checkedCandidates, candidates.size, "Проверено кандидатов: $checkedCandidates/${candidates.size} · ${item.market.title}")
                    if (checkedCandidates % 10 == 0 || checkedCandidates == candidates.size) {
                        onPartial(results.sortedWith(compareByDescending<MarketAssessment> { it.eligible }
                            .thenByDescending { it.score }.thenByDescending { it.recentMatchCount }))
                    }
                    break
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    attempt++
                    if (attempt >= 5) throw t
                    val waitMs = if (t.message.orEmpty().contains("HTTP 429")) 3000L * attempt else 1000L * attempt
                    onProgress(checkedCandidates, candidates.size, "Повтор запроса сделок через ${waitMs / 1000}с · ${item.market.title}")
                    delay(waitMs)
                }
            }
            delay(300)
        }
        val sorted = results.sortedWith(compareByDescending<MarketAssessment> { it.eligible }
            .thenByDescending { it.score }.thenByDescending { it.recentMatchCount })
        onPartial(sorted)
        onProgress(candidates.size, candidates.size, "Полный скан завершён")
        return sorted
    }
}
