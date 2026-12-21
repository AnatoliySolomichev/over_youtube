package io.github.anatoliysolomichev.overyoutube.ui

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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
 * набираешь «#кон» — под полем «#конспирология», «#конституция»…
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
    val suggestions = suggestTags(comment.text, knownTags)

    LaunchedEffect(Unit) {
        if (loaded || loadNote == null) return@LaunchedEffect
        try {
            val text = loadNote()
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
                // Заглавную в начале предложений ставит сама клавиатура (Shift
                // включён в пустом поле); текст посреди набора не трогаем — на
                // клавиатуре Samsung такие правки двоят буквы.
                OutlinedTextField(
                    value = comment,
                    onValueChange = { comment = it },
                    label = { Text("Комментарий и #теги") },
                    minLines = 3,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (suggestions.isNotEmpty()) {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (tag in suggestions) {
                            AssistChip(
                                onClick = { comment = insertTag(comment.text, tag) },
                                label = { Text("#$tag") },
                            )
                        }
                    }
                }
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
                onClick = { onConfirm(capitalizeFirst(comment.text), if (editing) null else profile) },
                enabled = loaded,
            ) { Text(if (editing) "Сохранить" else "В архив") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
}

/**
 * Первая буква заметки — заглавная: «хорошая лекция» → «Хорошая лекция». При
 * наборе её ставит клавиатура; это — на случай, если не поставила (вставили
 * текст, клавиатура без автозаглавных). Заметка с тега так и начинается с тега.
 */
internal fun capitalizeFirst(text: String): String {
    val first = text.indexOfFirst { !it.isWhitespace() }
    if (first < 0 || !text[first].isLowerCase()) return text
    return text.substring(0, first) + text[first].uppercaseChar() + text.substring(first + 1)
}

private val TAG_IN_TEXT = Regex("""#([^\s#]+)""")

/** Тег, который сейчас набирается: «…#кон» в конце текста → «кон»; «#» → «». */
internal fun typingTag(text: String): String? {
    val hash = text.lastIndexOf('#')
    if (hash < 0) return null
    val tail = text.substring(hash + 1)
    if (tail.any { it.isWhitespace() }) return null
    if (hash > 0 && text[hash - 1].isLetterOrDigit()) return null   // «C#» — не тег
    return tail.lowercase()
}

/**
 * Подсказки: набирается тег — подходящие по началу, потом по середине; не
 * набирается — самые частые. Уже стоящие в тексте не предлагаются.
 */
internal fun suggestTags(text: String, known: List<TagInfo>, limit: Int = 12): List<String> {
    val present = TAG_IN_TEXT.findAll(text).map { it.groupValues[1].lowercase() }.toSet()
    val typing = typingTag(text)
    val pool = known.filter { it.tag !in present || it.tag == typing }
    return when {
        typing == null -> pool.filter { it.uses > 0 }.take(limit).map { it.tag }
        typing.isEmpty() -> pool.take(limit).map { it.tag }
        else -> {
            val starts = pool.filter { it.tag.startsWith(typing) && it.tag != typing }
            val contains = pool.filter { !it.tag.startsWith(typing) && typing in it.tag }
            (starts + contains).take(limit).map { it.tag }
        }
    }
}

/** Вставляет тег: дописывает набираемый или добавляет в конец. Курсор — после. */
internal fun insertTag(text: String, tag: String): TextFieldValue {
    val typing = typingTag(text)
    val base = if (typing != null) text.substring(0, text.lastIndexOf('#')) else
        text + if (text.isEmpty() || text.last().isWhitespace()) "" else " "
    val result = "$base#$tag "
    return TextFieldValue(result, TextRange(result.length))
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
