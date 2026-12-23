package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.player.PlayerController
import kotlinx.coroutines.delay

/** Готовые варианты таймера сна, минут (решено 2026-12-23: 20, 30, 40, до конца
 *  ролика и любое своё). */
private val SLEEP_CHOICES = listOf(20, 30, 40)

/**
 * Таймер сна: кнопка с тем, сколько осталось, и меню — 20, 30, 40 минут,
 * «До конца ролика», «Своё время…». Сработал — пауза; экран после этого
 * гаснет через время из настроек («Экран на паузе и после таймера сна»).
 */
@Composable
internal fun SleepButton(state: PlayerController.State) {
    var open by remember { mutableStateOf(false) }
    var custom by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.sleepAt) {
        while (state.sleepAt != null) {
            now = System.currentTimeMillis()
            delay(15_000)
        }
    }
    val label = when {
        state.sleepAtEnd -> "Сон: в конце ролика"
        state.sleepAt != null -> "Сон: " + minutesLabel(((state.sleepAt - now) / 60_000 + 1).toInt().coerceAtLeast(1))
        else -> "Таймер сна"
    }
    Box {
        OutlinedButton(onClick = { open = true }, contentPadding = PaddingValues(horizontal = 12.dp)) {
            Icon(Icons.Moon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(label)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (minutes in SLEEP_CHOICES) {
                DropdownMenuItem(text = { Text("$minutes минут") }, onClick = {
                    PlayerController.setSleepTimer(minutes)
                    open = false
                })
            }
            DropdownMenuItem(text = { Text("До конца ролика") }, onClick = {
                PlayerController.setSleepTimer(0)
                open = false
            })
            DropdownMenuItem(text = { Text("Своё время…") }, onClick = {
                open = false
                custom = true
            })
            if (state.sleepAt != null || state.sleepAtEnd) {
                HorizontalDivider()
                DropdownMenuItem(text = { Text("Выключить таймер") }, onClick = {
                    PlayerController.setSleepTimer(null)
                    open = false
                })
            }
        }
    }
    if (custom) SleepCustomDialog(onDismiss = { custom = false })
}

/** «Своё время…»: сколько угодно минут — или «1:30». Сначала в поле — то,
 *  что ставил в прошлый раз. */
@Composable
private fun SleepCustomDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val last = AppSettings.sleepCustom.value.toString()
    var text by remember { mutableStateOf(TextFieldValue(last, selection = TextRange(0, last.length))) }
    val minutes = parseSleepMinutes(text.text)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    fun confirm() {
        val m = minutes ?: return
        AppSettings.setSleepCustom(context, m)
        PlayerController.setSleepTimer(m)
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Таймер сна") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Через сколько минут") },
                    singleLine = true,
                    isError = text.text.isNotBlank() && minutes == null,
                    supportingText = {
                        Text(
                            when {
                                minutes != null -> "Пауза через ${minutesLabel(minutes)}"
                                text.text.isBlank() -> "Например, 25 или 1:30"
                                else -> "От 1 минуты до суток: 25 или 1:30"
                            }
                        )
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { confirm() }),
                    modifier = Modifier.focusRequester(focus),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Можно и часами с минутами — через двоеточие.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = ::confirm, enabled = minutes != null) { Text("Поставить") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}
