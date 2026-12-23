package io.github.anatoliysolomichev.overyoutube.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Таймер сна «Своё время…», увеличение видео, подсказка веса загрузки. */
class PlayerControlsTest {
    @Test
    fun sleepMinutesFromText() {
        assertEquals(25, parseSleepMinutes("25"))
        assertEquals(45, parseSleepMinutes(" 45 мин "))
        assertEquals(90, parseSleepMinutes("1:30"))
        assertEquals(90, parseSleepMinutes("1ч30"))
        assertEquals(125, parseSleepMinutes("2:5"))
        assertEquals(1440, parseSleepMinutes("1440"))
        assertNull(parseSleepMinutes(""))
        assertNull(parseSleepMinutes("0"))
        assertNull(parseSleepMinutes("1:75"))
        assertNull(parseSleepMinutes("1500"))
        assertNull(parseSleepMinutes("полчаса"))
    }

    @Test
    fun minutesForPeople() {
        assertEquals("45 мин", minutesLabel(45))
        assertEquals("1 ч", minutesLabel(60))
        assertEquals("1 ч 30 мин", minutesLabel(90))
    }

    @Test
    fun zoomKeepsThePointUnderTheFingers() {
        val start = ZoomMath.Zoom(1f, 0f, 0f)
        // Окно 1000×562,5 с роликом 16:9; развели пальцы вдвое у правого края.
        val z = ZoomMath.transform(start, 2f, 750f, 281.25f, 0f, 0f, 1000f, 562.5f, 16f / 9f)
        assertEquals(2f, z.scale)
        assertEquals(-250f, z.x, 0.01f)
        assertEquals(0f, z.y, 0.01f)
        // Точка кадра под пальцами та же: (палец − сдвиг) / масштаб.
        assertEquals(250f, (250f - z.x) / z.scale, 0.01f)
    }

    @Test
    fun zoomedFrameDoesNotLeaveTheWindow() {
        // Увеличили вдвое и тянут далеко вправо — край кадра упирается в край окна.
        val z = ZoomMath.clamp(ZoomMath.Zoom(2f, 9000f, -9000f), 1000f, 562.5f, 16f / 9f)
        assertEquals(500f, z.x, 0.01f)
        assertEquals(-281.25f, z.y, 0.01f)
        // Ролик 16:9 в квадрате: в 1,5 раза по высоте он всё ещё меньше окна —
        // вверх-вниз не двигается, вбок — на столько, на сколько вылез.
        val boxed = ZoomMath.clamp(ZoomMath.Zoom(1.5f, -400f, 300f), 1000f, 1000f, 16f / 9f)
        assertEquals(-250f, boxed.x, 0.01f)
        assertEquals(0f, boxed.y, 0.01f)
    }

    @Test
    fun zoomLimitsAndSnapBack() {
        val big = ZoomMath.transform(ZoomMath.Zoom(6f, 0f, 0f), 3f, 500f, 281f, 0f, 0f, 1000f, 562.5f, 16f / 9f)
        assertEquals(ZoomMath.MAX_SCALE, big.scale)
        val small = ZoomMath.transform(ZoomMath.Zoom(1.2f, 0f, 0f), 0.5f, 500f, 281f, 0f, 0f, 1000f, 562.5f, 16f / 9f)
        assertEquals(1f, small.scale)
        assertEquals(ZoomMath.Zoom(1f, 0f, 0f), ZoomMath.settle(ZoomMath.Zoom(1.03f, 12f, 4f)))
        assertEquals(ZoomMath.Zoom(1.5f, 12f, 4f), ZoomMath.settle(ZoomMath.Zoom(1.5f, 12f, 4f)))
    }

    @Test
    fun downloadSizeHint() {
        assertEquals("Этот ролик (25 мин) в 144p — около 29 МБ, звук полегче", sizeHint("144p", 1500))
        assertEquals("Только звук этого ролика (25 мин) — около 25 МБ", sizeHint("audio", 1500))
        assertEquals("Час видео в 360p — около 200 МБ", sizeHint("360p", null))
        assertEquals("Час звука — около 60 МБ", sizeHint("audio", 0))
        assertEquals("Этот ролик (120 мин) в 1080p — около 2,0 ГБ", sizeHint("1080p", 7200))
    }
}
