package io.github.anatoliysolomichev.overyoutube

/** Сколько ещё держать экран включённым (MainActivity.updateScreenOn). */
internal object ScreenTimeout {
    /**
     * Мс; 0 — отпустить, Long.MAX_VALUE — пока идёт видео. Видео идёт — по
     * «Экран, пока идёт видео» от последнего касания; встало (пауза, таймер
     * сна, конец) — по «Экран на паузе» от остановки или касания, что позже.
     * Приложение не на экране — экран не наш.
     */
    fun left(
        started: Boolean,
        playing: Boolean,
        paused: Boolean,
        sincePlayTouchMs: Long,
        sincePauseMs: Long,
        playMinutes: Int,
        pauseSeconds: Int,
    ): Long = when {
        !started -> 0L
        playing -> when (playMinutes) {
            0 -> 0L
            AppSettings.FOREVER -> Long.MAX_VALUE
            else -> (playMinutes * 60_000L - sincePlayTouchMs).coerceAtLeast(0)
        }
        paused -> (pauseSeconds * 1000L - sincePauseMs).coerceAtLeast(0)
        else -> 0L
    }
}
