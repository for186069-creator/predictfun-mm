package com.predictfun.mm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Persists the last successful market list and latest partial/complete scan on-device. */
object ScanCache {
    private const val PREFS = "predictfun_scan_cache"
    private const val MARKETS = "markets_json"
    private const val RESULTS = "results_json"
    private const val SCAN_TIME = "scan_time_ms"

    fun saveMarkets(context: Context, markets: List<Market>) {
        val array = JSONArray()
        markets.forEach { m ->
            array.put(JSONObject().put("id", m.id).put("title", m.title)
                .put("status", m.status).put("precision", m.decimalPrecision)
                .put("lifecycle", m.lifecycleStatus))
        }
        prefs(context).edit().putString(MARKETS, compress(array.toString())).apply()
    }

    fun loadMarkets(context: Context): List<Market> = runCatching {
        val array = JSONArray(decompress(prefs(context).getString(MARKETS, null)) ?: "[]")
        buildList {
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                add(Market(o.getLong("id"), o.optString("title"), o.optString("status"),
                    o.optInt("precision", 4), o.optString("lifecycle", "OPEN")))
            }
        }
    }.getOrDefault(emptyList())

    fun saveResults(context: Context, results: List<MarketAssessment>) {
        val array = JSONArray()
        results.forEach { r ->
            val bids = JSONArray()
            r.book.bids.sortedByDescending { it.price }.take(3).forEach { bids.put(JSONArray().put(it.price).put(it.shares)) }
            val asks = JSONArray()
            r.book.asks.sortedBy { it.price }.take(3).forEach { asks.put(JSONArray().put(it.price).put(it.shares)) }
            val reasons = JSONArray()
            r.rejectionReasons.forEach { reasons.put(it) }
            val o = JSONObject()
                .put("id", r.market.id).put("title", r.market.title)
                .put("status", r.market.status).put("precision", r.market.decimalPrecision)
                .put("lifecycle", r.market.lifecycleStatus)
                .put("bids", bids).put("asks", asks).put("updated", r.book.updated)
                .put("matches", r.recentMatchCount).put("volume", r.recentVolumeShares)
                .put("bidDepth", r.bidDepthShares).put("askDepth", r.askDepthShares)
                .put("spread", if (r.spread.isFinite()) r.spread else JSONObject.NULL)
                .put("score", r.score).put("eligible", r.eligible).put("reason", r.reason)
                .put("reasons", reasons).put("twoSided", r.hasTwoSidedBook)
                .put("spreadPass", r.spreadInRange).put("depthPass", r.depthPass)
                .put("activityChecked", r.activityChecked).put("bookReceived", r.bookReceived)
            array.put(o)
        }
        prefs(context).edit().putString(RESULTS, compress(array.toString()))
            .putLong(SCAN_TIME, System.currentTimeMillis()).apply()
    }

    fun loadResults(context: Context): List<MarketAssessment> = runCatching {
        val array = JSONArray(decompress(prefs(context).getString(RESULTS, null)) ?: "[]")
        buildList {
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                fun levels(name: String): List<Level> {
                    val a = o.optJSONArray(name) ?: JSONArray()
                    return buildList {
                        for (j in 0 until a.length()) {
                            val pair = a.optJSONArray(j) ?: continue
                            add(Level(pair.optDouble(0), pair.optDouble(1)))
                        }
                    }
                }
                val market = Market(o.getLong("id"), o.optString("title"), o.optString("status"),
                    o.optInt("precision", 4), o.optString("lifecycle", "OPEN"))
                val book = Book(market.id, levels("bids"), levels("asks"), o.optLong("updated"))
                val reasonsJson = o.optJSONArray("reasons") ?: JSONArray()
                val reasons = buildList {
                    for (j in 0 until reasonsJson.length()) add(reasonsJson.optString(j))
                }
                val spread = if (o.isNull("spread")) Double.NaN else o.optDouble("spread")
                add(MarketAssessment(market, book, o.optInt("matches"), o.optDouble("volume"),
                    o.optDouble("bidDepth"), o.optDouble("askDepth"), spread, o.optDouble("score"),
                    o.optBoolean("eligible"), o.optString("reason"), reasons,
                    o.optBoolean("twoSided"), o.optBoolean("spreadPass"), o.optBoolean("depthPass"),
                    o.optBoolean("activityChecked"), o.optBoolean("bookReceived")))
            }
        }
    }.getOrDefault(emptyList())

    fun scanTime(context: Context): Long = prefs(context).getLong(SCAN_TIME, 0L)

    private fun compress(value: String): String {
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write(value.toByteArray(Charsets.UTF_8)) }
        return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    }

    private fun decompress(value: String?): String? {
        if (value.isNullOrBlank()) return null
        return runCatching {
            val bytes = Base64.decode(value, Base64.NO_WRAP)
            GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
