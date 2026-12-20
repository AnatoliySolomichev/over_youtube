package io.github.anatoliysolomichev.overyoutube.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import io.github.anatoliysolomichev.overyoutube.someday.Someday
import kotlinx.coroutines.launch

/**
 * «Посмотреть когда-нибудь»: отложенное вне ленты. Всё отсюда скачивается на
 * телефон по Wi-Fi и смотрится без интернета. Без связи список берётся из того,
 * что уже лежит на телефоне.
 */
@Composable
fun SomedayScreen(vm: FeedViewModel, onBack: () -> Unit, onOpenPlayer: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val progress by Someday.progress.collectAsStateWithLifecycle()
    val changed by Someday.changed.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var menuFor by remember { mutableStateOf<FeedItem?>(null) }
    var archiveFor by remember { mutableStateOf<FeedItem?>(null) }

    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) {
        vm.loadSomeday()
        Someday.schedule(context)
    }
    LaunchedEffect(Unit) {
        vm.events.collect { event ->
            if (event is FeedViewModel.Event.Message) {
                snackbar.currentSnackbarData?.dismiss()
                launch { snackbar.showSnackbar(event.text) }
            }
        }
    }

    val local = remember(changed) { Someday.all(context).associateBy { it.videoId } }
    val used = remember(changed, progress.isEmpty()) { Someday.usedBytes(context) }
    val offline = state.someday == null
    val items: List<FeedItem> = state.someday ?: local.values
        .filter { it.complete }
        .map { FeedItem(it.videoId, it.title, channelTitle = it.channelTitle, duration = it.duration, state = "someday") }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Back, contentDescription = "Назад") }
                },
                title = {
                    Column {
                        Text("Когда-нибудь")
                        Text(
                            (if (offline) "без связи — только скачанное · " else "${items.size} · ") +
                                "на телефоне ${humanBytes(used)} из ${humanBytes(Someday.LIMIT_BYTES)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { vm.loadSomeday(); Someday.schedule(context) }) {
                        Icon(Icons.Refresh, contentDescription = "Обновить")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (items.isEmpty()) {
                Text(
                    if (offline) "Без связи, а на телефоне ничего не скачано."
                    else "Здесь пусто.\n\nВ меню ролика — «Посмотреть когда-нибудь…»: " +
                        "ролик уйдёт сюда из ленты и скачается на телефон по Wi-Fi.",
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    itemsIndexed(items, key = { _, it -> it.videoId }) { _, item ->
                        VideoRow(
                            item = item,
                            fresh = false,
                            onClick = { menuFor = item },
                            onLongClick = { menuFor = item },
                            note = somedayNote(local[item.videoId], progress[item.videoId]),
                        )
                    }
                }
            }
            if (state.someday == null && local.isEmpty() && !offline) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            }
        }
    }

    menuFor?.let { item ->
        ItemMenu(
            item = item,
            onDismiss = { menuFor = null },
            onPlay = {
                // С этого ролика и дальше по списку: скачанное — без интернета.
                val start = items.indexOfFirst { it.videoId == item.videoId }.coerceAtLeast(0)
                PlayerController.play(context, items.drop(start))
                onOpenPlayer()
            },
            onOpen = { openInYouTube(context, item) },
            onShare = { shareVideo(context, item) },
            onArchive = { vm.prepareArchive(); archiveFor = item },
            onRestore = { vm.leaveSomeday(item, "new") },
            onMark = { vm.leaveSomeday(item, it) },
        )
    }

    archiveFor?.let { item ->
        ArchiveDialog(
            item = item,
            profiles = state.meta.profiles,
            defaultProfile = state.meta.defaultProfile,
            knownTags = state.tags.orEmpty(),
            onDismiss = { archiveFor = null },
            onConfirm = { comment, profile ->
                vm.archive(item, comment, profile)
                Someday.delete(context, item.videoId)
                archiveFor = null
            },
        )
    }
}

/** «на телефоне · 360p · 120 МБ», «качается 45%», «ждёт Wi-Fi», «не скачался: …». */
private fun somedayNote(meta: Someday.Meta?, progress: Someday.Progress?): String {
    val quality = meta?.quality?.let { if (it == "audio") "звук" else it } ?: "360p"
    return when {
        progress != null && progress.total > 0 ->
            "качается ${progress.done * 100 / progress.total}% · $quality"
        progress != null -> "качается · $quality"
        meta?.complete == true -> "на телефоне · $quality · ${humanBytes(meta.videoBytes + meta.audioBytes)}"
        meta?.error != null -> "не скачался: ${meta.error}"
        else -> "ждёт Wi-Fi · $quality"
    }
}
