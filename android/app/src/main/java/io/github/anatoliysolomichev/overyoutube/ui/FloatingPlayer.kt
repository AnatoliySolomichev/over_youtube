package io.github.anatoliysolomichev.overyoutube.ui

import android.view.LayoutInflater
import android.view.View
import androidx.annotation.OptIn
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import io.github.anatoliysolomichev.overyoutube.R
import io.github.anatoliysolomichev.overyoutube.player.PlayerController
import kotlin.math.roundToInt

/**
 * Видео плеера на экране. Пока такое окно есть, плеер качает и показывает
 * картинку; нет ни одного — играет один звук (PlayerController.attachSurface).
 * Плеер — SessionPlayer: «следующий» на видео тоже значит «пропустить».
 *
 * zoom — видео можно увеличивать (экран плеера): оно рисуется на TextureView,
 * чтобы увеличенный кадр обрезался по краю окна. Плавающее окно и окно поверх
 * других приложений — без увеличения, на SurfaceView: он экономнее.
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoSurface(
    modifier: Modifier,
    /** Кнопки плеера поверх видео: перемотка, пауза, следующий, во весь экран. */
    controls: Boolean,
    fullscreen: Boolean = false,
    onFullscreen: ((Boolean) -> Unit)? = null,
    zoom: VideoZoom? = null,
) {
    DisposableEffect(Unit) {
        PlayerController.attachSurface(true)
        onDispose { PlayerController.attachSurface(false) }
    }
    AndroidView(
        factory = { ctx ->
            val view = if (zoom != null) {
                LayoutInflater.from(ctx).inflate(R.layout.zoomable_player_view, null, false) as PlayerView
            } else {
                PlayerView(ctx)
            }
            view.apply {
                player = PlayerController.sessionPlayer
                useController = controls
                if (controls) {
                    setShowNextButton(true)
                    setShowPreviousButton(false)
                    setShowSubtitleButton(false)
                    // Обработчик включает в плеере кнопку «во весь экран».
                    onFullscreen?.let { callback -> setFullscreenButtonClickListener { callback(it) } }
                    controllerShowTimeoutMs = 2500
                } else {
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                // Догружается — крутилка поверх кадра; кнопки рисуем сами.
                setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            }
        },
        update = {
            it.player = PlayerController.sessionPlayer
            if (controls) it.setFullscreenButtonState(fullscreen)
            // Увеличение — у рамки с кадром, а не у всего PlayerView: крутилка
            // догрузки остаётся обычного размера. Чтения состояния здесь
            // AndroidView отслеживает сам и зовёт update снова.
            if (zoom != null) {
                it.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)?.apply {
                    scaleX = zoom.scale
                    scaleY = zoom.scale
                    translationX = zoom.offsetX
                    translationY = zoom.offsetY
                }
            }
        },
        onRelease = { it.player = null },
        modifier = modifier,
    )
}

/**
 * Плавающее окно с видео над лентой, историей и другими экранами: смотришь и
 * листаешь. Перетаскивается куда угодно, в том числе за край экрана: утащил
 * больше чем на треть — окно прячется, остаётся полоска, за которую его
 * вытаскивают (или нажатие на неё). Нажатие на видео — экран плеера, крестик —
 * остановить. Ролик без картинки (скачан звуком) — с обложкой.
 */
@Composable
fun FloatingPlayer(state: PlayerController.State, onOpen: () -> Unit) {
    val item = state.current ?: return
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        val width = 208.dp
        val videoHeight = width * 9 / 16
        val height = videoHeight + 44.dp
        val density = LocalDensity.current
        val maxX = with(density) { (maxWidth - width).toPx() }.coerceAtLeast(0f)
        val maxY = with(density) { (maxHeight - height).toPx() }.coerceAtLeast(0f)
        // Где окно стоит — одно на все экраны, переживает поворот. Сначала —
        // справа под заголовком, ниже плашки «↑ N новых»: внизу ленты следующий
        // ролик, его закрывать не хочется.
        var x by rememberSaveable { mutableFloatStateOf(Float.NaN) }
        var y by rememberSaveable { mutableFloatStateOf(Float.NaN) }
        var dragging by remember { mutableStateOf(false) }
        val defaultX = maxX - with(density) { 8.dp.toPx() }
        val defaultY = with(density) { 120.dp.toPx() }
        // За краем остаётся полоска шириной tab — за неё окно и вытаскивают.
        val tab = with(density) { 28.dp.toPx() }
        val widthPx = with(density) { width.toPx() }
        val minX = -(widthPx - tab)
        val maxParkX = maxX + widthPx - tab
        fun currentX() = (if (x.isNaN()) defaultX else x).coerceIn(minX, maxParkX)
        fun currentY() = (if (y.isNaN()) defaultY else y).coerceIn(0f, maxY)
        val parkedLeft = currentX() < 0f
        val parkedRight = currentX() > maxX
        val shownX by animateFloatAsState(
            currentX(), animationSpec = if (dragging) snap() else spring(), label = "floating-x",
        )
        fun unpark() {
            x = if (parkedLeft) 0f else maxX
        }
        Surface(
            shape = RoundedCornerShape(12.dp),
            shadowElevation = 10.dp,
            tonalElevation = 3.dp,
            modifier = Modifier
                .offset { IntOffset(shownX.roundToInt(), currentY().roundToInt()) }
                .width(width)
                .pointerInput(maxX, maxY) {
                    detectDragGestures(
                        onDragStart = { dragging = true },
                        onDragEnd = {
                            dragging = false
                            val cx = currentX()
                            // Больше чем на треть за краем — прячем, иначе — в пределы экрана.
                            x = when {
                                cx < -widthPx / 3 -> minX
                                cx > maxX + widthPx / 3 -> maxParkX
                                else -> cx.coerceIn(0f, maxX)
                            }
                        },
                        onDragCancel = { dragging = false },
                    ) { change, drag ->
                        change.consume()
                        x = (currentX() + drag.x).coerceIn(minX, maxParkX)
                        y = (currentY() + drag.y).coerceIn(0f, maxY)
                    }
                },
        ) {
            Column {
                Box(
                    Modifier.fillMaxWidth().height(videoHeight)
                        .clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
                        .background(Color.Black),
                ) {
                    if (state.hasVideo) {
                        VideoSurface(Modifier.fillMaxSize(), controls = false)
                    } else {
                        AsyncImage(
                            model = item.thumbnail.ifEmpty { "https://i.ytimg.com/vi/${item.videoId}/hqdefault.jpg" },
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    // Нажатие — к плееру, а спрятанное за край — вытащить.
                    Box(Modifier.matchParentSize().clickable { if (parkedLeft || parkedRight) unpark() else onOpen() })
                    if (parkedLeft || parkedRight) {
                        Text(
                            if (parkedLeft) "›" else "‹",
                            color = Color.White,
                            style = MaterialTheme.typography.headlineMedium,
                            modifier = Modifier.align(if (parkedLeft) Alignment.CenterEnd else Alignment.CenterStart)
                                .padding(horizontal = 8.dp),
                        )
                    }
                    if (state.loading) {
                        LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth())
                    }
                    if (state.waiting && !state.isPlaying) {
                        WaitingNote("Нет связи — жду", Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp))
                    }
                }
                Row(
                    Modifier.fillMaxWidth().height(44.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { PlayerController.togglePlay() }) {
                        Icon(
                            if (state.wantsPlay) Icons.Pause else Icons.Play,
                            contentDescription = if (state.wantsPlay) "Пауза" else "Играть",
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    IconButton(onClick = { PlayerController.skip() }) {
                        Icon(Icons.Next, contentDescription = "Пропустить", modifier = Modifier.size(22.dp))
                    }
                    Text(
                        item.title.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).clickable(onClick = onOpen),
                    )
                    IconButton(onClick = { PlayerController.stop() }) {
                        Icon(Icons.Close, contentDescription = "Остановить", modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

/** Окно поверх других приложений (картинка в картинке): только видео, кнопки
 *  рисует система — из MediaSession: пауза, пропустить. */
@Composable
fun PipVideo(state: PlayerController.State) {
    val item = state.current
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (state.hasVideo || item == null) {
            VideoSurface(Modifier.fillMaxSize(), controls = false)
        } else {
            AsyncImage(
                model = item.thumbnail.ifEmpty { "https://i.ytimg.com/vi/${item.videoId}/hqdefault.jpg" },
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (state.waiting && !state.isPlaying) {
            WaitingNote("Нет связи — жду", Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp))
        }
    }
}
