package io.github.anatoliysolomichev.overyoutube.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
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
import kotlinx.coroutines.launch

/**
 * «На ПК»: всё, что лента скачала на домашний ПК. Само оттуда ничего не
 * удаляется — по каждому ролику решаешь сам: в архив или удалить. Сверху то,
 * что уже просмотрено и ждёт решения.
 */
@Composable
fun PcScreen(vm: FeedViewModel, onBack: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var menuFor by remember { mutableStateOf<FeedItem?>(null) }
    var archiveFor by remember { mutableStateOf<FeedItem?>(null) }

    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { vm.refreshPc() }
    LaunchedEffect(Unit) {
        vm.events.collect { event ->
            if (event is FeedViewModel.Event.Message) {
                snackbar.currentSnackbarData?.dismiss()
                launch { snackbar.showSnackbar(event.text) }
            }
        }
    }

    val pc = state.pc
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Back, contentDescription = "Назад") }
                },
                title = {
                    Column {
                        Text("На ПК")
                        if (pc != null) {
                            Text(
                                "${pc.count} · ${humanBytes(pc.bytes)} · ждут решения: ${pc.undecided}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { vm.refreshPc() }) {
                        Icon(Icons.Refresh, contentDescription = "Обновить")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                pc == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                pc.items.isEmpty() -> Text(
                    "На ПК пока ничего нет.\n\nНепросмотренное из ленты качается туда " +
                        "само, когда ПК включён, — по одному ролику.",
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                )
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    val open = { item: FeedItem -> menuFor = item }
                    section("Ждут решения", pc.items.filter { it.state == "watched" || it.state == "dismissed" }, open)
                    section("Ушли в архив — копия удалится сама", pc.items.filter { it.state == "archived" }, open)
                    section("Ещё не смотрел", pc.items.filter { it.state == "new" || it.state == "started" }, open)
                }
            }
        }
    }

    menuFor?.let { item ->
        ItemMenu(
            item = item,
            onDismiss = { menuFor = null },
            onOpen = { openInYouTube(context, item) },
            onShare = { shareVideo(context, item) },
            onArchive = { vm.prepareArchive(); archiveFor = item },
            onDeletePc = if (item.cache == "cached") ({ vm.deleteFromPc(item) }) else null,
        )
    }

    archiveFor?.let { item ->
        ArchiveDialog(
            item = item,
            profiles = state.meta.profiles,
            defaultProfile = state.meta.defaultProfile,
            onDismiss = { archiveFor = null },
            onConfirm = { comment, profile -> vm.archive(item, comment, profile); archiveFor = null },
        )
    }
}

private fun LazyListScope.section(title: String, list: List<FeedItem>, open: (FeedItem) -> Unit) {
    if (list.isEmpty()) return
    item(key = "header-$title") {
        Text(
            "$title · ${list.size}",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
        )
    }
    items(list, key = { it.videoId }) { item ->
        // Здесь главное — решить, поэтому нажатие сразу открывает меню.
        VideoRow(
            item = item,
            fresh = false,
            onClick = { open(item) },
            onLongClick = { open(item) },
            note = pcNote(item),
        )
    }
}

private fun pcNote(item: FeedItem): String {
    val state = when (item.state) {
        "watched" -> "просмотрено"
        "dismissed" -> "не интересно"
        "archived" -> "в архиве"
        "started" -> "начат"
        else -> "не смотрел"
    }
    val size = item.cacheBytes?.let { " · ${humanBytes(it)}" }.orEmpty()
    return if (item.cache == "delete") "$state · удаляется" else "$state$size"
}
