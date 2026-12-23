package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged

/**
 * Увеличение видео, как у YouTube: развёл два пальца — крупнее (до 8×),
 * увеличенное двигается одним пальцем, свёл обратно — обычный вид. Состояние
 * одно на экран плеера; видео рисует VideoSurface, жесты ловит PlayerOverlay.
 */
@Stable
class VideoZoom {
    var scale by mutableFloatStateOf(1f)
        private set
    /** Сдвиг увеличенного кадра от центра, пиксели. */
    var offsetX by mutableFloatStateOf(0f)
        private set
    var offsetY by mutableFloatStateOf(0f)
        private set

    val zoomed: Boolean get() = scale > 1.01f

    internal val value: ZoomMath.Zoom get() = ZoomMath.Zoom(scale, offsetX, offsetY)

    internal fun set(z: ZoomMath.Zoom) {
        scale = z.scale
        offsetX = z.x
        offsetY = z.y
    }

    fun reset() = set(ZoomMath.Zoom(1f, 0f, 0f))
}

/** Арифметика увеличения — отдельно от Compose, чтобы её проверяли тесты. */
internal object ZoomMath {
    const val MAX_SCALE = 8f
    /** Свёл пальцы почти до 1× — значит, обычный вид. */
    const val SNAP_BELOW = 1.05f

    data class Zoom(val scale: Float, val x: Float, val y: Float)

    /** Кадр при 1×: вписан в окно с сохранением пропорций (aspect — ширина к высоте). */
    fun frame(containerW: Float, containerH: Float, aspect: Float): Pair<Float, Float> {
        val w = minOf(containerW, containerH * aspect)
        return w to w / aspect
    }

    /** Сдвиг — не дальше, чем нужно, чтобы край увеличенного кадра дошёл до
     *  края окна: внутрь окна кадр не уезжает. */
    fun clamp(z: Zoom, containerW: Float, containerH: Float, aspect: Float): Zoom {
        val (fw, fh) = frame(containerW, containerH, aspect)
        val maxX = ((z.scale * fw - containerW) / 2).coerceAtLeast(0f)
        val maxY = ((z.scale * fh - containerH) / 2).coerceAtLeast(0f)
        return z.copy(x = z.x.coerceIn(-maxX, maxX), y = z.y.coerceIn(-maxY, maxY))
    }

    /**
     * Пальцы развели в zoomChange раз вокруг точки (cx, cy) — от левого
     * верхнего угла окна — и сдвинули на (panX, panY). Точка под пальцами
     * остаётся под пальцами.
     */
    fun transform(
        z: Zoom, zoomChange: Float, cx: Float, cy: Float, panX: Float, panY: Float,
        containerW: Float, containerH: Float, aspect: Float,
    ): Zoom {
        val scale = (z.scale * zoomChange).coerceIn(1f, MAX_SCALE)
        val k = scale / z.scale
        val rx = cx - containerW / 2
        val ry = cy - containerH / 2
        val moved = Zoom(scale, rx - k * (rx - z.x) + panX, ry - k * (ry - z.y) + panY)
        return clamp(moved, containerW, containerH, aspect)
    }

    /** Конец жеста: почти 1× — ровно 1×. */
    fun settle(z: Zoom): Zoom = if (z.scale < SNAP_BELOW) Zoom(1f, 0f, 0f) else z
}

/**
 * Жесты увеличения поверх видео. Ставить последним в цепочке pointerInput:
 * тогда он видит касание раньше остальных и, забрав его (щипок, сдвиг
 * увеличенного), отменяет у них касание, двойное касание и свайп вниз-вверх.
 * Касание, которое уже взял кто-то глубже (полоса ролика, кнопки), не трогает.
 * onPinch — пальцы как раз меняют увеличение.
 */
internal fun Modifier.zoomGestures(zoom: VideoZoom, aspect: Float, onPinch: () -> Unit): Modifier =
    pointerInput(zoom, aspect) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var moving = false
            var travelled = 0f
            while (true) {
                val event = awaitPointerEvent()
                val down = event.changes.count { it.pressed }
                if (down == 0) break
                if (event.changes.any { it.isConsumed }) continue
                val w = size.width.toFloat()
                val h = size.height.toFloat()
                if (down >= 2) {
                    val change = event.calculateZoom()
                    val pan = event.calculatePan()
                    if (change != 1f || pan != Offset.Zero) {
                        val c = event.calculateCentroid(useCurrent = true)
                        zoom.set(ZoomMath.transform(zoom.value, change, c.x, c.y, pan.x, pan.y, w, h, aspect))
                        onPinch()
                    }
                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                    // Убрал один палец — второй дальше двигает кадр, без порога.
                    moving = true
                } else if (zoom.zoomed) {
                    val pan = event.calculatePan()
                    if (!moving) {
                        travelled += pan.getDistance()
                        moving = travelled > viewConfiguration.touchSlop
                    }
                    if (moving) {
                        val z = zoom.value
                        zoom.set(ZoomMath.clamp(z.copy(x = z.x + pan.x, y = z.y + pan.y), w, h, aspect))
                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                    }
                }
            }
            zoom.set(ZoomMath.settle(zoom.value))
        }
    }
