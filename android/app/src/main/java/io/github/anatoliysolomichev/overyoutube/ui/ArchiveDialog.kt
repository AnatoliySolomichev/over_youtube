package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.anatoliysolomichev.overyoutube.data.Api
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.data.TagInfo
import kotlinx.coroutines.CancellationException

/**
 * «В архив…» или «Заметка…» для ролика — что уместно: у ролика, который уже
 * в архиве или едет туда, правится заметка, сколько угодно раз. Не скачался —
 * снова «В архив», с прежней заметкой.
 */
@Composable
fun ArchiveDialogFor(vm: FeedViewModel, item: FeedItem, onDone: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    ArchiveDialog(
        item = item,
        profiles = state.meta.profiles,
        defaultProfile = state.meta.defaultProfile,
        knownTags = state.tags.orEmpty(),
        loadNote = if (item.inArchive || item.archive != null) ({ vm.loadNote(item.videoId) }) else null,
        onDismiss = onDone,
        onConfirm = { comment, profile ->
            vm.submitNote(item, comment, profile)
            onDone()
        },
    )
}

/**
 * Комментарий с #тегами и качество. Ролик уходит в очередь ПК, на ПК он ляжет
 * в архив вместе с транскриптами и заметкой. Теги подсказываются из реестра:
 * набираешь «кон» — под полем «#конспирология», «#конституция»… Решётка нужна
 * только новому тегу (см. TagSuggest.kt).
 *
 * Ролик уже в архиве (item.inArchive) — это правка заметки: без качества,
 * с уже написанным текстом (loadNote). Правка догонит ролик и на ПК.
 */
@Composable
fun ArchiveDialog(
    item: FeedItem,
    profiles: List<String>,
    defaultProfile: String,
    knownTags: List<TagInfo> = emptyList(),
    /** Заметка уже есть — подгрузить её; null — заметки ещё нет. */
    loadNote: (suspend () -> String)? = null,
    onDismiss: () -> Unit,
    /** profile = null — правка заметки ролика, который уже в архиве. */
    onConfirm: (comment: String, profile: String?) -> Unit,
) {
    val editing = item.inArchive
    var comment by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    var profile by rememberSaveable { mutableStateOf(item.archiveProfile ?: defaultProfile) }
    var loaded by rememberSaveable { mutableStateOf(loadNote == null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    val hints = remember(comment.text, comment.selection, knownTags) { tagHints(comment, knownTags) }

    LaunchedEffect(Unit) {
        if (loaded || loadNote == null) return@LaunchedEffect
        try {
            // Пробел в конце: последнее слово дописано, а не набирается. При
            // сохранении он отрезается.
            val text = loadNote().let { if (it.isBlank()) "" else it.trimEnd() + " " }
            comment = TextFieldValue(text, TextRange(text.length))
            loaded = true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // Без заметки сохранять нельзя: пустая затёрла бы ту, что на сервере.
            loadError = Api.describe(e)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editing) "Заметка" else "В архив") },
        text = {
            Column {
                Text(
                    item.title.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(12.dp))
                if (!loaded) {
                    val error = loadError
                    if (error == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 24.dp))
                    } else {
                        Text(
                            "Заметка не загрузилась: $error",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    return@Column
                }
                // В начале клавиатура сама включает Shift; выключил его — значит,
                // так и задумано: текст не правим (решено 2026-12-21).
                OutlinedTextField(
                    value = comment,
                    onValueChange = { comment = it },
                    label = { Text("Комментарий и теги") },
                    minLines = 3,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (hints.isNotEmpty()) TagRow(hints) { tag -> comment = insertTag(comment, tag) }
                if (!editing) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (p in profiles) {
                            FilterChip(
                                selected = p == profile,
                                onClick = { profile = p },
                                label = { Text(profileLabel(p)) },
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        archiveLabel(item)?.let { "Ролик $it. " }.orEmpty() +
                            "Правка догонит его и на ПК.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(comment.text, if (editing) null else profile) },
                enabled = loaded,
            ) { Text(if (editing) "Сохранить" else "В архив") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
}

/** Теги под полем: подошедшие к написанному — первыми и обведены ярче. Не
 *  закрашены: закрашенное здесь — выбранное, а тег ещё не поставлен. */
@Composable
private fun TagRow(hints: List<TagHint>, onPick: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    // Ряд могли прокрутить: подошедшие стоят в начале, их должно быть видно.
    val fitting = hints.filter { it.fits }.map { it.tag }
    LaunchedEffect(fitting) { if (fitting.isNotEmpty()) scroll.scrollTo(0) }
    Row(Modifier.horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (hint in hints) key(hint.tag) {
            AssistChip(
                onClick = { onPick(hint.tag) },
                label = { Text("#${hint.tag}") },
                colors = AssistChipDefaults.assistChipColors(
                    labelColor = if (hint.fits) colors.primary else colors.onSurface,
                ),
                border = if (hint.fits) BorderStroke(2.dp, colors.primary)
                else AssistChipDefaults.assistChipBorder(enabled = true),
            )
        }
    }
}

internal fun profileLabel(profile: String): String = when (profile) {
    "audio" -> "звук"
    "text" -> "только текст"
    else -> profile
}

/** «ждёт ПК», «качается», «в архиве»… — где ролик на пути в архив; null — не туда. */
internal fun archiveLabel(item: FeedItem): String? = when (item.archive) {
    "pending" -> "ждёт ПК"
    "running" -> "качается на ПК"
    "done" -> "в архиве"
    "failed" -> "не скачался в архив"
    else -> if (item.state == "archived") "в архиве" else null
}
