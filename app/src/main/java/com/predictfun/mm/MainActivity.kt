package com.predictfun.mm

import android.os.Bundle
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { MainScreen() } }
    }
}

private fun matchAgeLabel(timestampMs: Long): String {
    if (timestampMs <= 0L) return "нет данных"
    val ageMinutes = ((System.currentTimeMillis() - timestampMs).coerceAtLeast(0L)) / 60_000L
    return when {
        ageMinutes < 60L -> "$ageMinutes мин"
        ageMinutes < 24L * 60L -> "${ageMinutes / 60L} ч ${ageMinutes % 60L} мин"
        else -> "${ageMinutes / (24L * 60L)} дн ${ageMinutes % (24L * 60L) / 60L} ч"
    }
}

@Composable
private fun MainScreen() {
    val context = androidx.compose.ui.platform.LocalContext.current
    var key by remember { mutableStateOf("") }
    var markets by remember { mutableStateOf(ScanCache.loadMarkets(context)) }
    var scanResults by remember { mutableStateOf(ScanCache.loadResults(context)) }
    var selected by remember { mutableStateOf<Market?>(null) }
    var book by remember { mutableStateOf<Book?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf(if (scanResults.isNotEmpty()) "Не подключено · показан сохранённый скан" else "Не подключено") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var quoteSizeText by remember { mutableStateOf("5") }
    var maxInventoryText by remember { mutableStateOf("25") }
    var initialInventoryText by remember { mutableStateOf("5") }
    val paper = remember { PaperEngine() }
    var paperState by remember { mutableStateOf(paper.snapshot()) }
    var socketJob by remember { mutableStateOf<Job?>(null) }
    var wsStatus by remember { mutableStateOf("Рынок не выбран — WebSocket запустится после открытия рынка") }
    var lastSettledLabel by remember { mutableStateOf("Нет данных о последнем settlement") }
    var lastSettledId by remember { mutableStateOf("") }
    var marketTrades by remember { mutableStateOf(emptyList<MarketTrade>()) }
    var matchStatus by remember { mutableStateOf("Лента сделок ещё не загружена") }
    var knownMatchIds by remember { mutableStateOf(emptySet<String>()) }
    var matchHistoryInitialized by remember { mutableStateOf(false) }
    var newMatchesSinceOpen by remember { mutableIntStateOf(0) }
    var latestMatchTimeMs by remember { mutableLongStateOf(0L) }
    var matchJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    fun quoteSize() = quoteSizeText.toDoubleOrNull()
    fun maxInventory() = maxInventoryText.toDoubleOrNull()
    fun initialInventory() = initialInventoryText.toDoubleOrNull()

    fun loadMarkets() {
        if (key.isBlank()) { errorText = "Нужен API key Predict.fun"; return }
        scope.launch {
            busy = true
            errorText = null
            try {
                val loaded = PredictApi.markets(key)
                if (loaded.isEmpty()) error("API вернул 0 рынков; сохранённый список не заменён")
                markets = loaded
                ScanCache.saveMarkets(context, loaded)
                status = "Открытых рынков загружено: " + markets.size
            } catch (t: Throwable) {
                errorText = t.message ?: "Ошибка сети"
                status = "Ошибка"
            } finally { busy = false }
        }
    }

    fun loadBook(m: Market) {
        if (key.isBlank()) { errorText = "Сначала введи API key."; return }
        selected = m
        socketJob?.cancel()
        socketJob = null
        matchJob?.cancel()
        matchJob = null
        marketTrades = emptyList()
        knownMatchIds = emptySet()
        matchHistoryInitialized = false
        newMatchesSinceOpen = 0
        latestMatchTimeMs = 0L
        matchStatus = "Загружаю публичные сделки…"
        wsStatus = "Подключение…"
        scope.launch {
            busy = true
            errorText = null
            try {
                val fresh = PredictApi.book(key, m.id)
                book = fresh
                if (paperState.running) {
                    paperState = paper.onBook(fresh, quoteSize() ?: 5.0, 0.0, m.decimalPrecision)
                }
                fresh.lastSettled?.let { settled ->
                    lastSettledId = settled.id
                    lastSettledLabel = "${settled.id} · ${settled.side} ${settled.outcome} @ ${settled.price ?: "—"} · ${settled.kind}"
                }
                status = "REST стакан загружен"
                matchJob = scope.launch {
                    matchStatus = "Получаю публичные сделки рынка…"
                    while (selected?.id == m.id) {
                        try {
                            val freshTrades = PredictApi.marketMatches(key, m.id)
                            val firstPoll = !matchHistoryInitialized
                            val newlySeen = freshTrades.filter { it.id.isNotBlank() && it.id !in knownMatchIds }
                            if (!firstPoll) newMatchesSinceOpen += newlySeen.size
                            matchHistoryInitialized = true
                            if (freshTrades.isNotEmpty()) {
                                knownMatchIds = (knownMatchIds + freshTrades.map { it.id }).toList().takeLast(500).toSet()
                                latestMatchTimeMs = maxOf(latestMatchTimeMs, freshTrades.maxOfOrNull { it.executedAtMs } ?: 0L)
                                marketTrades = (freshTrades + marketTrades).distinctBy { it.id }.take(30)
                                if (paperState.running) paperState = paper.onMarketTrades(freshTrades)
                                matchStatus = "Исторических событий: " + marketTrades.size + " · новых с открытия: " + newMatchesSinceOpen
                            } else if (marketTrades.isEmpty()) matchStatus = "API не вернул match-событий"
                            else matchStatus = "Новых событий нет · всего в истории: " + marketTrades.size
                        } catch (t: Throwable) { matchStatus = "Ошибка ленты сделок: " + (t.message ?: "сеть") }
                        delay(8000)
                    }
                }
                socketJob = PredictSocket.stream(
                    scope, key, m.id,
                    onBook = { liveBook ->
                        book = liveBook
                        if (paperState.running) {
                            paperState = paper.onBook(liveBook, quoteSize() ?: 5.0, 0.0, selected?.decimalPrecision ?: 4)
                        }
                        liveBook.lastSettled?.let { settled ->
                            if (settled.id.isNotBlank() && settled.id != lastSettledId) {
                                lastSettledId = settled.id
                                lastSettledLabel = "${settled.id} · ${settled.side} ${settled.outcome} @ ${settled.price ?: "—"} · ${settled.kind}"
                            }
                        }
                    },
                    onStatus = {
                        wsStatus = it
                        if (paperState.running && it != "WebSocket: стакан обновляется") {
                            paperState = paper.stop()
                        }
                    }
                )
            } catch (t: Throwable) {
                errorText = t.message ?: "Ошибка загрузки стакана"
                status = "Ошибка"
                wsStatus = "Поток не запущен"
            } finally { busy = false }
        }
    }

    fun scanTwoSidedMarket() {
        if (key.isBlank()) { errorText = "Нужен API key Predict.fun"; return }
        if (markets.isEmpty()) { errorText = "Сначала загрузи рынки."; return }
        scope.launch {
            busy = true
            errorText = null
            status = "Ищу рынок с BID и ASK…"
            var found: Market? = null
            var checked = 0
            try {
                for (m in markets) {
                    checked++
                    status = "Проверяю стакан $checked из ${markets.size}: ${m.title.take(42)}"
                    try {
                        val candidate = PredictApi.book(key, m.id)
                        if (candidate.bids.isNotEmpty() && candidate.asks.isNotEmpty()) {
                            found = m
                            break
                        }
                    } catch (t: Throwable) {
                        val message = t.message.orEmpty()
                        if (message.contains("HTTP 429")) throw t
                    }
                    delay(180)
                }
                busy = false
                if (found != null) {
                    status = "Найден двухсторонний стакан: ${found!!.title}"
                    loadBook(found!!)
                } else {
                    status = "Проверено рынков: $checked. Двухсторонний стакан не найден."
                    errorText = "В загруженном списке не найден рынок с обеими сторонами BID и ASK."
                }
            } catch (t: Throwable) {
                busy = false
                errorText = t.message ?: "Ошибка поиска двухстороннего стакана"
                status = "Поиск остановлен после проверки $checked рынков"
            }
        }
    }

    fun scanQualityMarkets() {
        if (key.isBlank()) { errorText = "Нужен API key Predict.fun"; return }
        if (markets.isEmpty()) { errorText = "Сначала загрузи рынки."; return }
        scope.launch {
            busy = true
            errorText = null
            status = "Сканирую все открытые рынки… Старые результаты сохранены"
            try {
                scanResults = MarketScanner.scan(
                    key, markets,
                    onProgress = { current, total, title ->
                        status = title + " · кандидаты " + current + "/" + total
                    },
                    onPartial = { partial ->
                        scanResults = partial
                        ScanCache.saveResults(context, partial)
                    }
                )
                ScanCache.saveResults(context, scanResults)
                val eligible = scanResults.count { it.eligible }
                status = "Полный скан: " + scanResults.size + " рынков · подходят: " + eligible
                if (eligible == 0) errorText = "Подходящих рынков не найдено. Не ослабляй фильтры только ради запуска."
            } catch (t: Throwable) {
                errorText = t.message ?: "Ошибка сканирования"
                status = "Сканирование прервано · показаны сохранённые результаты"
            } finally { busy = false }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("PredictFun MM", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("Публичные данные Predict.fun · BNB Mainnet")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Card(Modifier.weight(1f)) { Column(Modifier.padding(12.dp)) { Text("РЕЖИМ"); Text("PAPER", fontWeight = FontWeight.Bold) } }
            Card(Modifier.weight(1f)) { Column(Modifier.padding(12.dp)) { Text("РЕАЛЬНАЯ ТОРГОВЛЯ"); Text("LIVE: OFF", fontWeight = FontWeight.Bold) } }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Подключение", fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    key, { key = it }, label = { Text("Predict.fun API key") },
                    visualTransformation = PasswordVisualTransformation(), singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Ключ остаётся только в памяти приложения. Seed-фразу и приватный ключ сюда не вводить.")
                Button(onClick = { loadMarkets() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(if (busy) "Загрузка…" else "Загрузить рынки")
                }
                Text("Статус: " + status)
                errorText?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }

        Text("Открытые рынки (" + markets.size + ")", fontWeight = FontWeight.Bold)
        OutlinedButton(
            onClick = { scanQualityMarkets() },
            enabled = !busy && markets.isNotEmpty(),
            modifier = Modifier.fillMaxWidth()
        ) { Text(if (busy) "Сканирование…" else "Найти активные рынки (30 минут)") }
        if (scanResults.isNotEmpty()) {
            Text("Последние результаты сканера · сохранены на телефоне" +
                (if (ScanCache.scanTime(context) > 0L) " · " + SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(ScanCache.scanTime(context))) else ""),
                fontWeight = FontWeight.Bold)
            Text("Стакан получен: " + scanResults.count { it.bookReceived } + " · две стороны: " + scanResults.count { it.hasTwoSidedBook } + " · спред 1.5–5 п.п.: " + scanResults.count { it.spreadInRange } + " · глубина top-3 ≥20 с обеих сторон: " + scanResults.count { it.depthPass } + " · проверена активность: " + scanResults.count { it.activityChecked } + " · прошли все фильтры: " + scanResults.count { it.eligible }, style = MaterialTheme.typography.bodySmall)
            scanResults.take(30).forEach { result ->
                Card(
                    Modifier.fillMaxWidth().clickable(enabled = !busy) { loadBook(result.market) }
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(result.market.title, fontWeight = FontWeight.Medium)
                        Text(if (result.eligible) "ПОДХОДИТ · балл %.1f/100".format(Locale.US, result.score) else "НЕ ДОПУЩЕН")
                        Text("Сделок 30м: ${result.recentMatchCount} · объём: %.2f shares".format(Locale.US, result.recentVolumeShares))
                        Text("Глубина top-3: BID %.1f / ASK %.1f shares".format(Locale.US, result.bidDepthShares, result.askDepthShares))
                        Text("Спред: " + (if (result.spread.isFinite()) "%.2f%%".format(Locale.US, result.spread * 100.0) else "—"))
                        Text(if (result.eligible) result.reason else result.rejectionReasons.joinToString("\n• ", prefix = "• "), style = MaterialTheme.typography.bodySmall)
                        Text(if (result.eligible) "Нажми, чтобы открыть рынок" else "Открыть для диагностики — фильтры не пройдены", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        Text("Список рынков: показаны первые 30 из " + markets.size + "; полный список участвовал в сканировании.", style = MaterialTheme.typography.bodySmall)
        markets.take(30).forEach { m ->
            Card(Modifier.fillMaxWidth().clickable { loadBook(m) }) {
                Column(Modifier.padding(12.dp)) {
                    Text(m.title, fontWeight = FontWeight.Medium)
                    Text("ID " + m.id + " · trading: " + m.status + " · lifecycle: " + m.lifecycleStatus)
                    Text("Нажми, чтобы открыть стакан", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("Стакан", fontWeight = FontWeight.Bold)
                Text(selected?.title ?: "Рынок не выбран")
                Text("Live feed: " + wsStatus, style = MaterialTheme.typography.bodySmall)
                Text("Последний settlement из стакана: " + lastSettledLabel, style = MaterialTheme.typography.bodySmall)
                if (socketJob != null) {
                    TextButton(onClick = {
                        socketJob?.cancel()
                        socketJob = null
                        wsStatus = "WebSocket отключён вручную"
                    }) { Text("Отключить live feed") }
                }
                val b = book
                if (b == null) {
                    Text("Выбери рынок из списка.")
                } else {
                    Text("Market ID: " + b.id)
                    Text("Обновление: " + if (b.updated > 0) SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date(b.updated)) else "—")
                    val bid = b.bids.maxByOrNull { it.price }
                    val ask = b.asks.minByOrNull { it.price }
                    Text("Best bid YES: " + (bid?.let { "%.4f · %.2f shares".format(Locale.US, it.price, it.shares) } ?: "нет"))
                    Text("Best ask YES: " + (ask?.let { "%.4f · %.2f shares".format(Locale.US, it.price, it.shares) } ?: "нет"))
                    if (bid != null && ask != null) Text("Спред: %.4f п.п.".format(Locale.US, (ask.price - bid.price) * 100))
                    Text("BIDS", fontWeight = FontWeight.SemiBold)
                    b.bids.sortedByDescending { it.price }.take(8).forEach { Text("%.4f · %.2f".format(Locale.US, it.price, it.shares)) }
                    Text("ASKS", fontWeight = FontWeight.SemiBold)
                    b.asks.sortedBy { it.price }.take(8).forEach { Text("%.4f · %.2f".format(Locale.US, it.price, it.shares)) }
                    TextButton(onClick = { selected?.let { loadBook(it) } }, enabled = !busy) { Text("Обновить стакан") }
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("Публичная лента сделок", fontWeight = FontWeight.Bold)
                Text(matchStatus, style = MaterialTheme.typography.bodySmall)
                Text("Последняя сделка API: " + if (latestMatchTimeMs > 0L) SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date(latestMatchTimeMs)) else "нет данных", style = MaterialTheme.typography.bodySmall)
                Text("Возраст последней сделки: " + matchAgeLabel(latestMatchTimeMs), style = MaterialTheme.typography.bodySmall)
                Text("Новых match-событий после открытия рынка: " + newMatchesSinceOpen, style = MaterialTheme.typography.bodySmall)
                if (marketTrades.isEmpty()) {
                    Text("Нет подтверждённых сделок в полученных данных.")
                } else {
                    marketTrades.take(8).forEach { trade ->
                        Text((trade.takerSide.ifBlank { "сторона неизвестна" }) + " · " +
                            (trade.price?.let { "%.4f".format(Locale.US, it) } ?: "цена —") + " · " +
                            (trade.shares?.let { "%.3f shares".format(Locale.US, it) } ?: "объём —"),
                            style = MaterialTheme.typography.bodySmall)
                        Text("Taker: " + trade.takerSide.ifBlank { "?" } + " · makers: " + trade.makers.size, style = MaterialTheme.typography.bodySmall)
                        trade.makers.take(3).forEach { maker ->
                            Text("Maker " + maker.side + " @ " + (maker.price?.let { "%.4f".format(Locale.US, it) } ?: "—") + " · " +
                                (maker.shares?.let { "%.3f".format(Locale.US, it) } ?: "—") + " shares", style = MaterialTheme.typography.bodySmall)
                        }
                        Text(trade.executedAt + " · " + trade.txHash.take(14), style = MaterialTheme.typography.bodySmall)
                    }
                }
                Text("Это публичные match-события рынка, не исполнения наших виртуальных заявок.", style = MaterialTheme.typography.bodySmall)
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("PAPER-движок", fontWeight = FontWeight.Bold)
                Text("Только виртуальные заявки. Реальные ордера не отправляются.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        quoteSizeText, { quoteSizeText = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("Размер заявки, shares") }, singleLine = true, enabled = !paperState.running, modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        maxInventoryText, { maxInventoryText = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("Лимит позиции, shares") }, singleLine = true, enabled = !paperState.running, modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    initialInventoryText, { initialInventoryText = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("Стартовый виртуальный инвентарь, shares") }, singleLine = true,
                    enabled = !paperState.running, modifier = Modifier.fillMaxWidth()
                )
                Text("Инвентарный маркетмейкинг: обе стороны работают с запуска при наличии стартового инвентаря. При росте позиции BUY отходит от рынка, SELL приближается; на лимите BUY отключается. Обычного стоп-лосса нет. Стартовый инвентарь виртуальный, не проверка баланса кошелька.")
                Text("Старт доступен только после подтверждения живого обновления WebSocket.", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val current = book
                            val size = quoteSize()
                            val maxPosition = maxInventory()
                            val initialPosition = initialInventory()
                            if (current == null) errorText = "Сначала загрузи стакан."
                            else if (size == null || size <= 0.0 || maxPosition == null || maxPosition < size ||
                                initialPosition == null || initialPosition < 0.0 || initialPosition > maxPosition) errorText = "Проверь размер заявки, стартовый инвентарь и лимит позиции."
                            else try {
                                paperState = paper.start(current, size, 0.0, maxPosition, selected?.decimalPrecision ?: 4, initialPosition)
                                errorText = null
                            } catch (t: Throwable) { errorText = t.message }
                        },
                        enabled = !paperState.running && !busy && wsStatus == "WebSocket: стакан обновляется",
                        modifier = Modifier.weight(1f)
                    ) { Text("Старт PAPER") }
                    OutlinedButton(
                        onClick = { paperState = paper.stop() },
                        enabled = paperState.running,
                        modifier = Modifier.weight(1f)
                    ) { Text("Стоп") }
                }
                OutlinedButton(onClick = { paperState = paper.reset() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Сбросить PAPER")
                }
                OutlinedButton(
                    onClick = {
                        val report = buildString {
                            appendLine("PREDICTFUN MM — ОТЧЁТ")
                            appendLine("Время: " + SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date()))
                            appendLine("Рынок: " + (selected?.title ?: "не выбран"))
                            appendLine("Market ID: " + (selected?.id ?: "—"))
                            appendLine("Последняя сделка API: " + if (latestMatchTimeMs > 0L) SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date(latestMatchTimeMs)) else "нет данных")
                            appendLine("Возраст последней сделки: " + matchAgeLabel(latestMatchTimeMs))
                            appendLine("Статус: " + status)
                            appendLine("")
                            appendLine("=== ОТЧЁТ СКАНЕРА (сохранённые результаты могут быть частичными) ===")
                            appendLine("Открытых рынков загружено по cursor-пагинации: " + markets.size)
                            appendLine("Рынков в последнем сохранённом снимке сканирования: " + scanResults.size)
                            appendLine("Стакан получен: " + scanResults.count { it.bookReceived })
                            appendLine("Двухсторонний стакан: " + scanResults.count { it.hasTwoSidedBook })
                            appendLine("Спред 1.5–5 п.п.: " + scanResults.count { it.spreadInRange })
                            appendLine("Глубина top-3 >=20 shares с обеих сторон: " + scanResults.count { it.depthPass })
                            appendLine("Проверена активность за 30 минут: " + scanResults.count { it.activityChecked })
                            appendLine("Торговый статус OPEN: " + scanResults.count { it.market.status == "OPEN" })
                            appendLine("Прошли все фильтры: " + scanResults.count { it.eligible })
                            appendLine("Рынки загружаются до cursor=null; статус фильтра списка: lifecycle OPEN.")
                            appendLine("Порог сканера: спред 1.5–5.0 п.п., минимум 3 match-события за 30 минут, объём >= 10 shares, глубина top-3 >= 20 shares с каждой стороны.")
                            if (scanResults.isEmpty()) appendLine("Результатов сканера пока нет.")
                            scanResults.forEachIndexed { index, r ->
                                appendLine("")
                                appendLine("#${index + 1} ${r.market.title}")
                                appendLine("Market ID: ${r.market.id} | eligible: ${r.eligible} | score: ${"%.1f".format(Locale.US, r.score)}")
                                appendLine("Match за 30м: ${r.recentMatchCount} | объём: ${"%.3f".format(Locale.US, r.recentVolumeShares)} shares")
                                appendLine("Глубина top-3: BID ${"%.3f".format(Locale.US, r.bidDepthShares)} / ASK ${"%.3f".format(Locale.US, r.askDepthShares)} shares")
                                appendLine("Спред: " + (if (r.spread.isFinite()) "${"%.4f".format(Locale.US, r.spread * 100.0)}%" else "нет данных"))
                                appendLine("Причины отказа: " + if (r.rejectionReasons.isEmpty()) "нет" else r.rejectionReasons.joinToString(" | "))
                            }
                            appendLine("")
                            appendLine("=== ТОРГОВЫЙ ЭКРАН ===")
                            appendLine("WebSocket: " + wsStatus)
                            appendLine("Лента сделок: " + matchStatus)
                            appendLine("Последняя сделка API: " + if (latestMatchTimeMs > 0L) SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date(latestMatchTimeMs)) else "нет данных")
                            appendLine("Новых match-событий после открытия: " + newMatchesSinceOpen)
                            appendLine("Best BID: " + (book?.bids?.maxByOrNull { it.price }?.let { "%.4f / %.3f shares".format(Locale.US, it.price, it.shares) } ?: "нет"))
                            appendLine("Best ASK: " + (book?.asks?.minByOrNull { it.price }?.let { "%.4f / %.3f shares".format(Locale.US, it.price, it.shares) } ?: "нет"))
                            appendLine("PAPER: " + paperState.note)
                            appendLine("Виртуальный BID: " + (paperState.bidQuote?.let { "%.4f".format(Locale.US, it) } ?: "—"))
                            appendLine("Виртуальный ASK: " + (paperState.askQuote?.let { "%.4f".format(Locale.US, it) } ?: "—"))
                            appendLine("Очередь BUY: %.3f".format(Locale.US, paperState.bidQueueAhead))
                            appendLine("Очередь SELL: %.3f".format(Locale.US, paperState.askQueueAhead))
                            appendLine("Стартовый виртуальный инвентарь: %.4f shares".format(Locale.US, paperState.startingInventoryShares))
                            appendLine("Позиция: %.4f / лимит %.4f shares".format(Locale.US, paperState.inventory, paperState.maxInventoryShares))
                            appendLine("Управление риском: динамический skew котировок и жёсткий лимит инвентаря; обычного стоп-лосса нет.")
                            appendLine("Виртуальный cash: %.4f USDT".format(Locale.US, paperState.cash))
                            appendLine("Комиссии: %.6f USDT".format(Locale.US, paperState.feesPaid))
                            appendLine("Realized P&L: %.6f USDT".format(Locale.US, paperState.realizedPnl))
                            appendLine("Equity P&L: " + (paperState.equityPnl?.let { "%.6f USDT".format(Locale.US, it) } ?: "—"))
                            appendLine("Виртуальных исполнений: " + paperState.fills.size)
                            appendLine("Последние сделки API:")
                            marketTrades.take(10).forEach { t ->
                                appendLine("${t.executedAt} | ${t.takerSide} | price=${t.price} | shares=${t.shares} | makers=${t.makers.size} | tx=${t.txHash}")
                                t.makers.take(3).forEach { m -> appendLine("  maker ${m.side} @ ${m.price} / ${m.shares}") }
                            }
                            appendLine("Примечание: PAPER fills — оценка по trade-through; совпадения точно по цене игнорируются из-за неизвестной очереди. LIVE выключен.")
                        }
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("PredictFun MM report", report))
                        Toast.makeText(context, "Отчёт скопирован. Вставь его сюда в чат.", Toast.LENGTH_LONG).show()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Скопировать отчёт для ChatGPT") }
                Text("Статус: " + paperState.note)
                Text("Виртуальные котировки: bid " + (paperState.bidQuote?.let { "%.4f".format(Locale.US, it) } ?: "—") +
                    " / ask " + (paperState.askQuote?.let { "%.4f".format(Locale.US, it) } ?: "—"))
                Text("Очередь перед BUY: %.3f shares".format(Locale.US, paperState.bidQueueAhead))
                Text("Очередь перед SELL: %.3f shares".format(Locale.US, paperState.askQueueAhead))

                Text("Стартовый виртуальный инвентарь: %.3f shares · текущая позиция: %.3f shares".format(Locale.US, paperState.startingInventoryShares, paperState.inventory))
                Text("Виртуальный cash: %.4f USDT".format(Locale.US, paperState.cash))
                Text("Комиссии: %.6f USDT".format(Locale.US, paperState.feesPaid))
                Text("Лимит позиции: %.2f shares · управление через инвентарный сдвиг котировок".format(Locale.US, paperState.maxInventoryShares))
                Text("Реализованный P&L после комиссий: %.6f USDT".format(Locale.US, paperState.realizedPnl))
                Text("Mark: " + (paperState.markPrice?.let { "%.4f".format(Locale.US, it) } ?: "—"))
                Text("Общий P&L по mark (после комиссий): " +
                    (paperState.equityPnl?.let { "%.6f USDT".format(Locale.US, it) } ?: "—"),
                    fontWeight = FontWeight.Bold)
                Text("Последние виртуальные исполнения (" + paperState.fills.size + ")", fontWeight = FontWeight.SemiBold)
                if (paperState.fills.isEmpty()) Text("Пока нет исполнений.")
                paperState.fills.take(10).forEach { fill ->
                    Text(
                        "${fill.side} ${"%.3f".format(Locale.US, fill.shares)} @ ${"%.4f".format(Locale.US, fill.price)} · fee ${"%.5f".format(Locale.US, fill.fee)}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(fill.reason, style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    "Это не точная позиция в matching engine: очередь и приоритет сторонних заявок неизвестны. Публичные match-события нормализуются к YES-цене. Исполнение засчитывается только при trade-through строго за виртуальную цену; сделка точно по нашей цене пропускается. Это консервативная оценка, а не подтверждённое исполнение. Размер заявки и лимит позиции учитываются.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        Text("LIVE OFF. В приложении нет функции отправки реальных ордеров.", style = MaterialTheme.typography.bodySmall)
    }
}
