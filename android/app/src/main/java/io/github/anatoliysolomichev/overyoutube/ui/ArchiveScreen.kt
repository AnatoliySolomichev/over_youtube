package io.github.anatoliysolomichev.overyoutube.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import io.github.anatoliysolomichev.overyoutube.data.ArchiveOverview
import io.github.anatoliysolomichev.overyoutube.data.ArchiveTask
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.data.Notice
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * «Архив»: что отправлено в архив и что с ним на ПК — ждёт, качается, скачано,
 * не вышло. Сверху — поиск по всему архиву: ссылка на ролик (есть ли он там и
 * что о нём записано) или слова из названия, заметки, тегов. Дальше — сам ПК:
 * на связи ли, сколько занято, подключён ли внешний диск, и «Перенести на
 * диск». Раньше это писал Telegram-бот. Нажатие на ролик — его заметка.
 * Не скачавшееся — «Повторить» (и «Повторить все»): снова в очередь ПК.
 *
 * initialQuery — ссылка, пришедшая через «Поделиться» → «Найти в архиве».
 */
@Composable
fun ArchiveScreen(vm: FeedViewModel, onBack: () -> Unit, initialQuery: String? = null) {
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var noteFor by remember { mutableStateOf<FeedItem?>(null) }
    var query by rememberSaveable(initialQuery) { mutableStateOf(initialQuery.orEmpty()) }

    BackHandler(onBack = onBack)
    LaunchedEffect(query) {
        // Набирают — ждём паузы, чтобы не спрашивать сервер на каждую букву.
        if (query.isNotBlank()) delay(350)
        vm.loadArchive(query)
    }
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
            val searching = query.isNotBlank()
            // Ответ сервера — на этот ли запрос? Иначе ждём, прежнее не показываем.
            val current = overview.query == query.trim().ifEmpty { null }
            // Повторять имеет смысл только последнее задание ролика (список —
            // сперва свежие): ролик, отправленный в архив заново, уже в работе.
            val retryable = overview.tasks.distinctBy { it.videoId }
                .filter { it.videoId != null && it.status in RETRYABLE }
            val retryIds = retryable.mapNotNull { it.videoId }
            val retryTaskIds = retryable.mapTo(HashSet()) { it.id }
            LazyColumn(Modifier.fillMaxSize()) {
                item(key = "search") {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text("Ссылка на ролик или слова") },
                        singleLine = true,
                        leadingIcon = { Icon(Icons.Search, contentDescription = null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { query = "" }) {
                                    Icon(Icons.Close, contentDescription = "Очистить")
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
                if (searching) {
                    item(key = "found") {
                        val link = "youtu" in query.lowercase() || "://" in query
                        Text(
                            when {
                                !current -> "Ищу…"
                                overview.tasks.isNotEmpty() -> "Найдено: ${overview.tasks.size}"
                                link -> "Этого ролика в архиве нет."
                                else -> "В архиве такого не нашлось."
                            },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                } else {
                    item(key = "pc") { PcCard(overview, onBackup = { vm.backup() }) }
                    if (current && retryIds.size > 1) {
                        item(key = "retry-all") {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "Не скачалось: ${retryIds.size}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.weight(1f),
                                )
                                Button(onClick = { vm.retryArchive(retryIds) }) { Text("Повторить все") }
                            }
                        }
                    }
                    items(overview.notices, key = { "notice-" + it.id }) { notice ->
                        val id = notice.videoId?.takeIf { notice.kind == "failed" && it in retryIds }
                        NoticeRow(notice, onRetry = id?.let { { vm.retryArchive(listOf(it)) } })
                    }
                }
                if (!searching && current && overview.tasks.isEmpty()) {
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
                items(if (current) overview.tasks else emptyList(), key = { "task-" + it.id }) { task ->
                    TaskRow(
                        task,
                        onClick = task.videoId?.let { { noteFor = task.asItem(); vm.prepareArchive() } },
                        onRetry = task.videoId?.takeIf { task.id in retryTaskIds }
                            ?.let { id -> { vm.retryArchive(listOf(id)) } },
                    )
                }
            }
        }
    }

    noteFor?.let { item -> ArchiveDialogFor(vm, item) { noteFor = null } }
}

/** Что можно повторить: не скачалось или пропущено. */
private val RETRYABLE = setOf("failed", "skipped")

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

/** Красная плашка «Не скачалось …»; onRetry — с кнопкой «Повторить». */
@Composable
private fun NoticeRow(notice: Notice, onRetry: (() -> Unit)? = null) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(start = 12.dp, top = 12.dp, end = 12.dp, bottom = if (onRetry != null) 4.dp else 12.dp)) {
            Text(notice.text, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    relativeTime(notice.at),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
                if (onRetry != null) TextButton(onClick = onRetry) { Text("Повторить") }
            }
        }
    }
}

/**
 * Ролик в архиве: картинка, как в ленте, — по ней его и узнают, — что с ним на
 * ПК, заметка с тегами. onRetry — не скачался: кнопка «Повторить».
 */
@Composable
private fun TaskRow(task: ArchiveTask, onClick: (() -> Unit)?, onRetry: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    val failed = task.status == "failed"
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
    val statusLine = listOfNotNull(status, quality).joinToString(" · ")
    Column(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row {
            if (task.videoId != null) {
                TaskThumbnail(task.videoId, task.duration)
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    task.title.ifEmpty { task.url },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (task.channelTitle.isNotEmpty()) {
                    Text(
                        task.channelTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // Причина неудачи длинная — ей место ниже, во всю ширину.
                if (!failed) {
                    Text(statusLine, style = MaterialTheme.typography.labelMedium, color = colors.primary)
                }
            }
        }
        if (failed || onRetry != null) {
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (failed) statusLine else "",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.error,
                    modifier = Modifier.weight(1f),
                )
                if (onRetry != null) TextButton(onClick = onRetry) { Text("Повторить") }
            }
        }
        if (task.comment.isNotEmpty() || task.tags.isNotEmpty()) Spacer(Modifier.height(4.dp))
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

/** Картинка ролика с длительностью в углу — того же размера, что в ленте. */
@Composable
private fun TaskThumbnail(videoId: String, duration: Int?) {
    Box(
        Modifier.width(160.dp).aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        AsyncImage(
            model = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        duration?.takeIf { it > 0 }?.let {
            Tag(clock(it.toDouble()), Modifier.align(Alignment.BottomEnd).padding(4.dp))
        }
    }
}
