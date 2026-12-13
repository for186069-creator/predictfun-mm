package com.predictfun.mm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class Market(val id: Long, val title: String, val status: String)
data class Level(val price: Double, val shares: Double)
data class SettledOrder(val id: String, val price: Double?, val kind: String, val side: String, val outcome: String)
data class Book(val id: Long, val bids: List<Level>, val asks: List<Level>, val updated: Long, val lastSettled: SettledOrder? = null)
data class MarketTrade(
    val id: String, val marketId: Long, val price: Double?, val shares: Double?,
    val executedAt: String, val takerSide: String, val txHash: String
)

object PredictApi {
    private const val BASE = "https://api.predict.fun/v1"

    suspend fun markets(key: String): List<Market> = withContext(Dispatchers.IO) {
        val data = get(BASE + "/markets?first=50&status=OPEN&includeStats=true", key)
            .optJSONArray("data") ?: JSONArray()
        buildList {
            for (i in 0 until data.length()) {
                val m = data.optJSONObject(i) ?: continue
                add(Market(m.optLong("id"), m.optString("title", m.optString("question")), m.optString("tradingStatus")))
            }
        }
    }

    suspend fun book(key: String, id: Long): Book = withContext(Dispatchers.IO) {
        val d = get(BASE + "/markets/" + id + "/orderbook", key).optJSONObject("data")
            ?: error("В ответе API нет data")
        parseBook(d, id)
    }

    suspend fun marketMatches(key: String, marketId: Long, executedAfter: Long = 0L): List<MarketTrade> =
        withContext(Dispatchers.IO) {
            val url = BASE + "/orders/matches?marketId=" + marketId + "&first=50" +
                if (executedAfter > 0L) "&executedAfter=" + executedAfter else ""
            val rows = get(url, key).optJSONArray("data") ?: JSONArray()
            buildList {
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val id = row.optString("settlementId").ifBlank {
                        row.optString("transactionHash") + ":" + row.optString("executedAt")
                    }
                    val taker = row.optJSONObject("taker")
                    add(MarketTrade(
                        id = id,
                        marketId = row.optJSONObject("market")?.optLong("id", marketId) ?: marketId,
                        price = row.optString("priceExecuted").toDoubleOrNull(),
                        shares = row.optString("amountFilled").toDoubleOrNull()?.div(1e18),
                        executedAt = row.optString("executedAt"),
                        takerSide = taker?.optString("quoteType").orEmpty(),
                        txHash = row.optString("transactionHash")
                    ))
                }
            }
        }

    fun parseBook(d: JSONObject, fallbackId: Long = -1L): Book {
        val settledJson = d.optJSONObject("lastOrderSettled")
        val settled = settledJson?.let {
            SettledOrder(
                id = it.optString("id"),
                price = it.optString("price").toDoubleOrNull(),
                kind = it.optString("kind"),
                side = it.optString("side"),
                outcome = it.optString("outcome")
            )
        }
        return Book(
            d.optLong("marketId", fallbackId),
            levels(d.optJSONArray("bids")),
            levels(d.optJSONArray("asks")),
            d.optLong("updateTimestampMs"),
            settled
        )
    }

    private fun levels(a: JSONArray?): List<Level> {
        if (a == null) return emptyList()
        return buildList {
            for (i in 0 until a.length()) {
                val row = a.optJSONArray(i) ?: continue
                if (row.length() >= 2) {
                    val p = row.optDouble(0, Double.NaN)
                    val s = row.optDouble(1, Double.NaN)
                    if (p.isFinite() && s.isFinite() && p in 0.0..1.0 && s >= 0.0) add(Level(p, s))
                }
            }
        }
    }

    private fun get(url: String, key: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "GET"
        c.connectTimeout = 12000
        c.readTimeout = 12000
        c.setRequestProperty("Accept", "application/json")
        c.setRequestProperty("x-api-key", key.trim())
        try {
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val message = when (code) {
                    401, 403 -> "API key отклонён (HTTP " + code + ")"
                    429 -> "Лимит запросов (HTTP 429), повтори позже"
                    else -> "Ошибка Predict.fun HTTP " + code
                }
                error(message)
            }
            val result = JSONObject(body)
            if (!result.optBoolean("success", false)) error("Predict.fun вернул success=false")
            return result
        } finally {
            c.disconnect()
        }
    }
}
