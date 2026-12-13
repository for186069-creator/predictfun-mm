package com.predictfun.mm

import android.os.Bundle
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
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { MainScreen() } }
    }
}

@Composable
private fun MainScreen() {
    var key by remember { mutableStateOf("") }
    var markets by remember { mutableStateOf(emptyList<Market>()) }
    var selected by remember { mutableStateOf<Market?>(null) }
    var book by remember { mutableStateOf<Book?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Не подключено") }
    var errorText by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun loadMarkets() {
        if (key.isBlank()) { errorText = "Нужен API key Predict.fun"; return }
        scope.launch {
            busy = true
            errorText = null
            try {
                markets = PredictApi.markets(key)
                status = "Открытых рынков загружено: " + markets.size
            } catch (t: Throwable) {
                errorText = t.message ?: "Ошибка сети"
                status = "Ошибка"
            } finally { busy = false }
        }
    }

    fun loadBook(m: Market) {
        selected = m
        scope.launch {
            busy = true
            errorText = null
            try {
                book = PredictApi.book(key, m.id)
                status = "Стакан обновлён"
            } catch (t: Throwable) {
                errorText = t.message ?: "Ошибка загрузки стакана"
                status = "Ошибка"
            } finally { busy = false }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("PredictFun MM", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("Публичные данные Predict.fun · BNB Mainnet")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Card(Modifier.weight(1f)) { Column(Modifier.padding(12.dp)) { Text("РЕЖИМ"); Text("PAPER", fontWeight = FontWeight.Bold) } }
            Card(Modifier.weight(1f)) { Column(Modifier.padding(12.dp)) { Text("РЕАЛЬНАЯ ТОРГОВЛЯ"); Text("LIVE: OFF", fontWeight = FontWeight.Bold) } }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Подключение", fontWeight = FontWeight.Bold)
                OutlinedTextField(key, { key = it }, label = { Text("Predict.fun API key") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("Ключ остаётся только в памяти приложения. Seed-фразу и приватный ключ сюда не вводить.")
                Button(onClick = { loadMarkets() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(if (busy) "Загрузка…" else "Загрузить рынки") }
                Text("Статус: " + status)
                errorText?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }
        Text("Открытые рынки (" + markets.size + ")", fontWeight = FontWeight.Bold)
        markets.forEach { m ->
            Card(Modifier.fillMaxWidth().clickable { loadBook(m) }) {
                Column(Modifier.padding(12.dp)) {
                    Text(m.title, fontWeight = FontWeight.Medium)
                    Text("ID " + m.id + " · " + m.status)
                    Text("Нажми, чтобы открыть стакан", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("Стакан", fontWeight = FontWeight.Bold)
                Text(selected?.title ?: "Рынок не выбран")
                val b = book
                if (b == null) {
                    Text("Выбери рынок из списка.")
                } else {
                    Text("Market ID: " + b.id)
                    Text("Обновление: " + if (b.updated > 0) SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date(b.updated)) else "—")
                    val bid = b.bids.firstOrNull()
                    val ask = b.asks.firstOrNull()
                    Text("Best bid YES: " + (bid?.let { "%.4f · %.2f shares".format(Locale.US, it.price, it.shares) } ?: "нет"))
                    Text("Best ask YES: " + (ask?.let { "%.4f · %.2f shares".format(Locale.US, it.price, it.shares) } ?: "нет"))
                    if (bid != null && ask != null) Text("Спред: %.4f п.п.".format(Locale.US, (ask.price - bid.price) * 100))
                    Text("BIDS", fontWeight = FontWeight.SemiBold)
                    b.bids.take(8).forEach { Text("%.4f · %.2f".format(Locale.US, it.price, it.shares)) }
                    Text("ASKS", fontWeight = FontWeight.SemiBold)
                    b.asks.take(8).forEach { Text("%.4f · %.2f".format(Locale.US, it.price, it.shares)) }
                    TextButton(onClick = { selected?.let { loadBook(it) } }, enabled = !busy) { Text("Обновить стакан") }
                }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text("PAPER-движок", fontWeight = FontWeight.Bold)
                Text("Следом добавлю виртуальные двусторонние заявки, очередь, частичные исполнения и учёт комиссий. Пока симуляция сделок не включена.")
                Text("LIVE OFF: отправки реальных ордеров в приложении нет.")
            }
        }
        Text("Цены стакана — USDT за долю, по оси YES. Данные берутся из официального REST API.", style = MaterialTheme.typography.bodySmall)
    }
}
