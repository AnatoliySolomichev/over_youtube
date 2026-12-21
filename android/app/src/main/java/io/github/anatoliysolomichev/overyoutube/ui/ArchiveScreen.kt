package io.github.anatoliysolomichev.overyoutube.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.anatoliysolomichev.overyoutube.data.ArchiveOverview
import io.github.anatoliysolomichev.overyoutube.data.ArchiveTask
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.data.Notice
import kotlinx.coroutines.launch

/**
 * «Архив»: что отправлено в архив и что с ним на ПК — ждёт, качается, скачано,
 * не вышло. Сверху — сам ПК: на связи ли, сколько занято, подключён ли внешний
 * диск, и «Перенести на диск». Раньше это писал Telegram-бот. Нажатие на ролик —
 * его заметка: поправить, дописать теги.
 */
@Composable
fun ArchiveScreen(vm: FeedViewModel, onBack: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var noteFor by remember { mutableStateOf<FeedItem?>(null) }

    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { vm.loadArchive() }
    LaunchedEffect(Unit) {
        vm.events.collect { event ->
            if (event is FeedViewModel.Event.Message) {
                snackbar.currentSnackbarData?.dismiss()
                launch { snackbar.showSnackbar(event.text) }
            }
        }
    }

    val overview = state.archive
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Back, contentDescription = "Назад") }
                },
                title = {
                    Column {
                        Text("Архив")
                        if (overview != null) {
                            Text(
                                if (overview.pending > 0) "ждут ПК: ${overview.pending}" else "очередь пуста",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { vm.loadArchive() }) {
                        Icon(Icons.Refresh, contentDescription = "Обновить")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (overview == null) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
                return@Box
            }
            LazyColumn(Modifier.fillMaxSize()) {
                item(key = "pc") { PcCard(overview, onBackup = { vm.backup() }) }
                items(overview.notices, key = { "notice-" + it.id }) { NoticeRow(it) }
                if (overview.tasks.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            "Здесь будет то, что отправишь в архив: «В архив…» у ролика в ленте, " +
                                "в истории или в плеере.",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(24.dp),
                        )
                    }
                }
                items(overview.tasks, key = { "task-" + it.id }) { task ->
                    TaskRow(task, onClick = task.videoId?.let { { noteFor = task.asItem(); vm.prepareArchive() } })
                }
            }
        }
    }

    noteFor?.let { item -> ArchiveDialogFor(vm, item) { noteFor = null } }
}

/** Задание как ролик — для диалога заметки. */
private fun ArchiveTask.asItem() = FeedItem(
    videoId = videoId.orEmpty(),
    title = title.ifEmpty { videoId },
    channelTitle = channelTitle,
    duration = duration,
    state = "watched",
    archive = status,
    archiveProfile = profile,
    archiveError = error,
)

@Composable
private fun PcCard(overview: ArchiveOverview, onBackup: () -> Unit) {
    val pc = overview.pc
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(12.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val seen = relativeTime(pc.seenAt).takeIf { it.isNotEmpty() }
            Text(
                if (pc.online) "ПК на связи" else "ПК не в сети" + (seen?.let { " · был $it" } ?: ""),
                style = MaterialTheme.typography.titleMedium,
            )
            if (pc.bufferLimit > 0) {
                val share = pc.bufferUsed.toFloat() / pc.bufferLimit
                Text(
                    "Архив на ПК: ${humanBytes(pc.bufferUsed)} из ${humanBytes(pc.bufferLimit)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                LinearProgressIndicator(
                    progress = { share.coerceIn(0f, 1f) },
                    color = if (share * 100 >= overview.warnAtPercent) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                )
            }
            Text(
                "Ждут переноса на диск: ${pc.waiting} · всего в архиве: ${pc.videos}, ${humanBytes(pc.totalBytes)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Внешний диск " + (if (pc.archiveConnected) "подключён" else "не подключён") +
                    (if (pc.online) "" else " (при последней связи)"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Button(onClick = onBackup, enabled = !pc.backupPending) {
                Text(if (pc.backupPending) "Перенос поручен — ждёт ПК" else "Перенести на диск")
            }
        }
    }
}

@Composable
private fun NoticeRow(notice: Notice) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(notice.text, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer)
            relativeTime(notice.at).takeIf { it.isNotEmpty() }?.let {
                Text(it, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}

/** Ролик в архиве: что с ним на ПК, заметка с тегами. */
@Composable
private fun TaskRow(task: ArchiveTask, onClick: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            task.title.ifEmpty { task.url },
            style = MaterialTheme.typography.titleSmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (task.channelTitle.isNotEmpty()) {
            Text(task.channelTitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        val quality = task.profile?.let(::profileLabel)
        val status = when (task.status) {
            "pending" -> "ждёт ПК"
            "running" -> "качается на ПК"
            "done" -> listOfNotNull("скачано", task.bytes?.takeIf { it > 0 }?.let(::humanBytes),
                relativeTime(task.finishedAt).takeIf { it.isNotEmpty() }).joinToString(" · ")
            "failed" -> "не скачалось" + (task.error?.let { ": ${it.take(160)}" } ?: "")
            "skipped" -> "пропущено"
            else -> task.status
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                listOfNotNull(status, quality).joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = if (task.status == "failed") colors.error else colors.primary,
            )
        }
        if (task.comment.isNotEmpty()) {
            Text(task.comment, style = MaterialTheme.typography.bodySmall, maxLines = 3,
                overflow = TextOverflow.Ellipsis)
        }
        if (task.tags.isNotEmpty()) {
            Text(task.tags.joinToString(" ") { "#$it" }, style = MaterialTheme.typography.bodySmall,
                color = colors.primary)
        }
    }
    HorizontalDivider()
}
