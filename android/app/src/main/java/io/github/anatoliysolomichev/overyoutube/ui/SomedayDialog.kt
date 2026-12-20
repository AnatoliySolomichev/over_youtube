package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
import io.github.anatoliysolomichev.overyoutube.someday.Someday

/** «Посмотреть когда-нибудь»: в каком качестве скачать на телефон. */
@Composable
fun SomedayDialog(item: FeedItem, onDismiss: () -> Unit, onConfirm: (quality: String) -> Unit) {
    var quality by rememberSaveable { mutableStateOf("360p") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Посмотреть когда-нибудь") },
        text = {
            Column {
                Text(item.title.orEmpty(), style = MaterialTheme.typography.bodyMedium, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(12.dp))
                Text(
                    "Уйдёт из ленты в свой список и скачается на телефон по Wi-Fi — " +
                        "смотреть можно будет без интернета.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (q in Someday.QUALITIES) {
                        FilterChip(
                            selected = q == quality,
                            onClick = { quality = q },
                            label = { Text(if (q == "audio") "звук" else q) },
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Час видео: 360p ≈ 200 МБ, 480p ≈ 300 МБ, 720p ≈ 500 МБ, звук ≈ 60 МБ",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(quality) }) { Text("Отложить") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}
