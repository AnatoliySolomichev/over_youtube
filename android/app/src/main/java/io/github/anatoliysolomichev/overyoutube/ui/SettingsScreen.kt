package io.github.anatoliysolomichev.overyoutube.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.BuildConfig
import io.github.anatoliysolomichev.overyoutube.data.Api
import io.github.anatoliysolomichev.overyoutube.local.LocalHub
import io.github.anatoliysolomichev.overyoutube.local.PcAgent
import io.github.anatoliysolomichev.overyoutube.local.ServerImport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Настройки: где живёт лента (сервер или телефон — если у сборки есть сервер),
 * подписки, архив на ПК, копия данных, качество видео, сколько экран не гаснет
 * при видео и на паузе.
 */
@Composable
fun SettingsScreen(
    transfer: TransferViewModel,
    onBack: () -> Unit,
    onOpenChannels: () -> Unit,
    onOpenTakeout: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val screenOn by AppSettings.screenOn.collectAsStateWithLifecycle()
    val pauseScreen by AppSettings.pauseScreen.collectAsStateWithLifecycle()
    val playQuality by AppSettings.playQuality.collectAsStateWithLifecycle()
    val serverless by AppSettings.serverless.collectAsStateWithLifecycle()
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var askImport by remember { mutableStateOf(false) }
    var pcLine by remember { mutableStateOf("") }
    var subscriptions by remember { mutableStateOf<Int?>(null) }
    var checks by remember { mutableIntStateOf(0) }
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { transfer.forget() }

    // Что с ПК, когда лента на телефоне: нашёлся ли дома и что ждёт отправки.
    LaunchedEffect(serverless, checks) {
        if (!serverless) return@LaunchedEffect
        subscriptions = withContext(Dispatchers.IO) { LocalHub.counts().first }
        pcLine = pcSummary()
        if (checks > 0) {
            PcAgent.sync(context)
            pcLine = pcSummary()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Back, contentDescription = "Назад") }
                },
                title = { Text("Настройки") },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            // У сборки без сервера выбирать не из чего.
            if (AppSettings.hasServer) {
                Text("Где живёт лента", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Choice("На сервере", selected = !serverless, enabled = busy == null) {
                    AppSettings.setServerless(context, false)
                }
                Choice("На телефоне, без сервера", selected = serverless, enabled = busy == null) {
                    if (LocalHub.imported()) AppSettings.setServerless(context, true) else askImport = true
                }
                Hint(
                    if (serverless) {
                        "Подписки, отметки, заметки и теги — на телефоне. Каналы телефон проверяет " +
                            "сам: живые — раз в полчаса, затихшие — реже; потянул ленту — все сразу. Сервер " +
                            "не тронут: вернуться можно, но отметки и заметки этих дней туда сами не попадут."
                    } else {
                        "Лента, отметки и заметки — на сервере: он проверяет каналы круглосуточно и " +
                            "держит очередь архива, пока ПК выключен."
                    },
                )
                busy?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                }
                message?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                HorizontalDivider(Modifier.padding(vertical = 16.dp))
            }

            Text(
                "Подписки" + (subscriptions?.takeIf { serverless }?.let { ": $it" } ?: ""),
                style = MaterialTheme.typography.titleMedium,
            )
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpenChannels) { Text("Все подписки") }
                if (serverless) OutlinedButton(onClick = onOpenTakeout) { Text("Перенести из YouTube") }
            }

            if (serverless && (PcAgent.configured || AppSettings.hasServer)) {
                HorizontalDivider(Modifier.padding(vertical = 16.dp))
                Text("Архив на ПК", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Hint("«В архив» и правки заметок уходят на ПК по Wi-Fi, когда ты дома.")
                Spacer(Modifier.height(8.dp))
                Text(pcLine, style = MaterialTheme.typography.bodyMedium)
                if (PcAgent.configured) {
                    OutlinedButton(onClick = { checks++ }, modifier = Modifier.padding(top = 4.dp)) { Text("Связь с ПК") }
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 16.dp))
            BackupSection(transfer)

            HorizontalDivider(Modifier.padding(vertical = 16.dp))

            Text("Качество видео", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Hint(
                "В каком качестве ролик идёт с YouTube; нет такого — ближайшее пониже. " +
                    "Для одного ролика его меняют в плеере («Качество»). Скачанный ролик " +
                    "играет в том качестве, в каком скачан.",
            )
            Spacer(Modifier.height(8.dp))
            for (height in AppSettings.PLAY_QUALITIES) {
                Choice(
                    "${height}p" + if (height == AppSettings.DEFAULT_PLAY_QUALITY) " (по умолчанию)" else "",
                    selected = height == playQuality,
                ) { AppSettings.setPlayQuality(context, height) }
            }

            HorizontalDivider(Modifier.padding(vertical = 16.dp))

            Text("Экран, пока идёт видео", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Hint(
                "Сколько экран не гаснет без касаний, пока играет видео. Потом гаснет, " +
                    "а звук играет дальше. Коснулся экрана — отсчёт заново.",
            )
            Spacer(Modifier.height(8.dp))
            for (minutes in AppSettings.SCREEN_ON_CHOICES) {
                Choice(screenOnLabel(minutes), selected = minutes == screenOn) {
                    AppSettings.setScreenOn(context, minutes)
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 16.dp))

            Text("Экран на паузе и после таймера сна", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Hint(
                "Сколько экран ещё горит, когда видео на паузе, кончилось или его " +
                    "остановил таймер сна, — даже при «Не гаснет, пока идёт видео». " +
                    "Отсчёт от остановки или последнего касания. Касался экрана недавно — " +
                    "дальше как обычно у телефона.",
            )
            Spacer(Modifier.height(8.dp))
            for (seconds in AppSettings.PAUSE_SCREEN_CHOICES) {
                Choice(pauseScreenLabel(seconds), selected = seconds == pauseScreen) {
                    AppSettings.setPauseScreen(context, seconds)
                }
            }
            Spacer(Modifier.height(32.dp))
            Text(
                "over_youtube ${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (askImport) {
        AlertDialog(
            onDismissRequest = { askImport = false },
            title = { Text("Перенести с сервера?") },
            text = {
                Text(
                    "Подписки, лента с отметками, история, «Загрузки», теги и архив с заметками " +
                        "перейдут на телефон. Сервер останется как есть — к нему можно вернуться."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askImport = false
                    scope.launch {
                        busy = "Переношу…"
                        message = try {
                            ServerImport.run { step -> busy = "Переношу: $step" }
                            AppSettings.setServerless(context, true)
                            "Готово: лента теперь на телефоне."
                        } catch (e: Exception) {
                            "Не вышло: ${Api.describe(e)}. Лента осталась на сервере."
                        }
                        busy = null
                    }
                }) { Text("Перенести") }
            },
            dismissButton = { TextButton(onClick = { askImport = false }) { Text("Отмена") } },
        )
    }
}

private suspend fun pcSummary(): String = withContext(Dispatchers.IO) {
    if (!PcAgent.configured) return@withContext "Ключа ПК в сборке нет — архив без сервера не работает."
    val queued = LocalHub.counts().second
    val pc = PcAgent.base?.let { "ПК дома: ${it.removePrefix("http://")}" + if (PcAgent.online) "" else " (не отвечает)" }
        ?: "ПК в домашней сети не найден"
    listOfNotNull(pc, "ждут отправки на ПК: $queued".takeIf { queued > 0 }).joinToString(" · ")
}

/** Пояснение под заголовком раздела. */
@Composable
internal fun Hint(text: String) = Text(
    text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun Choice(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, onClick = onClick, role = Role.RadioButton)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

/** «Гаснет сразу», «30 секунд», «1 минута», «2 минуты», «10 минут». */
private fun pauseScreenLabel(seconds: Int): String {
    val minutes = seconds / 60
    val text = when {
        seconds == 0 -> "Гаснет сразу"
        seconds < 60 -> "$seconds секунд"
        minutes % 10 == 1 && minutes % 100 != 11 -> "$minutes минута"
        minutes % 10 in 2..4 && minutes % 100 !in 12..14 -> "$minutes минуты"
        else -> "$minutes минут"
    }
    return text + if (seconds == AppSettings.DEFAULT_PAUSE_SCREEN) " (по умолчанию)" else ""
}

private fun screenOnLabel(minutes: Int): String = when (minutes) {
    0 -> "Гаснет как обычно"
    AppSettings.FOREVER -> "Не гаснет, пока идёт видео"
    else -> "$minutes минут" + if (minutes == AppSettings.DEFAULT_SCREEN_ON) " (по умолчанию)" else ""
}
