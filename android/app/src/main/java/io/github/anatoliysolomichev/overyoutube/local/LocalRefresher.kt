package io.github.anatoliysolomichev.overyoutube.local

import android.util.Log
import io.github.anatoliysolomichev.overyoutube.youtube.YouTube
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
    private var passes = 0
    private var checks = 0
    private val _running = MutableStateFlow(false)
    private val _checking = MutableStateFlow(false)
    private val _progress = MutableStateFlow<Progress?>(null)
    private val _trouble = MutableStateFlow<Trouble?>(null)

    /** Обход идёт или ждёт своей очереди. */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** То же, но без длительностей, которые обход узнаёт после: каналы проверены —
     *  ролики в ленте уже все. */
    val checking: StateFlow<Boolean> = _checking.asStateFlow()

    /** Сколько каналов проверено из скольких. */
    data class Progress(val done: Int, val total: Int)

    /** Ход обхода; null — каналы сейчас не проверяются. */
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    /** Почему последний обход ничего не дал: нет связи или YouTube не отдал ни
     *  одного канала. */
    enum class Trouble { OFFLINE, REFUSED }

    /** null — обход удался, хотя бы частично. */
    val trouble: StateFlow<Trouble?> = _trouble.asStateFlow()

    internal fun factor(newest: Double?, now: Double): Int {
        if (newest == null || newest <= 0) return DORMANT
        val days = (now - newest) / 86_400
        return ACTIVITY.firstOrNull { (limit, _) -> days <= limit }?.second ?: DORMANT
    }

    internal fun isDue(due: LocalHub.Due, now: Double): Boolean {
        val checked = due.checkedAt ?: return true
        val backoff = min(1 shl min(due.failCount, 8), 16)
        // Ни одной удачной проверки — канал не заброшен, просто мы о нём ещё ничего не
        // знаем: подписался, а RSS ответил ошибкой. Ждать роликов два дня незачем.
        val factor = if (due.everOk) factor(due.newest, now) else 1
        return checked + BASE_SECONDS * factor * backoff <= now
    }

    /** Обход в фоне. all — все каналы сразу. false — обход уже идёт. queued —
     *  встать следом за идущим: подписки только что перенесли, в нём их ещё нет. */
    fun start(all: Boolean, queued: Boolean = false): Boolean {
        if (_running.value && !queued) return false
        // Отметка — с этой минуты, а не когда дойдёт очередь: экран, который ждёт
        // конца обхода, иначе решил бы, что он уже кончился.
        track(1, 1)
        LocalHub.scope.launch { pass(all) }
        return true
    }

    /** Только что подписался — сразу забрать его ролики. */
    fun startChannel(channelId: String) {
        track(1, 1)
        LocalHub.scope.launch {
            try {
                mutex.withLock { check(listOf(channelId)) }
            } finally {
                track(-1, -1)
            }
        }
    }

    /** Обход: кому пора (или все) и длительности новых роликов. */
    suspend fun run(all: Boolean) {
        track(1, 1)
        pass(all)
    }

    private suspend fun pass(all: Boolean) {
        var checked = 0
        try {
            mutex.withLock {
                val now = LocalHub.now()
                val channels = withContext(Dispatchers.IO) { LocalHub.channelsForRefresh() }
                    .filter { all || isDue(it, now) }
                    .map { it.channelId }
                if (channels.isNotEmpty()) {
                    val result = check(channels)
                    _trouble.value = result.trouble
                    Log.i(TAG, "каналов ${channels.size}, проверено ${result.good}, новых роликов ${result.fresh}")
                }
                track(0, -1)
                checked = 1
                if (_trouble.value != Trouble.OFFLINE) fillDurations()
            }
        } finally {
            track(-1, checked - 1)
        }
    }

    @Synchronized
    private fun track(pass: Int, check: Int) {
        passes += pass
        checks += check
        _running.value = passes > 0
        _checking.value = checks > 0
    }

    /**
     * Проверяет каналы. Ошибка YouTube — это про канал: он будет проверяться
     * реже. А нет связи — канал ни при чём: ему ничего не записываем, проверим в
     * следующий раз; не достучались несколько раз подряд — остальных и не пробуем.
     */
    private suspend fun check(channels: List<String>): Result = withContext(Dispatchers.IO) {
        val gate = Semaphore(PARALLEL)
        val enough = min(PARALLEL, channels.size)
        val lost = AtomicInteger()
        _progress.value = Progress(0, channels.size)
        try {
            val fresh = coroutineScope {
                channels.map { id ->
                    async {
                        gate.withPermit {
                            if (lost.get() >= enough) null else checkOne(id, lost).also {
                                _progress.update { it?.copy(done = it.done + 1) }
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            val trouble = when {
                lost.get() >= enough -> Trouble.OFFLINE
                fresh.isEmpty() -> Trouble.REFUSED
                else -> null
            }
            Result(good = fresh.size, fresh = fresh.sum(), trouble)
        } finally {
            _progress.value = null
        }
    }

    /** good — сколько каналов ответило, fresh — сколько в них новых роликов. */
    private class Result(val good: Int, val fresh: Int, val trouble: Trouble?)

    /** Один канал: сколько новых роликов; null — не ответил. lost — сколько раз
     *  подряд не было связи. */
    private fun checkOne(id: String, lost: AtomicInteger): Int? = try {
        val feed = Rss.fetch(id)
        lost.set(0)
        LocalHub.saveChecked(id, feed)
    } catch (e: Exception) {
        if (e is IOException && e !is Rss.FeedError) {
            lost.incrementAndGet()
        } else {
            lost.set(0)
            LocalHub.recordCheck(id, e.message ?: e.javaClass.simpleName, "")
        }
        null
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
