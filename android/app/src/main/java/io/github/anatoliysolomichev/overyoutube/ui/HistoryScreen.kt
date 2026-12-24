package io.github.anatoliysolomichev.overyoutube.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.player.PlayerController
import kotlinx.coroutines.launch

/**
 * История: что недавно посмотрел или удалил, сперва последнее. Отсюда можно
 * решить уже после просмотра — в архив или вернуть в ленту, — в том числе про
 * Shorts и ролики, которых нет на ПК. У ушедшего в архив — правка заметки.
 */
@Composable
fun HistoryScreen(vm: FeedViewModel, onBack: () -> Unit, onOpenPlayer: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var menuFor by remember { mutableStateOf<FeedItem?>(null) }
    var archiveFor by remember { mutableStateOf<FeedItem?>(null) }
    // Удалил случайно и не успел «Отменить» — «Удалённые», и «Вернуть в ленту».
    var filter by rememberSaveable { mutableStateOf("all") }

    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { vm.loadHistory() }
    LaunchedEffect(Unit) {
        vm.events.collect { event ->
            if (event is FeedViewModel.Event.Message) {
                snackbar.currentSnackbarData?.dismiss()
                launch { snackbar.showSnackbar(event.text) }
            }
        }
    }

    val history = state.history
    val player by PlayerController.state.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Back, contentDescription = "Назад") }
                },
                title = {
                    Column {
                        Text("История")
                        Text(
                            "сперва последнее",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { vm.loadHistory() }) {
                        Icon(Icons.Refresh, contentDescription = "Обновить")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                history == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                history.isEmpty() -> Text(
                    "Здесь появится то, что посмотришь или отметишь в ленте.",
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                )
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    item(key = "filter") {
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for ((key, label) in HISTORY_FILTERS) {
                                if (key == "archive" && !AppSettings.hasArchive) continue
                                FilterChip(selected = filter == key, onClick = { filter = key }, label = { Text(label) })
                            }
                        }
                    }
                    val shown = history.filter { item ->
                        when (filter) {
                            "dismissed" -> item.state == "dismissed"
                            "watched" -> item.state == "watched"
                            "archive" -> item.inArchive || item.archive != null
                            else -> true
                        }
                    }
                    if (shown.isEmpty()) {
                        item(key = "empty") {
                            Text(
                                "Здесь пусто.",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(24.dp),
                            )
                        }
                    }
                    items(shown, key = { it.videoId }) { item ->
                        VideoRow(
                            item = item,
                            fresh = false,
                            playing = item.videoId == player.current?.videoId,
                            onClick = { menuFor = item },
                            onLongClick = { menuFor = item },
                            note = historyNote(item),
                        )
                    }
                }
            }
        }
    }

    menuFor?.let { item ->
        ItemMenu(
            item = item,
            onDismiss = { menuFor = null },
            onPlay = {
                PlayerController.play(context, listOf(item))
                onOpenPlayer()
            },
            onOpen = { openInYouTube(context, item) },
            onShare = { shareVideo(context, item) },
            // У ушедшего в архив — «Заметка…»: дописать, поправить теги.
            onArchive = { vm.prepareArchive(); archiveFor = item },
            onDeletePc = if (item.cache == "cached") ({ vm.deleteFromPc(item) }) else null,
            // Архив это не отменяет: ролик просто снова в ленте.
            onRestore = { vm.restore(item) },
        )
    }

    archiveFor?.let { item -> ArchiveDialogFor(vm, item) { archiveFor = null } }
}

private val HISTORY_FILTERS = listOf(
    "all" to "Всё", "dismissed" to "Удалённые", "watched" to "Досмотренные", "archive" to "В архиве",
)

/** «просмотрено · 5 мин назад · в архиве · на ПК». */
private fun historyNote(item: FeedItem): String {
    val state = when (item.state) {
        "watched" -> "просмотрено"
        "dismissed" -> "удалено"
        "archived" -> null
        else -> item.state
    }
    return listOfNotNull(
        state,
        relativeTime(item.stateAt).takeIf { it.isNotEmpty() },
        archiveLabel(item),
        "на ПК".takeIf { item.cache == "cached" },
    ).joinToString(" · ")
}
