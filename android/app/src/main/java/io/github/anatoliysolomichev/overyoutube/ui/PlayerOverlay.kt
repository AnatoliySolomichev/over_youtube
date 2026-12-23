package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import java.util.Locale
import androidx.compose.ui.unit.dp
import io.github.anatoliysolomichev.overyoutube.player.PlayerController
import kotlinx.coroutines.delay

/** Где ролик и сколько длится, мс; обновляется дважды в секунду. */
@Composable
internal fun rememberProgress(videoId: String?): Pair<Long, Long> {
    var progress by remember { mutableStateOf(PlayerController.progressMs()) }
    LaunchedEffect(videoId) {
        while (true) {
            progress = PlayerController.progressMs()
            delay(500)
        }
    }
    return progress
}

/**
 * Управление как у YouTube, поверх видео: касание — показать или спрятать
 * кнопки; двойное касание справа или слева — на 10 секунд вперёд или назад
 * (ещё касания — ещё по 10); долгое нажатие — 2×, пока держишь; свайп вниз —
 * свернуть в окно (во весь экран — выйти), вверх — во весь экран. Двумя
 * пальцами — увеличить (zoom), увеличенное двигается одним пальцем; тогда
 * свайп вниз-вверх не сворачивает. Слева вверху с кнопками — качество.
 */
@Composable
internal fun PlayerOverlay(
    state: PlayerController.State,
    fullscreen: Boolean,
    onFullscreen: (Boolean) -> Unit,
    onMinimize: () -> Unit,
    modifier: Modifier = Modifier,
    zoom: VideoZoom? = null,
) {
    var controls by remember { mutableStateOf(false) }
    var qualityOpen by remember { mutableStateOf(false) }
    // Когда пальцы последний раз меняли увеличение — плашка «2,5×» видна, пока щиплешь.
    var pinchAt by remember { mutableLongStateOf(0L) }
    var pinchShown by remember { mutableStateOf(false) }
    var hintForward by remember { mutableStateOf(true) }
    var hintSeconds by remember { mutableStateOf(0) }
    var hintAt by remember { mutableLongStateOf(0L) }
    var fast by remember { mutableStateOf(false) }
    var dragY by remember { mutableFloatStateOf(0f) }

    // Кнопки сами прячутся через 3 секунды, пока идёт видео (и не открыто меню качества).
    LaunchedEffect(controls, state.isPlaying, qualityOpen) {
        if (controls && state.isPlaying && !qualityOpen) {
            delay(3_000)
            controls = false
        }
    }
    LaunchedEffect(pinchAt) {
        if (pinchAt == 0L) return@LaunchedEffect
        pinchShown = true
        delay(1_500)
        pinchShown = false
    }
    LaunchedEffect(hintAt) {
        if (hintAt == 0L) return@LaunchedEffect
        delay(800)
        hintSeconds = 0
    }

    BoxWithConstraints(
        modifier
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { controls = !controls },
                    onDoubleTap = { offset ->
                        val third = size.width / 3f
                        val forward = when {
                            offset.x > 2 * third -> true
                            offset.x < third -> false
                            else -> null
                        } ?: return@detectTapGestures
                        val exo = PlayerController.player ?: return@detectTapGestures
                        if (forward) exo.seekForward() else exo.seekBack()
                        // Подряд в ту же сторону — копится: «20 секунд», «30 секунд».
                        hintSeconds = if (hintSeconds > 0 && hintForward == forward) hintSeconds + 10 else 10
                        hintForward = forward
                        hintAt = System.currentTimeMillis()
                    },
                    onLongPress = {
                        val exo = PlayerController.player ?: return@detectTapGestures
                        if (exo.isPlaying && exo.playbackParameters.speed < 2f) {
                            fast = true
                            exo.setPlaybackSpeed(2f)
                        }
                    },
                    onPress = {
                        tryAwaitRelease()
                        if (fast) {
                            fast = false
                            PlayerController.player?.setPlaybackSpeed(state.speed)
                        }
                    },
                )
            }
            .pointerInput(fullscreen) {
                detectVerticalDragGestures(
                    onDragStart = { dragY = 0f },
                    onVerticalDrag = { change, amount ->
                        change.consume()
                        dragY += amount
                    },
                    onDragEnd = {
                        val threshold = 60.dp.toPx()
                        when {
                            dragY > threshold && fullscreen -> onFullscreen(false)
                            dragY > threshold -> onMinimize()
                            dragY < -threshold && !fullscreen -> onFullscreen(true)
                        }
                        dragY = 0f
                    },
                )
            }
            // Последним: видит касание раньше двух других и забирает щипок и
            // сдвиг увеличенного кадра себе.
            .then(
                if (zoom == null) Modifier
                else Modifier.zoomGestures(zoom, state.videoAspect ?: (16f / 9f)) {
                    pinchAt = System.currentTimeMillis()
                }
            ),
    ) {
        // Подсказка перемотки — полукругом у края, как у YouTube.
        if (hintSeconds > 0) {
            Box(
                Modifier.align(if (hintForward) Alignment.CenterEnd else Alignment.CenterStart)
                    .fillMaxHeight().fillMaxWidth(0.33f)
                    .background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(50)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    (if (hintForward) "» " else "« ") + "$hintSeconds секунд",
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        if (fast) {
            Text(
                "2× »",
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        AnimatedVisibility(controls, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f))) {
                if (state.current != null && state.hasVideo) {
                    Box(Modifier.align(Alignment.TopStart)) {
                        Text(
                            qualityText(state.quality),
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(8.dp)
                                .background(Color.Black.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                                .clickable { qualityOpen = true }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                        QualityMenu(state, expanded = qualityOpen, onDismiss = { qualityOpen = false })
                    }
                }
                IconButton(
                    onClick = { onFullscreen(!fullscreen) },
                    modifier = Modifier.align(Alignment.TopEnd),
                ) {
                    Icon(
                        if (fullscreen) Icons.FullscreenExit else Icons.Fullscreen,
                        contentDescription = if (fullscreen) "Выйти из полного экрана" else "Во весь экран",
                        tint = Color.White,
                    )
                }
                Row(
                    Modifier.align(Alignment.Center),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RoundButton(Icons.Rewind, "Назад на 10 секунд") { PlayerController.player?.seekBack() }
                    RoundButton(
                        if (state.wantsPlay) Icons.Pause else Icons.Play,
                        if (state.wantsPlay) "Пауза" else "Играть",
                        big = true,
                    ) { PlayerController.togglePlay() }
                    RoundButton(Icons.Next, "Пропустить — в историю") { PlayerController.skip() }
                }
                if (fullscreen) {
                    // Во весь экран полоса — внизу кадра, вместе с кнопками.
                    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        val (position, duration) = rememberProgress(state.current?.videoId)
                        if (duration > 0) {
                            Text(clockPair(position / 1000.0, duration / 1000.0), color = Color.White,
                                style = MaterialTheme.typography.labelMedium)
                            RedScrubber(position, duration, onDark = true)
                        }
                    }
                }
            }
        }
        // Во весь экран с кнопками — выше полосы прокрутки, чтобы не закрывать её.
        if (state.waiting && !state.isPlaying) {
            WaitingNote(
                "Нет связи — жду и продолжу с этого места",
                Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = if (fullscreen && controls) 68.dp else 12.dp),
            )
        }
        // Увеличено — видно во сколько раз; нажатие — обычный вид. Поверх
        // затемнения кнопок, чтобы читалось.
        if (zoom != null && zoom.zoomed && (pinchShown || controls)) {
            Text(
                "${zoomLabel(zoom.scale)}   ✕",
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                    .clickable { zoom.reset() }
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
    }
}

/** Связь пропала, ролик ждёт её на своём месте — плашка поверх кадра. */
@Composable
internal fun WaitingNote(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        color = Color.White,
        style = MaterialTheme.typography.labelMedium,
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 5.dp),
    )
}

/** 2.5 → «2,5×», 3 → «3×». */
private fun zoomLabel(scale: Float): String {
    val rounded = Math.round(scale * 10) / 10f
    return (if (rounded % 1f == 0f) rounded.toInt().toString()
    else String.format(Locale.forLanguageTag("ru"), "%.1f", rounded)) + "×"
}

@Composable
private fun RoundButton(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, big: Boolean = false, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(if (big) 64.dp else 48.dp)
            .background(Color.Black.copy(alpha = 0.35f), CircleShape),
    ) {
        Icon(icon, contentDescription = text, tint = Color.White, modifier = Modifier.size(if (big) 36.dp else 26.dp))
    }
}

/**
 * Красная полоса ролика, как у YouTube: просмотренное — красным, кружок
 * тянется. Касание или протяжка — перемотка туда. Одна на экран: своих
 * полос плеер больше не рисует.
 */
@Composable
internal fun RedScrubber(positionMs: Long, durationMs: Long, onDark: Boolean = false, onDrag: ((Long?) -> Unit)? = null) {
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val fraction = dragFraction ?: if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val track = if (onDark) Color.White.copy(alpha = 0.35f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
    fun seek(f: Float) {
        if (durationMs > 0) PlayerController.player?.seekTo((f.coerceIn(0f, 1f) * durationMs).toLong())
    }
    Canvas(
        Modifier.fillMaxWidth().height(22.dp)
            .pointerInput(durationMs) {
                detectTapGestures { offset -> seek(offset.x / size.width) }
            }
            .pointerInput(durationMs) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        dragFraction = (offset.x / size.width).coerceIn(0f, 1f)
                        onDrag?.invoke((dragFraction!! * durationMs).toLong())
                    },
                    onHorizontalDrag = { change, amount ->
                        change.consume()
                        dragFraction = ((dragFraction ?: fraction) + amount / size.width).coerceIn(0f, 1f)
                        onDrag?.invoke((dragFraction!! * durationMs).toLong())
                    },
                    onDragEnd = {
                        dragFraction?.let(::seek)
                        dragFraction = null
                        onDrag?.invoke(null)
                    },
                    onDragCancel = {
                        dragFraction = null
                        onDrag?.invoke(null)
                    },
                )
            },
    ) {
        val y = size.height / 2
        val stroke = 3.dp.toPx()
        drawLine(track, Offset(0f, y), Offset(size.width, y), strokeWidth = stroke, cap = StrokeCap.Round)
        val x = size.width * fraction
        drawLine(YOUTUBE_RED, Offset(0f, y), Offset(x, y), strokeWidth = stroke, cap = StrokeCap.Round)
        drawCircle(YOUTUBE_RED, radius = (if (dragFraction != null) 8.dp else 6.dp).toPx(), center = Offset(x, y))
    }
}
