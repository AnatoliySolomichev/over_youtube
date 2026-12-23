package io.github.anatoliysolomichev.overyoutube

import org.junit.Assert.assertEquals
import org.junit.Test

/** Сколько держать экран: пока идёт видео и после остановки. */
class ScreenTimeoutTest {
    private fun left(
        started: Boolean = true,
        playing: Boolean = false,
        paused: Boolean = false,
        sinceTouch: Long = 0,
        sincePause: Long = 0,
        playMinutes: Int = 5,
        pauseSeconds: Int = 60,
    ) = ScreenTimeout.left(started, playing, paused, sinceTouch, sincePause, playMinutes, pauseSeconds)

    @Test
    fun whilePlaying() {
        assertEquals(Long.MAX_VALUE, left(playing = true, playMinutes = AppSettings.FOREVER, sinceTouch = 3_600_000))
        assertEquals(3 * 60_000L, left(playing = true, playMinutes = 5, sinceTouch = 2 * 60_000))
        assertEquals(0L, left(playing = true, playMinutes = 5, sinceTouch = 6 * 60_000))
        assertEquals(0L, left(playing = true, playMinutes = 0))
    }

    @Test
    fun afterPauseOrSleepTimer() {
        // «Не гаснет, пока идёт видео», а таймер сна остановил ролик 10 секунд назад.
        assertEquals(50_000L, left(paused = true, sincePause = 10_000, playMinutes = AppSettings.FOREVER))
        assertEquals(0L, left(paused = true, sincePause = 70_000))
        assertEquals(0L, left(paused = true, pauseSeconds = 0))
        assertEquals(0L, left(paused = false))
    }

    @Test
    fun notOnScreen() {
        assertEquals(0L, left(started = false, playing = true, playMinutes = AppSettings.FOREVER))
        assertEquals(0L, left(started = false, paused = true))
    }
}
