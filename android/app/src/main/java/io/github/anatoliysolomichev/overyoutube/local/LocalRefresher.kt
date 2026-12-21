package io.github.anatoliysolomichev.overyoutube.local

import android.util.Log
import io.github.anatoliysolomichev.overyoutube.youtube.YouTube
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeChannelTabLinkHandlerFactory
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeStreamLinkHandlerFactory
import org.schabi.newpipe.extractor.stream.StreamInfoItem

/**
 * Обход каналов без сервера: телефон сам забирает RSS подписок.
 *
 * Реже, чем сервер (решено 2026-12-21): живой канал (выпускал ролики на этой
 * неделе) — раз в 30 минут, за месяц — раз в 2 часа, за год — раз в 8 часов,
 * заброшенный — раз в сутки; после ошибок — ещё реже. Потянул ленту — все
 * каналы сразу. Сверх того — длительность новых роликов со страницы канала.
 */
object LocalRefresher {
    private const val TAG = "LocalRefresher"
    private const val BASE_SECONDS = 30 * 60.0
    private val ACTIVITY = listOf(7 to 1, 30 to 4, 365 to 16)
    private const val DORMANT = 48
    private const val PARALLEL = 5
    /** Длительности: страниц каналов за один обход, не больше. */
    private const val DURATION_CHANNELS = 8

    private val mutex = Mutex()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    internal fun factor(newest: Double?, now: Double): Int {
        if (newest == null || newest <= 0) return DORMANT
        val days = (now - newest) / 86_400
        return ACTIVITY.firstOrNull { (limit, _) -> days <= limit }?.second ?: DORMANT
    }

    internal fun isDue(due: LocalHub.Due, now: Double): Boolean {
        val checked = due.checkedAt ?: return true
        val backoff = min(1 shl min(due.failCount, 8), 16)
        return checked + BASE_SECONDS * factor(due.newest, now) * backoff <= now
    }

    /** Обход в фоне. all — все каналы сразу. false — обход уже идёт. */
    fun start(all: Boolean): Boolean {
        if (_running.value) return false
        LocalHub.scope.launch { run(all) }
        return true
    }

    /** Только что подписался — сразу забрать его ролики. */
    fun startChannel(channelId: String) {
        LocalHub.scope.launch { mutex.withLock { check(listOf(channelId)) } }
    }

    /** Обход: кому пора (или все) и длительности новых роликов. */
    suspend fun run(all: Boolean) = mutex.withLock {
        _running.value = true
        try {
            val now = LocalHub.now()
            val channels = withContext(Dispatchers.IO) { LocalHub.channelsForRefresh() }
                .filter { all || isDue(it, now) }
                .map { it.channelId }
            val fresh = check(channels)
            if (channels.isNotEmpty()) Log.i(TAG, "проверено каналов ${channels.size}, новых роликов $fresh")
            fillDurations()
        } finally {
            _running.value = false
        }
    }

    private suspend fun check(channels: List<String>): Int = withContext(Dispatchers.IO) {
        if (channels.isEmpty()) return@withContext 0
        val gate = Semaphore(PARALLEL)
        coroutineScope {
            channels.map { id ->
                async {
                    gate.withPermit {
                        try {
                            val feed = Rss.fetch(id)
                            val fresh = LocalHub.addEntries(feed.entries)
                            LocalHub.recordCheck(id, null, feed.title)
                            fresh
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            LocalHub.recordCheck(id, e.message ?: e.javaClass.simpleName, "")
                            0
                        }
                    }
                }
            }.awaitAll().sum()
        }
    }

    /** Длительности со страницы канала — по странице на канал; у кого не
     *  нашлось, тех спросим снова через 6, 12, 18 часов. */
    private suspend fun fillDurations() = withContext(Dispatchers.IO) {
        val missing = LocalHub.missingDurations()
        if (missing.isEmpty()) return@withContext
        YouTube.init()
        val byChannel = missing.groupBy({ it.second }, { it.first }).entries.take(DURATION_CHANNELS)
        for ((channel, wanted) in byChannel) {
            val found = HashMap<String, Int>()
            for (tab in listOf(ChannelTabs.VIDEOS, ChannelTabs.LIVESTREAMS)) {
                found += runCatching { channelDurations(channel, tab) }
                    .onFailure { Log.i(TAG, "длительности $channel/$tab: ${it.message}") }
                    .getOrDefault(emptyMap())
                if (wanted.all { it in found }) break
            }
            LocalHub.setDurations(found.filterKeys { it in wanted }, wanted)
        }
    }

    private fun channelDurations(channelId: String, tab: String): Map<String, Int> {
        val handler = YoutubeChannelTabLinkHandlerFactory.getInstance()
            .fromQuery("channel/$channelId", listOf(tab), "")
        val info = ChannelTabInfo.getInfo(ServiceList.YouTube, handler)
        return info.relatedItems.filterIsInstance<StreamInfoItem>().mapNotNull { item ->
            val id = runCatching { YoutubeStreamLinkHandlerFactory.getInstance().getId(item.url) }.getOrNull()
            if (id != null && item.duration > 0) id to item.duration.toInt() else null
        }.toMap()
    }
}

/** Название и канал ролика по ссылке — для «Поделиться» без сервера. */
object Oembed {
    private const val URL = "https://www.youtube.com/oembed?format=json&url=https://www.youtube.com/watch?v="

    fun lookup(videoId: String): Pair<String, String>? = runCatching {
        val client = Rss.client.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url(URL + videoId).build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val data = JSONObject(resp.body?.string().orEmpty())
            data.optString("title") to data.optString("author_name")
        }
    }.getOrNull()
}
