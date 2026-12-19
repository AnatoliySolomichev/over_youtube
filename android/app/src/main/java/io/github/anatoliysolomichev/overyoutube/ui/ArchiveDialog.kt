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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.anatoliysolomichev.overyoutube.data.FeedItem

/**
 * «В архив»: комментарий с #тегами и качество — как ссылка с комментарием в
 * Telegram. Ролик уходит в ту же очередь, на ПК он ляжет в архив вместе с
 * транскриптами и заметкой.
 */
@Composable
fun ArchiveDialog(
    item: FeedItem,
    profiles: List<String>,
    defaultProfile: String,
    onDismiss: () -> Unit,
    onConfirm: (comment: String, profile: String) -> Unit,
) {
    var comment by rememberSaveable { mutableStateOf("") }
    var profile by rememberSaveable { mutableStateOf(defaultProfile) }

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
                Spacer(Modifier.height(12.dp))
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
            TextButton(onClick = { onConfirm(comment, profile) }) { Text("В архив") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
}

private fun profileLabel(profile: String): String = when (profile) {
    "audio" -> "звук"
    "text" -> "только текст"
    else -> profile
}
