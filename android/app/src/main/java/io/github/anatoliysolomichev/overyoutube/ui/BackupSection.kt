package io.github.anatoliysolomichev.overyoutube.ui

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.local.Backup
import io.github.anatoliysolomichev.overyoutube.ui.TransferViewModel.Place
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** «Сохранить как»: для начала — «Загрузки», но выбрать можно любую папку и облако. */
private class NewFile : ActivityResultContracts.CreateDocument("application/zip") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(DocumentsContract.EXTRA_INITIAL_URI, DOWNLOADS_FOLDER)
}

/**
 * «Копия данных» в «Настройках»: сохранить всё в файл и восстановить из него. Пока
 * лента на сервере, копировать нечего — данные там; а восстановить можно и тогда.
 */
@Composable
internal fun BackupSection(transfer: TransferViewModel) {
    val context = LocalContext.current
    val state by transfer.state.collectAsStateWithLifecycle()
    val serverless by AppSettings.serverless.collectAsStateWithLifecycle()
    var savedAt by remember { mutableStateOf<Double?>(null) }
    var canUndo by remember { mutableStateOf(false) }
    // Сохранили, восстановили — и то и другое меняется.
    LaunchedEffect(state) {
        withContext(Dispatchers.IO) {
            savedAt = Backup.savedAt()
            canUndo = Backup.canUndo(context)
        }
    }
    val create = rememberLauncherForActivityResult(NewFile()) { uri -> uri?.let(transfer::save) }
    val pick = rememberLauncherForActivityResult(PickFile()) { uri -> uri?.let { transfer.open(it, Place.COPY) } }

    Text("Копия данных", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Hint(
        if (serverless) {
            "Подписки, лента, история" + (if (AppSettings.hasArchive) ", заметки" else "") +
                " и настройки лежат только на этом телефоне. Копия — один файл: из неё всё вернётся на " +
                "новый телефон или после сброса. Храни её не только здесь: при сохранении можно выбрать и " +
                "облако, например «Диск» Google. Скачанных роликов в ней нет — только их список."
        } else {
            "Пока лента на сервере, всё лежит там. Здесь — вернуть то, что сохранил в режиме без сервера: " +
                "лента перейдёт на телефон, сервер останется как есть."
        },
    )
    FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (serverless) {
            OutlinedButton(onClick = { create.launch(Backup.fileName()) }, enabled = state.busy == null) {
                Text("Сохранить копию…")
            }
        }
        OutlinedButton(onClick = { pick.launch(PICKED_FILES) }, enabled = state.busy == null) { Text("Восстановить…") }
    }
    TransferStatus(state, Place.COPY)
    if (serverless) {
        Text(
            savedAt?.let { "Последняя копия: ${copyDate(it)}." } ?: "Копию ещё не сохраняли.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
    if (canUndo) {
        TextButton(onClick = transfer::askUndo, enabled = state.busy == null) {
            Text("Вернуть, что было до восстановления")
        }
    }
}

/** «Восстановить из копии» на первом экране. */
@Composable
internal fun RestoreButton(transfer: TransferViewModel) {
    val state by transfer.state.collectAsStateWithLifecycle()
    val pick = rememberLauncherForActivityResult(PickFile()) { uri -> uri?.let { transfer.open(it, Place.COPY) } }
    Column {
        OutlinedButton(onClick = { pick.launch(PICKED_FILES) }, enabled = state.busy == null) {
            Text("Восстановить из копии")
        }
        TransferStatus(state, Place.COPY)
    }
}

/** На телефоне уже есть данные: что на что сменится. */
@Composable
internal fun RestoreDialog(ask: TransferViewModel.Ask, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val serverless by AppSettings.serverless.collectAsStateWithLifecycle()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (ask.undo) "Вернуть, что было до восстановления?" else "Заменить данные на телефоне?") },
        text = {
            Text(
                listOfNotNull(
                    (if (ask.undo) "Было" else "В копии") + " (${copyDate(ask.copy.madeAt)}): ${ask.copy.totals.words()}.",
                    "Сейчас на телефоне: ${ask.here.words()}.".takeUnless { ask.here.isEmpty },
                    "Лента перейдёт на телефон, сервер останется как есть.".takeUnless { serverless },
                    if (ask.here.isEmpty) null
                    else if (ask.undo) "То, что сейчас, можно будет вернуть так же."
                    else "Сменится всё целиком. Ошибёшься копией — в «Настройках» будет «Вернуть, что было до восстановления».",
                ).joinToString("\n\n"),
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(if (ask.undo) "Вернуть" else "Заменить") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

/** «25 декабря 2026, 0:12». */
private fun copyDate(at: Double): String =
    SimpleDateFormat("d MMMM yyyy, H:mm", Locale.forLanguageTag("ru")).format(Date((at * 1000).toLong()))
