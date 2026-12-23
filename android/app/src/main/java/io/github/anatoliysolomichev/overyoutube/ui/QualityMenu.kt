package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.player.PlayerController

/** «720p»; не известно — «…». */
internal fun qualityText(quality: Int?): String = quality?.let { "${it}p" } ?: "…"

/** Кнопка «Качество 720p» под видео — с меню качеств этого ролика. */
@Composable
internal fun QualityButton(state: PlayerController.State) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { open = true },
            enabled = state.current != null && state.hasVideo,
            contentPadding = PaddingValues(horizontal = 12.dp),
        ) { Text("Качество ${qualityText(state.quality)}") }
        QualityMenu(state, expanded = open, onDismiss = { open = false })
    }
}

/**
 * Качества текущего ролика: выбранное — только для него, следующие идут в
 * качестве из настроек. Ролик из файла (с ПК, скачанный) — в том качестве, в
 * каком скачан; выбрать другое значит смотреть его дальше с YouTube.
 */
@Composable
internal fun QualityMenu(state: PlayerController.State, expanded: Boolean, onDismiss: () -> Unit) {
    val default by AppSettings.playQuality.collectAsStateWithLifecycle()
    val fromFile = state.source == PlayerController.Source.PC || state.source == PlayerController.Source.PHONE
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (fromFile) {
            val where = if (state.source == PlayerController.Source.PC) "с ПК" else "скачан на телефон"
            Text(
                "Сейчас ${qualityText(state.quality)}, $where.\nДругое качество — с YouTube:",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        val list = state.qualities.ifEmpty { AppSettings.PLAY_QUALITIES.reversed() }
        for (q in list) {
            val current = !fromFile && q == state.quality
            DropdownMenuItem(
                text = { Text(qualityText(q) + if (q == default) " · как в настройках" else "") },
                leadingIcon = {
                    if (current) Icon(Icons.Check, contentDescription = "Сейчас", modifier = Modifier.size(20.dp))
                    else Box(Modifier.size(20.dp))
                },
                onClick = {
                    onDismiss()
                    if (!current) PlayerController.setQuality(q)
                },
            )
        }
    }
}
