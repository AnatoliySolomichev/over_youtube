package io.github.anatoliysolomichev.overyoutube.ui

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Страница Google, где для экспорта уже выбран один YouTube, — та же, что у NewPipe. */
private const val TAKEOUT_URL = "https://takeout.google.com/takeout/custom/youtube"

/** Что показывать в выборе файла: архив Google или таблицу из него. */
private val SUBSCRIPTION_FILES = arrayOf(
    "application/zip", "application/x-zip-compressed", "application/octet-stream",
    "text/csv", "text/comma-separated-values",
)

/** Выбор файла — сразу в «Загрузках»: туда их кладёт браузер. */
internal class PickFile : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(
            DocumentsContract.EXTRA_INITIAL_URI,
            DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"),
        )
}

/** «Подписки из YouTube» — те же шаги, что на первом экране, из «Настроек». */
@Composable
fun TakeoutScreen(transfer: TransferViewModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { transfer.forget() }
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Back, contentDescription = "Назад") }
                },
                title = { Text("Подписки из YouTube") },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            TakeoutSteps(transfer)
            Spacer(Modifier.height(16.dp))
            Text(
                "Подписки, которые здесь уже есть, останутся.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Первый запуск: подписок ещё нет. Шаги стоят прямо в пустой ленте, а не на
 * отдельном экране, который закрывают: письмо от Google приходит не сразу, и,
 * вернувшись с файлом, человек попадает на то же место.
 */
@Composable
internal fun FirstStart(transfer: TransferViewModel, onAddChannel: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
    ) {
        Text("Лента твоих каналов без рекламы", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "Здесь будут новые ролики каналов, на которые ты подписан. Входить в Google в приложении " +
                "не нужно: подписки и история хранятся только на этом телефоне.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        Text("Перенеси подписки", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))
        TakeoutSteps(transfer)
        HorizontalDivider(Modifier.padding(vertical = 24.dp))
        Text("Или начни с одного канала", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            "Вставь ссылку на канал или его @имя. Можно и прямо из YouTube: на странице канала " +
                "нажми «Поделиться» и выбери «В ленту over_youtube».",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onAddChannel) { Text("Добавить канал") }
    }
}

/** Как забрать подписки у Google и отдать их приложению. */
@Composable
private fun TakeoutSteps(transfer: TransferViewModel) {
    val state by transfer.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val pick = rememberLauncherForActivityResult(PickFile()) { uri -> uri?.let(transfer::importSubscriptions) }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Step(1, "Открой страницу Google «Архиватор» и войди в тот аккаунт, с которым смотришь YouTube.") {
            OutlinedButton(
                onClick = { openWeb(context, TAKEOUT_URL) },
                modifier = Modifier.padding(top = 4.dp),
            ) { Text("Открыть «Архиватор»") }
        }
        Step(2, "Из данных YouTube оставь только «подписки». Потом нажми «Далее» и «Создать экспорт».")
        Step(3, "Google пришлёт письмо со ссылкой, обычно в тот же день. Скачай архив на этот телефон.")
        Step(4, "Выбери скачанный файл: он в «Загрузках», имя начинается с takeout. Распаковывать не нужно.") {
            Button(
                onClick = { pick.launch(SUBSCRIPTION_FILES) },
                modifier = Modifier.padding(top = 4.dp),
                enabled = state.busy == null,
            ) { Text("Выбрать файл") }
            TransferStatus(state)
        }
    }
}

/** Что делается сейчас или чем кончилось. */
@Composable
internal fun TransferStatus(state: TransferViewModel.State) {
    state.busy?.let {
        Spacer(Modifier.height(8.dp))
        Text(it, style = MaterialTheme.typography.bodyMedium)
        LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
    }
    state.message?.let {
        Spacer(Modifier.height(8.dp))
        Text(
            it,
            style = MaterialTheme.typography.bodyMedium,
            color = if (state.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun Step(number: Int, text: String, action: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth()) {
        Box(
            Modifier.size(28.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "$number",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).padding(top = 3.dp)) {
            Text(text, style = MaterialTheme.typography.bodyLarge)
            action()
        }
    }
}
