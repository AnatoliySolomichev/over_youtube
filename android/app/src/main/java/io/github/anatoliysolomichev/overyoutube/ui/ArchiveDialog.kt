package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.data.TagInfo

/**
 * «В архив»: комментарий с #тегами и качество — как ссылка с комментарием в
 * Telegram. Ролик уходит в ту же очередь, на ПК он ляжет в архив вместе с
 * транскриптами и заметкой. Теги подсказываются из реестра: набираешь
 * «#кон» — под полем «#конспирология», «#конституция»…
 */
@Composable
fun ArchiveDialog(
    item: FeedItem,
    profiles: List<String>,
    defaultProfile: String,
    knownTags: List<TagInfo> = emptyList(),
    onDismiss: () -> Unit,
    onConfirm: (comment: String, profile: String) -> Unit,
) {
    var comment by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    var profile by rememberSaveable { mutableStateOf(defaultProfile) }
    val suggestions = suggestTags(comment.text, knownTags)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("В архив") },
        text = {
            Column {
                Text(
                    item.title.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = comment,
                    onValueChange = { comment = it },
                    label = { Text("Комментарий и #теги") },
                    minLines = 3,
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
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(comment.text, profile) }) { Text("В архив") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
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

private fun profileLabel(profile: String): String = when (profile) {
    "audio" -> "звук"
    "text" -> "только текст"
    else -> profile
}
