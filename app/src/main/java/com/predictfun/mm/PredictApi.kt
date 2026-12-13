package com.predictfun.mm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

data class Market(val id: Long, val title: String, val status: String, val decimalPrecision: Int = 4)
data class Level(val price: Double, val shares: Double)
data class SettledOrder(val id: String, val price: Double?, val kind: String, val side: String, val outcome: String)
data class Book(val id: Long, val bids: List<Level>, val asks: List<Level>, val updated: Long, val lastSettled: SettledOrder? = null)
data class MatchMakerFill(
    val side: String,
    val price: Double?,
    val shares: Double?,
    val outcomeIndex: Int?,
    val outcomeTokenId: String,
    val signer: String,
    val orderHash: String
)
data class MarketTrade(
    val id: String, val marketId: Long, val price: Double?, val shares: Double?,
    val executedAt: String, val executedAtMs: Long, val takerSide: String, val takerPrice: Double?,
    val takerOutcomeIndex: Int?, val takerTokenId: String,
    val makers: List<MatchMakerFill>, val txHash: String
)

object PredictApi {
    private const val BASE = "https://api.predict.fun/v1"

    suspend fun markets(key: String): List<Market> = withContext(Dispatchers.IO) {
        val data = get(BASE + "/markets?first=100&status=OPEN&includeStats=true", key)
            .optJSONArray("data") ?: JSONArray()
        buildList {
            for (i in 0 until data.length()) {
                val m = data.optJSONObject(i) ?: continue
                add(Market(m.optLong("id"), m.optString("title", m.optString("question")), m.optString("tradingStatus"), m.optInt("decimalPrecision", 4)))
            }
        }
    }

    suspend fun book(key: String, id: Long): Book = withContext(Dispatchers.IO) {
        val d = get(BASE + "/markets/" + id + "/orderbook", key).optJSONObject("data")
            ?: error("В ответе API нет data")
        parseBook(d, id)
    }

    suspend fun marketMatches(key: String, marketId: Long): List<MarketTrade> =
        withContext(Dispatchers.IO) {
            val rows = get(BASE + "/orders/matches?marketId=" + marketId + "&first=150", key)
                .optJSONArray("data") ?: JSONArray()
            buildList {
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val taker = row.optJSONObject("taker")
                    val makersJson = row.optJSONArray("makers") ?: JSONArray()
                    val makers = buildList {
                        for (j in 0 until makersJson.length()) {
                            val maker = makersJson.optJSONObject(j) ?: continue
                            val outcome = maker.optJSONObject("outcome")
                            val makerSide = maker.optString("quoteType")
                            val makerPriceWei = maker.optString("price")
                            val makerAmountWei = maker.optString("amount")
                            add(MatchMakerFill(
                                side = makerSide,
                                price = makerPriceWei.toDoubleOrNull()?.div(1e18),
                                shares = makerAmountToShares(makerSide, makerAmountWei, makerPriceWei),
                                outcomeIndex = outcome?.optInt("indexSet"),
                                outcomeTokenId = outcome?.optString("onChainId").orEmpty(),
                                signer = maker.optString("signer"),
                                orderHash = maker.optString("hash")
                            ))
                        }
                    }
                    val takerOutcome = taker?.optJSONObject("outcome")
                    val id = row.optString("settlementId").ifBlank {
                        row.optString("transactionHash") + ":" + row.optString("executedAt")
                    }
                    add(MarketTrade(
                        id = id,
                        marketId = row.optJSONObject("market")?.optLong("id", marketId) ?: marketId,
                        price = row.optString("priceExecuted").toDoubleOrNull()?.div(1e18),
                        shares = row.optString("amountFilled").toDoubleOrNull()?.div(1e18),
                        executedAt = row.optString("executedAt"),
                        executedAtMs = runCatching { Instant.parse(row.optString("executedAt")).toEpochMilli() }.getOrDefault(0L),
                        takerSide = taker?.optString("quoteType").orEmpty(),
                        takerPrice = taker?.optString("price")?.toDoubleOrNull()?.div(1e18),
                        takerOutcomeIndex = takerOutcome?.optInt("indexSet"),
                        takerTokenId = takerOutcome?.optString("onChainId").orEmpty(),
                        makers = makers,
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


/**
 * Predict signed makerAmount is USDT for a BUY/Bid and shares for a SELL/Ask.
 * Match amountFilled is separately expressed in shares. Normalize maker size to shares.
 */
internal fun makerAmountToShares(quoteType: String, amountWei: String, priceWei: String): Double? {
    val amount = amountWei.toDoubleOrNull()?.div(1e18) ?: return null
    val price = priceWei.toDoubleOrNull()?.div(1e18) ?: return null
    if (!amount.isFinite() || amount <= 0.0 || !price.isFinite() || price <= 0.0) return null
    val shares = when {
        quoteType.equals("Bid", ignoreCase = true) -> amount / price
        quoteType.equals("Ask", ignoreCase = true) -> amount
        else -> null
    }
    return shares?.takeIf { it.isFinite() && it > 0.0 }
}
