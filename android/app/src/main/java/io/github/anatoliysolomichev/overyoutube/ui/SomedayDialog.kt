package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.someday.Someday

/**
 * «Скачать на телефон» — в «Загрузки»: в каком качестве. Сначала выбрано то,
 * что выбирал в прошлый раз (с 0.9).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SomedayDialog(item: FeedItem, onDismiss: () -> Unit, onConfirm: (quality: String) -> Unit) {
    val context = LocalContext.current
    var quality by rememberSaveable {
        mutableStateOf(AppSettings.downloadQuality.value.takeIf { it in Someday.QUALITIES }
            ?: AppSettings.DEFAULT_DOWNLOAD_QUALITY)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Скачать на телефон") },
        text = {
            Column {
                Text(item.title.orEmpty(), style = MaterialTheme.typography.bodyMedium, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(12.dp))
                Text(
                    "Уйдёт из ленты в «Загрузки» и скачается на телефон по Wi-Fi — " +
                        "смотреть можно будет без интернета.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (q in Someday.QUALITIES) {
                        FilterChip(
                            selected = q == quality,
                            onClick = { quality = q },
                            label = { Text(qualityLabel(q)) },
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    sizeHint(quality, item.duration),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                AppSettings.setDownloadQuality(context, quality)
                onConfirm(quality)
            }) { Text("Скачать") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

private fun qualityLabel(quality: String) = if (quality == "audio") "звук" else quality

/** «Этот ролик (25 мин) в 144p — около 30 МБ, звук полегче». Длительность
 *  не известна — сколько весит час. */
internal fun sizeHint(quality: String, durationSec: Int?): String {
    val perHour = Someday.MB_PER_HOUR[quality] ?: return ""
    val audio = quality == "audio"
    val thrifty = if (quality == "144p") ", звук полегче" else ""
    val minutes = durationSec?.takeIf { it > 0 }?.let { (it + 59) / 60 }
    if (minutes == null) {
        return if (audio) "Час звука — около ${humanMb(perHour)}"
        else "Час видео в $quality — около ${humanMb(perHour)}$thrifty"
    }
    val mb = (perHour * minutes / 60.0).toInt().coerceAtLeast(1)
    return if (audio) "Только звук этого ролика ($minutes мин) — около ${humanMb(mb)}"
    else "Этот ролик ($minutes мин) в $quality — около ${humanMb(mb)}$thrifty"
}

private fun humanMb(mb: Int): String =
    if (mb >= 1000) "%.1f ГБ".format(java.util.Locale.forLanguageTag("ru"), mb / 1024.0) else "$mb МБ"
