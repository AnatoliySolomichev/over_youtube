package io.github.anatoliysolomichev.overyoutube.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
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
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.player.PlayerController
import kotlinx.coroutines.launch

/**
 * История: что недавно посмотрел или отметил, сперва последнее. Отсюда можно
 * решить уже после просмотра — в архив или вернуть в ленту, — в том числе про
 * Shorts и ролики, которых нет на ПК: из ленты они уходят сразу.
 */
@Composable
fun HistoryScreen(vm: FeedViewModel, onBack: () -> Unit, onOpenPlayer: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var menuFor by remember { mutableStateOf<FeedItem?>(null) }
    var archiveFor by remember { mutableStateOf<FeedItem?>(null) }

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
                    items(history, key = { it.videoId }) { item ->
                        VideoRow(
                            item = item,
                            fresh = false,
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
        val archived = item.state == "archived"
        ItemMenu(
            item = item,
            onDismiss = { menuFor = null },
            onPlay = {
                PlayerController.play(context, listOf(item))
                onOpenPlayer()
            },
            onOpen = { openInYouTube(context, item) },
            onShare = { shareVideo(context, item) },
            onArchive = if (archived) null else ({ vm.prepareArchive(); archiveFor = item }),
            onDeletePc = if (item.cache == "cached") ({ vm.deleteFromPc(item) }) else null,
            // Отправленное в архив уже в очереди на ПК — назад в ленту его не вернуть.
            onRestore = if (archived) null else ({ vm.restore(item) }),
        )
    }

    archiveFor?.let { item ->
        ArchiveDialog(
            item = item,
            profiles = state.meta.profiles,
            defaultProfile = state.meta.defaultProfile,
            knownTags = state.tags.orEmpty(),
            onDismiss = { archiveFor = null },
            onConfirm = { comment, profile -> vm.archive(item, comment, profile); archiveFor = null },
        )
    }
}

/** «просмотрено · 5 мин назад · на ПК». */
private fun historyNote(item: FeedItem): String {
    val state = when (item.state) {
        "watched" -> "просмотрено"
        "dismissed" -> "удалено"
        "archived" -> "в архиве"
        else -> item.state
    }
    val whenText = relativeTime(item.stateAt).takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
    val onPc = if (item.cache == "cached") " · на ПК" else ""
    return "$state$whenText$onPc"
}
