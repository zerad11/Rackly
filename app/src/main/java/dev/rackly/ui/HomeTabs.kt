package dev.rackly.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import dev.rackly.ui.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight

/** Главный экран: нижние вкладки «Серверы», «Kubernetes», «Пульт». */
@Composable
fun HomeTabs(tab: Int, onTab: (Int) -> Unit, content: @Composable (Int) -> Unit) {
    val items = listOf("Серверы" to "▤", "Kubernetes" to "☸", "Пульт" to "◫")
    // Планшет или телефон боком: вкладки слева
    if (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 600) {
        androidx.compose.foundation.layout.Row(Modifier.fillMaxSize()) {
            androidx.compose.material3.NavigationRail {
                items.forEachIndexed { i, (label, icon) ->
                    androidx.compose.material3.NavigationRailItem(
                        selected = tab == i, onClick = { onTab(i) },
                        icon = { Text(icon, fontWeight = FontWeight.Bold) }, label = { Text(label) },
                    )
                }
            }
            Box(Modifier.weight(1f).fillMaxSize()) { content(tab) }
        }
        return
    }
    Scaffold(
        bottomBar = {
            NavigationBar {
                listOf("Серверы" to "▤", "Kubernetes" to "☸", "Пульт" to "◫").forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { onTab(i) },
                        icon = { Text(icon, fontWeight = FontWeight.Bold) },
                        label = { Text(label) },
                    )
                }
            }
        },
    ) { pad ->
        // Вложенные экраны со своими Scaffold не должны второй раз отступать от системных панелей
        Box(Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad)) { content(tab) }
    }
}
