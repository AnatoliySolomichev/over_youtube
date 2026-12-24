package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.SwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.local.LocalRefresher
import io.github.anatoliysolomichev.overyoutube.player.PlayerController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun FeedScreen(
    vm: FeedViewModel = viewModel(),
    transfer: TransferViewModel = viewModel(),
    onOpenPc: () -> Unit = {},
    onOpenPlayer: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
    onOpenSomeday: () -> Unit = {},
    onOpenTags: () -> Unit = {},
    onOpenArchive: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenChannels: () -> Unit = {},
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var menuFor by remember { mutableStateOf<FeedItem?>(null) }
    var confirmOlder by remember { mutableStateOf<FeedItem?>(null) }
    var archiveFor by remember { mutableStateOf<FeedItem?>(null) }
    var somedayFor by remember { mutableStateOf<FeedItem?>(null) }
    var overflow by remember { mutableStateOf(false) }

    // Свежая лента при каждом возвращении в приложение. И подписки — для
    // «Подписаться / Отписаться» в меню ролика: подписаться могли и из YouTube,
    // через «Поделиться».
    LifecycleResumeEffect(Unit) {
        vm.load()
        vm.loadChannels()
        onPauseOrDispose { }
    }

    LaunchedEffect(Unit) {
        vm.events.collect { event ->
            if (event is FeedViewModel.Event.Restored) {
                // Список держит позицию, поэтому вернувшийся ролик часто встаёт за
                // нижним краем экрана. Показываем его, если он не виден.
                launch {
                    delay(100) // дать списку перерисоваться
                    val index = vm.state.value.items.asReversed().indexOfFirst { it.videoId == event.videoId }
                    // Список перевёрнут: «первый видимый» — нижний. Всё, что до него, —
                    // за нижним краем; он сам может выглядывать лишь краешком.
                    val first = listState.firstVisibleItemIndex
                    val hidden = index < first || (index == first && listState.firstVisibleItemScrollOffset > 0)
                    if (index >= 0 && hidden) listState.animateScrollToItem(index)
                }
                return@collect
            }
            // Новое сообщение сменяет прежнее, а не ждёт в очереди.
            snackbar.currentSnackbarData?.dismiss()
            launch {
                when (event) {
                    is FeedViewModel.Event.Marked -> {
                        // 10 секунд: четырёх не хватает, если смахиваешь несколько подряд.
                        val result = snackbar.showSnackbar(
                            // Удалённое уходит в историю; копия на ПК стирается сразу.
                            message = if (event.item.cache == "cached") "Удалено · и копия с ПК" else "Удалено",
                            actionLabel = "Отменить",
                            duration = SnackbarDuration.Long,
                        )
                        if (result == SnackbarResult.ActionPerformed) vm.undo(event.item)
                    }
                    is FeedViewModel.Event.Notify -> {
                        val more = if (event.more > 0) " (и ещё ${event.more})" else ""
                        val result = snackbar.showSnackbar(
                            message = event.notice.text + more,
                            actionLabel = "Архив",
                            withDismissAction = true,
                            duration = SnackbarDuration.Indefinite,
                        )
                        if (result == SnackbarResult.ActionPerformed) onOpenArchive()
                    }
                    is FeedViewModel.Event.Message -> snackbar.showSnackbar(event.text)
                    is FeedViewModel.Event.Unsubscribed -> {
                        val result = snackbar.showSnackbar(
                            "Отписался: ${event.channel.title.ifEmpty { event.channel.channelId }}",
                            actionLabel = "Вернуть",
                            duration = SnackbarDuration.Long,
                        )
                        if (result == SnackbarResult.ActionPerformed) {
                            vm.subscribe(event.channel.channelId, event.channel.title)
                        }
                    }
                    is FeedViewModel.Event.Restored -> Unit
                }
            }
        }
    }

    // Смотрится снизу вверх: внизу экрана — самый старый непросмотренный. reverseLayout
    // прижимает список к низу, поэтому новое, приходящее сверху, ничего не сдвигает.
    val bottomUp = remember(state.items) { state.items.asReversed() }
    val player by PlayerController.state.collectAsStateWithLifecycle()

    // Свой плеер: с нажатого ролика и дальше вверх по ленте, один за другим.
    val play: (FeedItem) -> Unit = { item ->
        val start = bottomUp.indexOfFirst { it.videoId == item.videoId }.coerceAtLeast(0)
        PlayerController.play(context, bottomUp.drop(start))
        onOpenPlayer()
    }

    // Без сервера первый запуск — пустая лента без подписок: вместо неё — с чего начать.
    val serverless by AppSettings.serverless.collectAsStateWithLifecycle()
    val progress by LocalRefresher.progress.collectAsStateWithLifecycle()
    val empty = state.items.isEmpty()
    val loading = state.loading || (serverless && empty && state.channels == null)
    val firstStart = !loading && serverless && empty && state.channels?.isEmpty() == true && !state.gathering
    val gathering = !loading && (state.gathering || (serverless && empty && !firstStart && progress != null))

    // Новые ролики, попавшие на экран, считаются увиденными — плашка «↑ N новых» тает.
    LaunchedEffect(listState, state.fresh.isNotEmpty()) {
        if (state.fresh.isEmpty()) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.map { it.key } }
            .collect { keys -> keys.forEach { key -> (key as? String)?.let(vm::seen) } }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    // Ленты ещё нет — и считать в ней нечего: одно название.
                    if (firstStart || gathering) Text("over_youtube")
                    else Column {
                        Text("Лента")
                        Text(
                            state.error ?: if (loading) "" else "непросмотренных: ${state.items.size}",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (state.error != null) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                actions = {
                    // Лента на ПК больше не качается: кнопка — пока там что-то лежит.
                    state.pc?.takeIf { it.count > 0 }?.let { pc ->
                        TextButton(onClick = onOpenPc) {
                            Text(if (pc.undecided > 0) "ПК · ${pc.undecided}" else "ПК")
                        }
                    }
                    IconButton(onClick = onOpenSomeday) {
                        Icon(Icons.Download, contentDescription = "Загрузки")
                    }
                    IconButton(onClick = onOpenHistory) {
                        Icon(Icons.History, contentDescription = "История")
                    }
                    Box {
                        IconButton(onClick = { overflow = true }) {
                            Icon(Icons.More, contentDescription = "Ещё")
                        }
                        DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                            DropdownMenuItem(
                                text = { Text("Обновить ленту") },
                                leadingIcon = { Icon(Icons.Refresh, contentDescription = null) },
                                onClick = { overflow = false; vm.load(pulled = true) },
                            )
                            // Теги — только для заметок архива: без него ни того, ни другого.
                            if (AppSettings.hasArchive) {
                                DropdownMenuItem(
                                    text = { Text("Архив") },
                                    leadingIcon = { Icon(Icons.Archive, contentDescription = null) },
                                    onClick = { overflow = false; onOpenArchive() },
                                )
                                DropdownMenuItem(
                                    text = { Text("Теги") },
                                    leadingIcon = { Icon(Icons.Tag, contentDescription = null) },
                                    onClick = { overflow = false; onOpenTags() },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Подписки") },
                                leadingIcon = { Icon(Icons.Check, contentDescription = null) },
                                onClick = { overflow = false; onOpenChannels() },
                            )
                            DropdownMenuItem(
                                text = { Text("Настройки") },
                                leadingIcon = { Icon(Icons.Settings, contentDescription = null) },
                                onClick = { overflow = false; onOpenSettings() },
                            )
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = { vm.load(pulled = true) },
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
            when {
                loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                gathering -> Gathering(progress, first = state.gathering)
                firstStart -> FirstStart(transfer, onAddChannel = onOpenChannels)
                empty -> EmptyFeed(state.error, serverless, channels = state.channels?.size ?: 0)
                else -> LazyColumn(
                    state = listState,
                    reverseLayout = true,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    items(bottomUp, key = { it.videoId }) { item ->
                        SwipeToRemove(
                            onRemove = { vm.mark(item) },
                            modifier = Modifier.animateItem(),
                        ) {
                            VideoRow(
                                item = item,
                                fresh = item.videoId in state.fresh,
                                playing = item.videoId == player.current?.videoId,
                                onClick = { play(item) },
                                onLongClick = { menuFor = item },
                            )
                        }
                    }
                }
            }

            if (state.fresh.isNotEmpty() && !empty && !gathering) {
                FreshPill(
                    count = state.fresh.size,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                ) {
                    val target = bottomUp.indexOfFirst { it.videoId in state.fresh }
                    if (target >= 0) scope.launch { listState.animateScrollToItem(target) }
                    vm.clearFresh()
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
            onSomeday = { somedayFor = item },
            onRemove = { vm.mark(item) },
            onMove = { vm.move(item, it) },
            onRemoveOlder = { confirmOlder = item },
            channel = channelAction(vm, state, item),
        )
    }

    archiveFor?.let { item -> ArchiveDialogFor(vm, item) { archiveFor = null } }

    somedayFor?.let { item ->
        SomedayDialog(
            item = item,
            onDismiss = { somedayFor = null },
            onConfirm = { quality -> vm.toSomeday(item, quality); somedayFor = null },
        )
    }

    confirmOlder?.let { item ->
        // В ленте снизу вверх всё, что ниже ролика, — это элементы до него.
        val below = bottomUp.indexOfFirst { it.videoId == item.videoId }.coerceAtLeast(0)
        AlertDialog(
            onDismissRequest = { confirmOlder = null },
            title = { Text("Удалить всё ниже?") },
            text = { Text("Роликов ниже этого: $below. Они уйдут в историю; разом вернуть их не получится.") },
            confirmButton = {
                TextButton(onClick = { vm.markOlder(item); confirmOlder = null }) { Text("Удалить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmOlder = null }) { Text("Не надо") }
            },
        )
    }
}

/** Лента пуста, каналы проверяются: видно ход, а не растущий список. first — подписки
 *  только что перенесли. */
@Composable
private fun Gathering(progress: LocalRefresher.Progress?, first: Boolean) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(if (first) "Собираю ленту" else "Проверяю каналы", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(16.dp))
        val bar = Modifier.fillMaxWidth()
        if (progress == null) LinearProgressIndicator(bar)
        else LinearProgressIndicator(progress = { progress.done.toFloat() / progress.total }, modifier = bar)
        Spacer(Modifier.height(12.dp))
        Text(
            listOfNotNull(
                progress?.let { "Проверено каналов: ${it.done} из ${it.total}." },
                ("В ленту встанут ролики за последнюю неделю. Смотрится она снизу вверх: " +
                    "внизу самые старые, новое добавляется сверху.").takeIf { first },
            ).joinToString("\n\n"),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EmptyFeed(error: String?, serverless: Boolean, channels: Int) {
    val trouble by LocalRefresher.trouble.collectAsStateWithLifecycle()
    // Прокручиваемый, иначе «потянуть, чтобы обновить» на пустом экране не сработает.
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = when {
                error != null -> "$error\n\nПотяни вниз, чтобы повторить."
                !serverless -> "В ленте пусто.\n\nПодписки появятся после импорта из Google Takeout. " +
                    "А любой ролик можно добавить из YouTube: «Поделиться» → over_youtube."
                trouble == LocalRefresher.Trouble.OFFLINE -> "Каналов в подписках: $channels. Проверить их не вышло: " +
                    "нет связи с YouTube.\n\nПотяни вниз, чтобы попробовать ещё раз."
                trouble == LocalRefresher.Trouble.REFUSED -> "Каналов в подписках: $channels, но YouTube не ответил " +
                    "ни по одному.\n\nПотяни вниз, чтобы попробовать ещё раз, или загляни позже."
                else -> "Новых роликов нет.\n\nВыйдут — появятся здесь сами. Потяни вниз, чтобы проверить каналы сейчас."
            },
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Свайп в любую сторону — «Удалить»: ролик уходит из ленты в историю, оттуда
 * его можно вернуть (и сразу — «Отменить»). «Просмотрено» отдельно не нужно
 * (решено 21.12.2026): досмотренный до конца ролик отмечается сам.
 */
@Composable
private fun SwipeToRemove(
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    // remember, а не rememberSwipeToDismissBoxState: тот сохраняет состояние по ключу
    // строки, и ролик, вернувшийся в ленту по «Отменить», приезжал уже смахнутым — и
    // тут же отмечался заново. Порог — 40% ширины, чтобы не смахнуть, листая.
    val state = remember {
        SwipeToDismissBoxState(SwipeToDismissBoxValue.Settled, positionalThreshold = { it * 0.4f })
    }
    SwipeToDismissBox(
        state = state,
        modifier = modifier,
        backgroundContent = {
            when (state.dismissDirection) {
                SwipeToDismissBoxValue.StartToEnd ->
                    SwipeHint(Color(0xFF5F6368), Icons.Close, "Удалить", Alignment.CenterStart)
                SwipeToDismissBoxValue.EndToStart ->
                    SwipeHint(Color(0xFF5F6368), Icons.Close, "Удалить", Alignment.CenterEnd)
                SwipeToDismissBoxValue.Settled -> Unit
            }
        },
        onDismiss = { value -> if (value != SwipeToDismissBoxValue.Settled) onRemove() },
    ) {
        content()
    }
}

@Composable
internal fun SwipeHint(color: Color, icon: ImageVector, label: String, alignment: Alignment) {
    Box(
        Modifier.fillMaxSize().background(color).padding(horizontal = 24.dp),
        contentAlignment = alignment,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = Color.White)
            Spacer(Modifier.width(8.dp))
            Text(label, color = Color.White, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
internal fun VideoRow(
    item: FeedItem,
    fresh: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    /** Вместо даты — например, «просмотрено · 312 МБ» на экране «На ПК». */
    note: String? = null,
    /** Этот ролик сейчас в плеере — строка выделена. */
    playing: Boolean = false,
) {
    // Непрозрачный фон: под строкой лежит подсказка свайпа. Играющий ролик —
    // с лёгкой подкраской: текст на ней читается как обычно.
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surface) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(if (playing) colors.primary.copy(alpha = 0.12f) else Color.Transparent)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Box(
                Modifier
                    .width(160.dp)
                    .aspectRatio(16f / 9f)
                    .then(
                        if (playing) Modifier.border(3.dp, colors.primary, RoundedCornerShape(10.dp))
                        else Modifier
                    )
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.surfaceVariant),
            ) {
                AsyncImage(
                    model = item.thumbnail.ifEmpty { "https://i.ytimg.com/vi/${item.videoId}/hqdefault.jpg" },
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                when {
                    playing -> Tag("▶ играет", Modifier.align(Alignment.TopStart).padding(4.dp))
                    item.isShort -> Tag("Shorts", Modifier.align(Alignment.TopStart).padding(4.dp))
                }
                when (item.cache) {
                    "cached" -> Tag("на ПК", Modifier.align(Alignment.TopEnd).padding(4.dp))
                    "delete" -> Tag("удаляется", Modifier.align(Alignment.TopEnd).padding(4.dp))
                }
                // Сколько идёт ролик и где остановился — как у YouTube: время в углу,
                // внизу полоска во всю ширину, просмотренная часть — красная.
                val duration = item.duration?.takeIf { it > 0 }
                val watched = item.position > 5
                val time = when {
                    duration != null && watched -> clockPair(item.position, duration.toDouble())
                    duration != null -> clock(duration.toDouble())
                    watched -> "▶ ${clock(item.position)}"
                    else -> null
                }
                val barOf = duration?.takeIf { watched }
                time?.let {
                    Tag(it, Modifier.align(Alignment.BottomEnd)
                        .padding(start = 4.dp, end = 4.dp, bottom = if (barOf != null) 8.dp else 4.dp))
                }
                barOf?.let { WatchedBar(item.position / it, Modifier.align(Alignment.BottomStart)) }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    item.title?.ifBlank { null } ?: "Ролик ${item.videoId}",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    item.channelTitle.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (fresh) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(colors.primary))
                        Spacer(Modifier.width(5.dp))
                    }
                    Text(
                        note ?: relativeTime(item.publishedAt),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                // В архив отправлен — видно сразу; note истории говорит это сама.
                if (note == null) {
                    archiveLabel(item)?.let { label ->
                        Text(
                            label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (item.archive == "failed") colors.error else colors.primary,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Сколько ролика просмотрено — как у YouTube: серая полоска во всю ширину
 * обложки, просмотренная часть красная. Чуть-чуть просмотренного всё равно
 * видно: красного не меньше 8 dp — иначе его съедает скругление угла.
 */
@Composable
internal fun WatchedBar(fraction: Double, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth().height(4.dp).background(Color(0x99AAAAAA)),
    ) {
        Box(
            Modifier.fillMaxHeight()
                .widthIn(min = 8.dp)
                .fillMaxWidth(fraction.toFloat().coerceIn(0f, 1f))
                .background(YOUTUBE_RED),
        )
    }
}

@Composable
internal fun Tag(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
        color = Color.White,
        style = MaterialTheme.typography.labelSmall,
    )
}

@Composable
private fun FreshPill(count: Int, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val word = if (count % 10 == 1 && count % 100 != 11) "новый" else "новых"
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary,
        shadowElevation = 4.dp,
        modifier = modifier,
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.ArrowUp, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("$count $word", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
internal fun ItemMenu(
    item: FeedItem,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    /** «В архив…» или «Заметка…»; архиву негде лежать — пункта нет. */
    onArchive: () -> Unit,
    /** Только если ролик лежит на ПК. */
    onDeletePc: (() -> Unit)? = null,
    /** Своим плеером — там, где нажатие на ролик открывает меню. */
    onPlay: (() -> Unit)? = null,
    /** История: снова непросмотренный, в ленту. */
    onRestore: (() -> Unit)? = null,
    /** «Скачать на телефон…» — в «Загрузки». */
    onSomeday: (() -> Unit)? = null,
    /** Похожие: поставить в ленту наверх. */
    onAddToFeed: (() -> Unit)? = null,
    /** «Удалить» — в историю (из ленты, из «Загрузок»). */
    onRemove: (() -> Unit)? = null,
    /** «Подписаться на канал» или «Отписаться от канала». */
    channel: Pair<String, () -> Unit>? = null,
    // Пункты ленты; на экране «На ПК» их нет.
    onMove: ((Int?) -> Unit)? = null,
    onRemoveOlder: (() -> Unit)? = null,
) {
    // Любой пункт закрывает меню.
    fun then(action: () -> Unit): () -> Unit = { onDismiss(); action() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.padding(bottom = 16.dp)) {
            Text(
                item.title.orEmpty(),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            if (onPlay != null) MenuEntry(Icons.Play, "Смотреть", then(onPlay))
            if (onAddToFeed != null) MenuEntry(Icons.ArrowUp, "В ленту наверх", then(onAddToFeed))
            if (onSomeday != null) MenuEntry(Icons.Download, "Скачать на телефон…", then(onSomeday))
            MenuEntry(Icons.Play, "Открыть в YouTube", then(onOpen))
            if (onMove != null) {
                MenuEntry(Icons.ArrowUp, "Отложить в самый верх", then { onMove(null) })
                Row(
                    Modifier.fillMaxWidth().padding(start = 64.dp, end = 16.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("на", style = MaterialTheme.typography.bodyLarge)
                    for (n in listOf(3, 5, 10, 20)) {
                        OutlinedButton(
                            onClick = then { onMove(n) },
                            contentPadding = PaddingValues(horizontal = 14.dp),
                        ) { Text("$n") }
                    }
                }
            }
            if (AppSettings.hasArchive) {
                MenuEntry(Icons.Archive, if (item.inArchive) "Заметка…" else "В архив…", then(onArchive))
            }
            if (onDeletePc != null) MenuEntry(Icons.Trash, "Удалить с ПК", then(onDeletePc))
            if (onRestore != null) MenuEntry(Icons.ArrowUp, "Вернуть в ленту", then(onRestore))
            if (onRemove != null) MenuEntry(Icons.Close, "Удалить", then(onRemove))
            if (onRemoveOlder != null) MenuEntry(Icons.Close, "Удалить всё ниже", then(onRemoveOlder))
            channel?.let { (label, action) -> MenuEntry(Icons.Check, label, then(action)) }
            MenuEntry(Icons.Share, "Поделиться", then(onShare))
        }
    }
}

/** Подписан на канал ролика — «Отписаться», нет — «Подписаться»; канал не
 *  известен — ничего. */
internal fun channelAction(vm: FeedViewModel, state: FeedViewModel.UiState, item: FeedItem): Pair<String, () -> Unit>? {
    val id = item.channelId?.takeIf { it.startsWith("UC") } ?: return null
    val name = item.channelTitle.orEmpty()
    if (state.channels == null) return null
    return if (id in state.subscribed) {
        "Отписаться от канала ${name.ifEmpty { "" }}".trim() to {
            vm.unsubscribe(state.channels.first { it.channelId == id })
        }
    } else {
        "Подписаться на канал ${name.ifEmpty { "" }}".trim() to { vm.subscribe(id, name) }
    }
}

@Composable
internal fun MenuEntry(icon: ImageVector, text: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}
