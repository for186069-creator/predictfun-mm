package com.predictfun.mm

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                PredictFunScreen()
            }
        }
    }
}

@Composable
private fun PredictFunScreen() {
    var spread by remember { mutableStateOf("1.5") }
    var orderSize by remember { mutableStateOf("5") }
    var isPaused by remember { mutableStateOf(true) }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "PredictFun MM",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )
            Text("Маркет-мейкер для Predict.fun")

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Card(modifier = Modifier.weight(1f)) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("РЕЖИМ")
                        Text("PAPER", fontWeight = FontWeight.Bold)
                    }
                }
                Card(modifier = Modifier.weight(1f)) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("РЕАЛЬНАЯ ТОРГОВЛЯ")
                        Text("LIVE: OFF", fontWeight = FontWeight.Bold)
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("Подключение", fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("Нет подключения к Predict.fun")
                    Text("Рыночные данные пока не загружаются.")
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Параметры PAPER", fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = spread,
                        onValueChange = { spread = it },
                        label = { Text("Целевой спред, %") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = orderSize,
                        onValueChange = { orderSize = it },
                        label = { Text("Размер одной заявки, USDC") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("Значения пока сохраняются только на экране.")
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("Рынок и стакан", fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text("Рынок: —")
                    Text("Лучшая покупка: —")
                    Text("Лучшая продажа: —")
                    Text("Позиция: 0")
                    Text("PAPER P&L: 0.00 USDC")
                }
            }

            Button(
                onClick = { isPaused = !isPaused },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (isPaused) "Запустить PAPER-симуляцию" else "Пауза")
            }
            TextButton(
                onClick = { isPaused = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Аварийная остановка")
            }
            Text(
                text = if (isPaused) "Состояние: остановлено" else "Состояние: локальный демонстрационный режим",
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "Важно: это пока интерфейс-заготовка. Ордеры не отправляются, " +
                    "PAPER-исполнение и подключение к API ещё не реализованы.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
