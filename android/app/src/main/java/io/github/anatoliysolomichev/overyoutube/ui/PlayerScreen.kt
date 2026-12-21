package io.github.anatoliysolomichev.overyoutube.ui

import android.Manifest
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.provider.Settings
import android.view.OrientationEventListener
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.player.PlayerController
import kotlinx.coroutines.delay

private val SPEEDS = listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 3.5f, 4f)

/** Красная полоска просмотра — как у YouTube. */
internal val YOUTUBE_RED = Color(0xFFFF0033)

@Composable
fun PlayerScreen(vm: FeedViewModel, onBack: () -> Unit, onArchive: (FeedItem) -> Unit) {
    val state by PlayerController.state.collectAsStateWithLifecycle()
    var relatedFor by remember { mutableStateOf<FeedItem?>(null) }
    var somedayFor by remember { mutableStateOf<FeedItem?>(null) }
    val context = LocalContext.current
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val vertical = (state.videoAspect ?: (16f / 9f)) < 1f

    // Во весь экран — кнопкой плеера; с автоповоротом — ещё и поворотом телефона.
    // remember, а не rememberSaveable: зашёл в плеер, держа телефон боком, —
    // сразу во весь экран, что бы ни было в прошлый раз.
    var fullscreen by remember { mutableStateOf(landscape) }
    var wasLandscape by remember { mutableStateOf(landscape) }
    LaunchedEffect(landscape) {
        if (landscape != wasLandscape) {
            // Положил телефон боком — во весь экран; поднял обратно — выход.
            // Вертикальный ролик и стоймя смотрится во весь экран: его не трогаем.
            if (landscape) fullscreen = true else if (!vertical) fullscreen = false
            wasLandscape = landscape
        }
    }
    FullscreenEffect(fullscreen, vertical)
    BackHandler(onBack = onBack)
    BackHandler(enabled = fullscreen) { fullscreen = false }

    // Android 13+: без разрешения на уведомления кнопок в шторке и на экране
    // блокировки может не быть. Спрашиваем один раз — когда плеер впервые нужен.
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // Пропущенная реклама: плашка на несколько секунд, с «Вернуть».
    state.skipped?.let { skipped ->
        LaunchedEffect(skipped) {
            delay(7_000)
            PlayerController.clearSkipped(skipped)
        }
    }

    if (fullscreen) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            VideoSurface(Modifier.fillMaxSize(), controls = true, keepScreenOn = true,
                fullscreen = true, onFullscreen = { fullscreen = it })
            SkipNotice(state.skipped, Modifier.align(Alignment.TopEnd).padding(16.dp))
        }
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Back, contentDescription = "К ленте") }
                },
                title = { Text("Плеер") },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            // Вертикальный ролик — в квадрате, а не крошкой посреди полосы 16:9.
            val boxAspect = (state.videoAspect ?: (16f / 9f)).coerceIn(1f, 16f / 9f)
            VideoSurface(
                Modifier.fillMaxWidth().aspectRatio(boxAspect).background(Color.Black),
                controls = true,
                keepScreenOn = true,
                fullscreen = false,
                onFullscreen = { fullscreen = it },
            )
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())

            val item = state.current
            if (item != null) PositionLine(state)
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(
                    item?.title ?: "Ничего не играет",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item != null) {
                    val from = when (state.source) {
                        PlayerController.Source.PC -> " · с ПК по Wi-Fi"
                        PlayerController.Source.PHONE -> " · скачан на телефон"
                        else -> ""
                    }
                    Text(
                        item.channelTitle.orEmpty() + from,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SkipNotice(state.skipped, Modifier.padding(top = 6.dp))
                state.error?.let {
                    Spacer(Modifier.height(6.dp))
                    Text("Не открылся $it", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
            }

            // Скорость до 4×: звук ускоряется без «мультяшного» голоса.
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (speed in SPEEDS) {
                    FilterChip(
                        selected = state.speed == speed,
                        onClick = { PlayerController.setSpeed(speed) },
                        label = { Text(speedLabel(speed)) },
                    )
                }
            }

            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SleepButton(state)
                // «Удалить» — то же, что «следующий» на наушниках: ролик уходит из
                // ленты в историю, плеер идёт дальше.
                OutlinedButton(onClick = { PlayerController.skip() }, enabled = item != null,
                    contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Удалить") }
                // В архив — и смотрим дальше; потом там же правится заметка.
                OutlinedButton(onClick = { item?.let(onArchive) }, enabled = item != null,
                    contentPadding = PaddingValues(horizontal = 12.dp)) {
                    Text(if (item?.inArchive == true) "Заметка…" else "В архив…")
                }
                OutlinedButton(
                    onClick = {
                        item ?: return@OutlinedButton
                        PlayerController.player?.pause()
                        openInYouTube(context, item.copy(position = PlayerController.currentPositionSec().toDouble()))
                    },
                    enabled = item != null,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { Text("Открыть в YouTube") }
            }

            // «Дальше» — очередь ленты; «Похожие» — что YouTube советует к этому
            // ролику (не лично: без аккаунта он нашей истории не знает).
            var tab by rememberSaveable { mutableIntStateOf(0) }
            PrimaryTabRow(selectedTabIndex = tab, modifier = Modifier.padding(top = 6.dp)) {
                Tab(selected = tab == 0, onClick = { tab = 0 },
                    text = { Text("Дальше · ${state.upNext.size}") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Похожие") })
            }
            if (tab == 1) {
                // Ролик с ПК или из файла — похожие надо спросить у YouTube отдельно.
                LaunchedEffect(item?.videoId) { if (state.related.isEmpty()) PlayerController.loadRelated() }
            }
            LazyColumn(Modifier.fillMaxSize()) {
                if (tab == 0) {
                    items(state.upNext, key = { it.videoId }) { next ->
                        UpNextRow(next) { PlayerController.jumpTo(next) }
                    }
                } else {
                    if (state.relatedLoading) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp)) }
                    if (!state.relatedLoading && state.related.isEmpty()) item {
                        Text("Похожих нет", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp))
                    }
                    items(state.related, key = { "related-" + it.videoId }) { other ->
                        UpNextRow(other) { relatedFor = other }
                    }
                }
            }
        }
    }

    relatedFor?.let { other ->
        ItemMenu(
            item = other,
            onDismiss = { relatedFor = null },
            onPlay = {
                vm.watchNow(other)
                PlayerController.playNow(context, other)
            },
            onAddToFeed = { vm.addToFeed(other) },
            onSomeday = { somedayFor = other },
            onArchive = { onArchive(other) },
            onOpen = { openInYouTube(context, other) },
            onShare = { shareVideo(context, other) },
        )
    }
    somedayFor?.let { other ->
        SomedayDialog(
            item = other,
            onDismiss = { somedayFor = null },
            onConfirm = { quality -> vm.toSomeday(other, quality); somedayFor = null },
        )
    }
}

/**
 * Где ролик и сколько он длится — «12:34 / 1:02:05», полоской и словами;
 * сколько осталось — с поправкой на скорость. Видно всегда, а не только пока
 * показаны кнопки плеера.
 */
@Composable
private fun PositionLine(state: PlayerController.State) {
    var progress by remember { mutableStateOf(PlayerController.progressMs()) }
    LaunchedEffect(state.current?.videoId) {
        while (true) {
            progress = PlayerController.progressMs()
            delay(500)
        }
    }
    val (positionMs, durationMs) = progress
    val duration = if (durationMs > 0) durationMs / 1000.0 else state.current?.duration?.toDouble() ?: 0.0
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp)) {
        if (duration > 0) {
            LinearProgressIndicator(
                progress = { (positionMs / 1000.0 / duration).toFloat().coerceIn(0f, 1f) },
                color = YOUTUBE_RED,
                modifier = Modifier.fillMaxWidth().height(3.dp),
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (duration > 0) clockPair(positionMs / 1000.0, duration) else clock(positionMs / 1000.0),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            if (duration > 0) {
                val left = (duration - positionMs / 1000.0).coerceAtLeast(0.0) / state.speed
                Text(
                    "осталось ${clock(left)}" + if (state.speed != 1f) " при ${speedLabel(state.speed)}" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** «Пропущена реклама 0:45–1:30 · Вернуть». */
@Composable
private fun SkipNotice(skipped: PlayerController.Skipped?, modifier: Modifier = Modifier) {
    skipped ?: return
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(8.dp),
        modifier = modifier,
    ) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Пропущена реклама ${clock(skipped.segment.startMs / 1000.0)}–${clock(skipped.segment.endMs / 1000.0)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            TextButton(onClick = { PlayerController.undoSkip() }) { Text("Вернуть") }
        }
    }
}

/**
 * Во весь экран: прячутся системные полоски, а горизонтальный ролик
 * поворачивает экран боком — даже при выключенном автоповороте. Уходя
 * с экрана плеера, всё возвращаем как было.
 */
@Composable
private fun FullscreenEffect(fullscreen: Boolean, vertical: Boolean) {
    val activity = LocalActivity.current ?: return
    val view = LocalView.current
    DisposableEffect(Unit) {
        onDispose {
            WindowCompat.getInsetsController(activity.window, view)
                .show(WindowInsetsCompat.Type.systemBars())
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    DisposableEffect(fullscreen, vertical) {
        val bars = WindowCompat.getInsetsController(activity.window, view)
        val autoRotate = Settings.System.getInt(
            activity.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0,
        ) == 1
        var waiting: OrientationEventListener? = null
        if (fullscreen) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
            if (vertical) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            } else if (activity.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED ||
                activity.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
            ) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                // С автоповоротом: телефон лёг боком — поворот снова за датчиком,
                // и поднять телефон стоймя значит выйти из полного экрана.
                if (autoRotate) waiting = releaseWhen(activity, ::sideways)
            }
        } else {
            bars.show(WindowInsetsCompat.Type.systemBars())
            if (autoRotate) {
                // Вышли кнопкой, держа телефон боком: экран стоймя, пока телефон
                // не поднимут, — иначе датчик тут же положил бы его обратно.
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                waiting = releaseWhen(activity, ::upright)
            } else {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        onDispose { waiting?.disable() }
    }
}

/** Когда телефон физически повернут как надо — отдать поворот экрана системе. */
private fun releaseWhen(activity: Activity, ready: (Int) -> Boolean): OrientationEventListener =
    object : OrientationEventListener(activity) {
        override fun onOrientationChanged(degrees: Int) {
            if (degrees == ORIENTATION_UNKNOWN || !ready(degrees)) return
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            disable()
        }
    }.also { it.enable() }

private fun upright(degrees: Int) = degrees <= 30 || degrees >= 330
private fun sideways(degrees: Int) = degrees in 60..120 || degrees in 240..300

private fun speedLabel(speed: Float): String {
    val number = if (speed % 1f == 0f) speed.toInt().toString()
    else speed.toString().trimEnd('0').replace('.', ',')
    return "$number×"
}

@Composable
private fun SleepButton(state: PlayerController.State) {
    var open by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.sleepAt) {
        while (state.sleepAt != null) {
            now = System.currentTimeMillis()
            delay(15_000)
        }
    }
    val label = when {
        state.sleepAtEnd -> "Сон: в конце ролика"
        state.sleepAt != null -> "Сон: ${((state.sleepAt - now) / 60_000 + 1).coerceAtLeast(1)} мин"
        else -> "Таймер сна"
    }
    Box {
        OutlinedButton(onClick = { open = true }, contentPadding = PaddingValues(horizontal = 12.dp)) {
            Icon(Icons.Moon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(label)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((text, minutes) in listOf(
                "15 минут" to 15, "30 минут" to 30, "45 минут" to 45,
                "1 час" to 60, "1,5 часа" to 90, "В конце ролика" to 0,
            )) {
                DropdownMenuItem(text = { Text(text) }, onClick = {
                    PlayerController.setSleepTimer(minutes)
                    open = false
                })
            }
            if (state.sleepAt != null || state.sleepAtEnd) {
                DropdownMenuItem(text = { Text("Выключить таймер") }, onClick = {
                    PlayerController.setSleepTimer(null)
                    open = false
                })
            }
        }
    }
}

@Composable
private fun UpNextRow(item: FeedItem, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            AsyncImage(
                model = item.thumbnail.ifEmpty { "https://i.ytimg.com/vi/${item.videoId}/hqdefault.jpg" },
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.width(96.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)),
            )
            item.duration?.takeIf { it > 0 }?.let {
                Tag(clock(it.toDouble()), Modifier.align(Alignment.BottomEnd).padding(3.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(item.title.orEmpty(), style = MaterialTheme.typography.bodyMedium, maxLines = 2,
                overflow = TextOverflow.Ellipsis)
            Text(item.channelTitle.orEmpty(), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}
