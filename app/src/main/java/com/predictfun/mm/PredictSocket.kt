package com.predictfun.mm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger

internal fun reconnectDelayMs(failures: Int): Long =
    (1000L shl (failures.coerceIn(1, 6) - 1)).coerceAtMost(30_000L)

object PredictSocket {
    private val mainHandler = Handler(Looper.getMainLooper())
    private fun onMain(action: () -> Unit) { mainHandler.post { action() } }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun stream(
        scope: CoroutineScope,
        apiKey: String,
        marketId: Long,
        onBook: (Book) -> Unit,
        onStatus: (String) -> Unit
    ): Job = scope.launch(Dispatchers.IO) {
        val attempt = AtomicInteger(0)
        val topic = "predictOrderbook/$marketId"
        while (isActive) {
            val ended = CompletableDeferred<Unit>()
            val lastMessageAt = AtomicLong(System.currentTimeMillis())
            val connectionOpenedAt = AtomicLong(0L)
            fun markEnded() {
                val openedAt = connectionOpenedAt.get()
                if (openedAt > 0L && System.currentTimeMillis() - openedAt >= 30_000L) {
                    attempt.set(0)
                }
                ended.complete(Unit)
            }
            onMain { onStatus(if (attempt.get() == 0) "Подключение WebSocket…" else "Переподключение WebSocket (${attempt.get()})…") }
            val request = Request.Builder()
                .url("wss://ws.predict.fun/ws")
                .header("x-api-key", apiKey.trim())
                .build()

            val socket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    lastMessageAt.set(System.currentTimeMillis())
                    connectionOpenedAt.set(System.currentTimeMillis())
                    onMain { onStatus("WebSocket подключён; подписка на стакан…") }
                    webSocket.send(
                        JSONObject()
                            .put("method", "subscribe")
                            .put("requestId", 1)
                            .put("params", org.json.JSONArray().put(topic))
                            .toString()
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    lastMessageAt.set(System.currentTimeMillis())
                    try {
                        val message = JSONObject(text)
                        when {
                            message.optString("topic") == "heartbeat" -> {
                                webSocket.send(
                                    JSONObject()
                                        .put("method", "heartbeat")
                                        .put("data", message.opt("data"))
                                        .toString()
                                )
                            }
                            message.optString("topic") == topic && message.optString("type") == "M" -> {
                                val data = message.optJSONObject("data") ?: return
                                val parsed = PredictApi.parseBook(data, marketId)
                                onMain {
                                    onBook(parsed)
                                    onStatus("WebSocket: стакан обновляется")
                                }
                            }
                            message.optString("type") == "R" && !message.optBoolean("success", true) -> {
                                val error = message.optJSONObject("error")?.optString("message")
                                    ?: "Ошибка подписки"
                                onMain { onStatus("WebSocket: $error") }
                                webSocket.cancel()
                                markEnded()
                            }
                            message.optString("topic") == "system" -> {
                                onMain { onStatus("Сервер сообщает о переподключении") }
                            }
                        }
                    } catch (t: Throwable) {
                        onMain { onStatus("Ошибка разбора WebSocket: ${t.message ?: "unknown"}") }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    onMain { onStatus("WebSocket отключён: ${t.message ?: "сеть недоступна"}") }
                    markEnded()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    onMain { onStatus("WebSocket закрыт ($code): $reason") }
                    markEnded()
                }
            })

            val watchdog = scope.launch(Dispatchers.IO) {
                while (isActive && !ended.isCompleted) {
                    delay(10_000)
                    if (System.currentTimeMillis() - lastMessageAt.get() > 60_000L) {
                        onMain { onStatus("WebSocket отключён: нет heartbeat/данных более 60 секунд") }
                        socket.cancel()
                        ended.complete(Unit)
                        break
                    }
                }
            }
            try {
                ended.await()
            } finally {
                watchdog.cancel()
                socket.cancel()
            }
            if (isActive) {
                val failures = attempt.updateAndGet { (it + 1).coerceAtMost(6) }
                delay(reconnectDelayMs(failures))
            }
        }
    }
}
