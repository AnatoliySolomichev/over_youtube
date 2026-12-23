package io.github.anatoliysolomichev.overyoutube.player

import androidx.media3.common.PlaybackException
import io.github.anatoliysolomichev.overyoutube.youtube.NotPlayable
import java.io.IOException
import java.net.SocketException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.exceptions.ParsingException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException

/** Ролик оборвался: ждать связь, брать свежие ссылки или идти дальше. */
class RecoveryTest {
    private val minute = 60_000L

    @Test
    fun lostConnectionIsNotTheVideosFault() {
        assertTrue(connectionLost(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertTrue(connectionLost(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        // 403 и прочие ответы сервера — связь есть, не подошли ссылки.
        assertFalse(connectionLost(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertFalse(connectionLost(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertFalse(connectionLost(PlaybackException.ERROR_CODE_DECODING_FAILED))

        assertTrue(connectionLost(UnknownHostException("www.youtube.com")))
        assertTrue(connectionLost(ParsingException("страница не пришла", SocketException("Software caused connection abort"))))
        assertFalse(connectionLost(ReCaptchaException("429", "https://www.youtube.com")))
        assertFalse(connectionLost(PrivateContentException("скрыт", IOException("что угодно"))))
        assertFalse(connectionLost(NotPlayable("Это трансляция")))
    }

    @Test
    fun retriesGetRarer() {
        val delays = (0..8).map(::retryDelayMs)
        assertEquals(delays.sorted(), delays)
        assertEquals(1_000L, delays.first())
        assertEquals(30_000L, delays.last())
        assertEquals(30_000L, retryDelayMs(1000))
    }

    @Test
    fun walkingBetweenNetworksNeverRunsOutOfRefreshes() {
        // Туда-обратно по дому: каждая новая сеть — снова можно, сколько бы раз ни было.
        var last: Refresh? = null
        for (network in 1..40) {
            val now = network * 1_000L
            assertTrue(mayRefresh(last, network, now))
            last = refreshed(last, network, now)
        }
    }

    @Test
    fun brokenVideoIsNotRefreshedForever() {
        assertTrue(mayRefresh(null, network = 1, nowMs = 0))
        val first = refreshed(null, network = 1, nowMs = 0)
        // Свежие ссылки не сыграли — ещё раз; опять нет — дело в ролике.
        assertTrue(mayRefresh(first, network = 1, nowMs = minute))
        val second = refreshed(first, network = 1, nowMs = minute)
        assertFalse(mayRefresh(second, network = 1, nowMs = 2 * minute))
        // Поиграл и оборвался — снова можно, но не без конца.
        assertTrue(mayRefresh(second.played(), network = 1, nowMs = 2 * minute))
        var last = first
        var times = 1
        while (mayRefresh(last.played(), network = 1, nowMs = times * minute)) {
            last = refreshed(last.played(), network = 1, nowMs = times * minute)
            times++
        }
        assertEquals(6, times)
    }

    @Test
    fun oldRefreshDoesNotCount() {
        val last = Refresh(network = 1, atMs = 0, times = 6)
        assertFalse(mayRefresh(last, network = 1, nowMs = 14 * minute))
        // Долго стоял на паузе — ссылки просто устарели.
        assertTrue(mayRefresh(last, network = 1, nowMs = 15 * minute))
        assertEquals(Refresh(network = 1, atMs = 15 * minute), refreshed(last, network = 1, nowMs = 15 * minute))
    }
}
