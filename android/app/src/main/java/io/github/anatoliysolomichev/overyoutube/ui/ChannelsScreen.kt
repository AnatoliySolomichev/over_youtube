package io.github.anatoliysolomichev.overyoutube.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.anatoliysolomichev.overyoutube.data.Channel
import kotlinx.coroutines.launch

/**
 * «Подписки»: на что подписан — свои подписки, не YouTube. Отписаться —
 * ролики канала из ленты прячутся, но не пропадают; «Вернуть» — и они снова
 * там. Подписаться — в меню ролика или «Поделиться» каналом из YouTube.
 */
@Composable
fun ChannelsScreen(vm: FeedViewModel, onBack: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var filter by rememberSaveable { mutableStateOf("") }
    var actionFor by remember { mutableStateOf<Channel?>(null) }

    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { vm.loadChannels() }
    LaunchedEffect(Unit) {
        vm.events.collect { event ->
            when (event) {
                is FeedViewModel.Event.Message -> {
                    snackbar.currentSnackbarData?.dismiss()
                    launch { snackbar.showSnackbar(event.text) }
                }
                is FeedViewModel.Event.Unsubscribed -> {
                    snackbar.currentSnackbarData?.dismiss()
                    launch {
                        val result = snackbar.showSnackbar(
                            "Отписался: ${event.channel.title.ifEmpty { event.channel.channelId }}",
                            actionLabel = "Вернуть",
                            duration = SnackbarDuration.Long,
                        )
                        if (result == SnackbarResult.ActionPerformed) {
                            vm.subscribe(event.channel.channelId, event.channel.title)
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    val channels = state.channels
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Back, contentDescription = "Назад") }
                },
                title = {
                    Column {
                        Text("Подписки")
                        if (channels != null) {
                            Text(
                                "${channels.size} · с ошибками RSS: ${channels.count { it.failCount > 0 }}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { vm.loadChannels() }) {
                        Icon(Icons.Refresh, contentDescription = "Обновить")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (channels == null) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
                return@Box
            }
            val query = filter.trim().lowercase()
            val shown = if (query.isEmpty()) channels else channels.filter { query in it.title.lowercase() }
            LazyColumn(Modifier.fillMaxSize()) {
                item(key = "filter") {
                    OutlinedTextField(
                        value = filter,
                        onValueChange = { filter = it },
                        label = { Text("Найти канал") },
                        singleLine = true,
                        leadingIcon = { Icon(Icons.Search, contentDescription = null) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
                items(shown, key = { it.channelId }) { channel ->
                    Column(
                        Modifier.fillMaxWidth().clickable { actionFor = channel }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        Text(
                            channel.title.ifEmpty { channel.channelId },
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val parts = listOfNotNull(
                            "непросмотренных: ${channel.unwatched}".takeIf { channel.unwatched > 0 },
                            channel.error?.let { "RSS: $it" },
                        )
                        if (parts.isNotEmpty()) {
                            Text(
                                parts.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (channel.error != null) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }

    actionFor?.let { channel ->
        AlertDialog(
            onDismissRequest = { actionFor = null },
            title = { Text(channel.title.ifEmpty { channel.channelId }) },
            text = { Text("Отписаться — ролики канала уйдут из ленты; вернуть можно сразу же.") },
            confirmButton = {
                TextButton(onClick = { vm.unsubscribe(channel); actionFor = null }) { Text("Отписаться") }
            },
            dismissButton = {
                TextButton(onClick = {
                    val view = Intent(Intent.ACTION_VIEW, "https://www.youtube.com/channel/${channel.channelId}".toUri())
                    try {
                        context.startActivity(Intent(view).setPackage("com.google.android.youtube"))
                    } catch (_: ActivityNotFoundException) {
                        context.startActivity(view)
                    }
                    actionFor = null
                }) { Text("Открыть в YouTube") }
            },
        )
    }
}
