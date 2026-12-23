package io.github.anatoliysolomichev.overyoutube.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.data.Api
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.data.PositionBody
import io.github.anatoliysolomichev.overyoutube.data.StateBody
import io.github.anatoliysolomichev.overyoutube.someday.Someday
import io.github.anatoliysolomichev.overyoutube.youtube.NotPlayable
import io.github.anatoliysolomichev.overyoutube.youtube.Playable
import io.github.anatoliysolomichev.overyoutube.youtube.YouTube
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException

/**
 * Плеер на всё приложение: один ExoPlayer, очередь в порядке ленты, отметки
 * и позиции на сервере. Живёт в процессе приложения; PlaybackService
 * оборачивает его в MediaSession — для игры в фоне и управления из шторки.
 *
 * Очередь: играет текущий ролик, а следующий готовится заранее и добавляется
 * в плейлист плеера, чтобы переход был без паузы. Ссылки YouTube живут
 * несколько часов, поэтому дальше одного ролика вперёд не готовим.
 *
 * Откуда брать ролик: скачанный на телефон («Загрузки») — из файла;
 * лежащий на домашнем ПК — дома оттуда по Wi-Fi (PcLink): без запросов
 * к YouTube и без его проверки «не робот»; иначе — с YouTube. Не вышло —
 * тот же ролик следующим способом, с того же места.
 *
 * Рекламу, вшитую в видео, пропускает по разметке SponsorBlock.
 *
 * Качество с YouTube — из настроек (720p), для одного ролика его меняют
 * в плеере: те же ссылки, другой поток, с того же места.
 *
 * «Следующий» — с наушников, из шторки, с экрана — значит «пропустить»:
 * ролик из ленты уходит в историю удалённым (skip, SessionPlayer).
 *
 * Видео качается и декодируется, только пока его где-то видно: экран плеера,
 * плавающее окно над другими экранами, окно поверх других приложений. Иначе
 * играет один звук.
 */
@OptIn(UnstableApi::class)
object PlayerController {
    private const val TAG = "Player"
    private const val REPORT_EVERY_MS = 15_000L

    data class State(
        val current: FeedItem? = null,
        /** Что дальше — выше по ленте. */
        val upNext: List<FeedItem> = emptyList(),
        val loading: Boolean = false,
        /** Последняя неудача — ролик пропущен или не открылся. */
        val error: String? = null,
        val isPlaying: Boolean = false,
        val speed: Float = 1f,
        /** Таймер сна: когда остановиться (мс от эпохи) или «в конце ролика». */
        val sleepAt: Long? = null,
        val sleepAtEnd: Boolean = false,
        /** Откуда идёт текущий ролик. */
        val source: Source? = null,
        /** Ширина к высоте у видео; меньше 1 — вертикальное (Shorts). */
        val videoAspect: Float? = null,
        /** Похожие на текущий ролик (YouTube, не личные). */
        val related: List<FeedItem> = emptyList(),
        val relatedLoading: Boolean = false,
        /** Только что пропущенная реклама — с кнопкой «Вернуть». */
        val skipped: Skipped? = null,
        /** У ролика есть картинка: скачанное «только звук» — без неё. */
        val hasVideo: Boolean = true,
        /** Качество текущего ролика (720 — 720p); null — не известно или звук. */
        val quality: Int? = null,
        /** Какие ещё качества есть у YouTube — для выбора в плеере. Пусто —
         *  ролик идёт из файла (с ПК, с телефона): там качество как скачано. */
        val qualities: List<Int> = emptyList(),
    )

    enum class Source { YOUTUBE, PC, PHONE }

    data class Skipped(val videoId: String, val segment: SponsorBlock.Segment, val atMs: Long)

    /** Где остановился в ролике: лента рисует красную полоску сразу, не
     *  дожидаясь сервера. */
    data class Watched(val videoId: String, val position: Double, val duration: Int?)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Ролики, которые плеер досмотрел и отметил, — лента убирает их сразу. */
    private val _done = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val done: SharedFlow<String> = _done.asSharedFlow()

    private val _positions = MutableSharedFlow<Watched>(extraBufferCapacity = 16)
    val positions: SharedFlow<Watched> = _positions.asSharedFlow()

    var player: ExoPlayer? = null
        private set

    /** Для MediaSession и экранов: тот же плеер, но «следующий» — это skip(). */
    var sessionPlayer: Player? = null
        private set

    private lateinit var app: Context
    private val scope = MainScope()
    private var queue: List<FeedItem> = emptyList()
    private var index = 0
    private val inPlayer = mutableSetOf<String>()
    private val marked = mutableSetOf<String>()
    private val retried = mutableSetOf<String>()
    /** Откуда взят каждый ролик в плеере, и какие способы у ролика не сработали. */
    private val sourceOf = mutableMapOf<String, Source>()
    private val failedSources = mutableMapOf<String, MutableSet<Source>>()
    /** Похожие и разметка рекламы — по id ролика. */
    private val related = mutableMapOf<String, List<FeedItem>>()
    private val segments = ConcurrentHashMap<String, List<SponsorBlock.Segment>>()
    /** Отрезки, которые после «Вернуть» решено смотреть. */
    private val allowed = mutableSetOf<String>()
    /** Потоки роликов с YouTube: сменить качество и снова подготовить
     *  следующий ролик можно, не спрашивая YouTube заново. */
    private val resolved = LinkedHashMap<String, Playable>()
    /** Качество, выбранное в плеере, — для одного ролика. */
    private val qualityFor = mutableMapOf<String, Int>()
    /** Какое качество у ролика сейчас и какие ещё есть у YouTube. */
    private val qualityOf = mutableMapOf<String, Int>()
    private val qualitiesOf = mutableMapOf<String, List<Int>>()
    /** Где плеер был при прошлой проверке рекламы: пропуск — только когда
     *  ролик сам дошёл до начала отрезка, а не когда туда перемотали. */
    private var lastPosMs = -1L
    private var sponsorJob: Job? = null
    private var loadJob: Job? = null
    private var prefetchJob: Job? = null
    /** Какой ролик сейчас готовится заранее — чтобы не просить YouTube дважды. */
    private var prefetching: String? = null
    private var reportJob: Job? = null
    private var sleepJob: Job? = null
    /** Сколько окон с видео сейчас на экране и видно ли приложение вообще. */
    private var surfaces = 0
    private var foreground = false
    private var videoJob: Job? = null

    private val prefs by lazy { app.getSharedPreferences("player", Context.MODE_PRIVATE) }

    fun ensurePlayer(context: Context): ExoPlayer {
        player?.let { return it }
        app = context.applicationContext
        AppSettings.load(app)
        val exo = ExoPlayer.Builder(app)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            // Наушники выдернули — пауза, а не крик на весь вагон.
            .setHandleAudioBecomingNoisy(true)
            // С погасшим экраном не даём уснуть процессору и Wi-Fi.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
        exo.setPlaybackSpeed(prefs.getFloat("speed", 1f))
        exo.addListener(listener)
        player = exo
        sessionPlayer = SessionPlayer(exo) { skip() }
        _state.update { it.copy(speed = exo.playbackParameters.speed) }
        updateVideo()
        return exo
    }

    // --- очередь --------------------------------------------------------

    /** Играть items по порядку ленты, начиная с startAt. */
    fun play(context: Context, items: List<FeedItem>, startAt: Int = 0) {
        val exo = ensurePlayer(context)
        context.startService(Intent(context, PlaybackService::class.java))
        reportPosition()
        queue = items
        index = startAt
        // Снова в ленте (вернули из истории) — снова можно отметить.
        marked.removeAll(items.mapTo(HashSet()) { it.videoId })
        inPlayer.clear()
        retried.clear()
        failedSources.clear()
        exo.stop()
        exo.clearMediaItems()
        _state.update { it.copy(error = null) }
        load(index)
    }

    /** Следующий по ленте; текущий не отмечается. */
    fun next() {
        val exo = player ?: return
        reportPosition()
        if (exo.hasNextMediaItem()) exo.seekToNextMediaItem() else jumpTo(index + 1)
    }

    fun jumpTo(i: Int) {
        if (i !in queue.indices) return
        reportPosition()
        index = i
        inPlayer.clear()
        load(index)
    }

    fun jumpTo(item: FeedItem) = jumpTo(queue.indexOfFirst { it.videoId == item.videoId })

    /** Ролик из похожих — сейчас же; очередь ленты продолжится после него. */
    fun playNow(context: Context, item: FeedItem) {
        if (queue.isEmpty()) {
            play(context, listOf(item))
            return
        }
        reportPosition()
        marked -= item.videoId
        queue = queue.take(index + 1) + item + queue.drop(index + 1).filterNot { it.videoId == item.videoId }
        jumpTo(index + 1)
    }

    /** Похожие для ролика, который играет не с YouTube (с ПК или из файла):
     *  их приходится спросить отдельно. Ходит в YouTube — только по просьбе. */
    fun loadRelated() {
        val item = queue.getOrNull(index) ?: return
        if (related[item.videoId]?.isNotEmpty() == true || _state.value.relatedLoading) return
        _state.update { it.copy(relatedLoading = true) }
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                runCatching { YouTube.related(item.videoId) }
                    .onFailure { Log.w(TAG, "похожие не загрузились: ${it.message}") }
                    .getOrDefault(emptyList())
            }
            related[item.videoId] = list
            _state.update { it.copy(relatedLoading = false) }
            publish()
        }
    }

    /** «Вернуть» после пропуска рекламы: назад к началу отрезка, и он больше
     *  не пропускается. */
    fun undoSkip() {
        val skipped = _state.value.skipped ?: return
        allowed += skipped.segment.uuid
        val exo = player
        if (exo != null && exo.currentMediaItem?.mediaId == skipped.videoId) {
            exo.seekTo(skipped.segment.startMs)
        }
        _state.update { it.copy(skipped = null) }
    }

    fun clearSkipped(skipped: Skipped) {
        _state.update { if (it.skipped == skipped) it.copy(skipped = null) else it }
    }
    /**
     * «Пропустить»: кнопка «следующий» на наушниках, в шторке, на видео и
     * «Удалить» в плеере. Ролик из ленты не интересен — уходит в историю
     * удалённым, плеер идёт к следующему. Ролик не из ленты (из истории,
     * из «Загрузок») просто пропускается: решение по нему уже принято.
     */
    fun skip() {
        val item = queue.getOrNull(index) ?: return
        if (item.state == "new" || item.state == "started") mark(item, "dismissed")
        if (index + 1 < queue.size) next() else stop()
    }

    /** Ролик поменялся на сервере — например, ушёл в архив: в очереди тоже. */
    fun updateItem(videoId: String, transform: (FeedItem) -> FeedItem) {
        queue = queue.map { if (it.videoId == videoId) transform(it) else it }
        publish()
    }

    fun stop() {
        reportPosition()
        loadJob?.cancel()
        prefetchJob?.cancel()
        setSleepTimer(null)
        player?.run { stop(); clearMediaItems() }
        queue = emptyList()
        inPlayer.clear()
        _state.update { State(speed = it.speed) }
        if (::app.isInitialized) app.stopService(Intent(app, PlaybackService::class.java))
    }

    /** PlaybackService уничтожается — плеер больше не нужен. */
    fun release() {
        reportPosition()
        sleepJob?.cancel()
        videoJob?.cancel()
        player?.run { removeListener(listener); release() }
        player = null
        sessionPlayer = null
        queue = emptyList()
        inPlayer.clear()
        _state.update { State(speed = it.speed) }
    }

    // --- скорость, таймер сна, видео в фоне -------------------------------

    fun setSpeed(speed: Float) {
        player?.setPlaybackSpeed(speed)
        prefs.edit().putFloat("speed", speed).apply()
    }

    /**
     * Качество для текущего ролика — выбрали в плеере; следующие идут в
     * качестве из настроек. С YouTube — те же ссылки, другой поток, с того же
     * места. Ролик из файла (с ПК, скачанный) — дальше с YouTube.
     */
    fun setQuality(quality: Int) {
        val item = queue.getOrNull(index) ?: return
        val exo = player ?: return
        val kind = sourceOf[item.videoId]
        qualityFor[item.videoId] = quality
        if (kind == Source.YOUTUBE && qualityOf[item.videoId] == quality) return
        if (kind == Source.PC || kind == Source.PHONE) {
            failedSources.getOrPut(item.videoId) { mutableSetOf() } += kind
        }
        // Ролик ещё грузится — в плеере может стоять прежний: его место не берём.
        val here = exo.currentMediaItem?.mediaId == item.videoId
        load(index, keepPositionMs = exo.currentPosition.takeIf { here }, play = !here || exo.playWhenReady)
    }

    private fun wantedQuality(videoId: String): Int = qualityFor[videoId] ?: AppSettings.playQuality.value

    /** minutes: null — выключить, 0 — в конце ролика, иначе через N минут. */
    fun setSleepTimer(minutes: Int?) {
        sleepJob?.cancel()
        player?.pauseAtEndOfMediaItems = minutes == 0
        when (minutes) {
            null -> _state.update { it.copy(sleepAt = null, sleepAtEnd = false) }
            0 -> _state.update { it.copy(sleepAt = null, sleepAtEnd = true) }
            else -> {
                val ms = minutes * 60_000L
                _state.update { it.copy(sleepAt = System.currentTimeMillis() + ms, sleepAtEnd = false) }
                sleepJob = scope.launch {
                    delay(ms)
                    player?.pause()
                    _state.update { it.copy(sleepAt = null) }
                }
            }
        }
    }

    /** Окно с видео появилось (true) или закрылось (false): экран плеера,
     *  плавающее окно, окно поверх других приложений. */
    fun attachSurface(attached: Boolean) {
        surfaces = (surfaces + if (attached) 1 else -1).coerceAtLeast(0)
        updateVideo()
    }

    /** Приложение на экране (onStart) или ушло в фон, экран погас (onStop). */
    fun setForeground(visible: Boolean) {
        foreground = visible
        updateVideo()
    }

    private fun updateVideo() {
        videoJob?.cancel()
        if (surfaces > 0 && foreground) {
            setVideoEnabled(true)
            return
        }
        // При переходе между экранами одно окно закрывается раньше, чем
        // открывается другое: видео выключаем, только если окна нет и спустя
        // секунду, — иначе картинка дёргалась бы на каждом переходе.
        videoJob = scope.launch {
            delay(1_500)
            setVideoEnabled(false)
        }
    }

    /** Видео не видно — видеодорожку не качаем и не декодируем. */
    private fun setVideoEnabled(enabled: Boolean) {
        val exo = player ?: return
        val disabled = C.TRACK_TYPE_VIDEO in exo.trackSelectionParameters.disabledTrackTypes
        if (disabled == !enabled) return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled)
            .build()
    }

    fun currentPositionSec(): Int = ((player?.currentPosition ?: 0) / 1000).toInt()

    /** Где играет и сколько длится, мс; длительность 0 — ещё не известна. */
    fun progressMs(): Pair<Long, Long> {
        val exo = player ?: return 0L to 0L
        val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
        return exo.currentPosition.coerceAtLeast(0) to duration
    }

    // --- загрузка роликов ---------------------------------------------------

    private class Built(
        val source: MediaSource,
        val kind: Source,
        val related: List<FeedItem>? = null,
        val quality: Int? = null,
        val qualities: List<Int> = emptyList(),
    )

    private suspend fun buildSource(item: FeedItem): Built {
        val failed = failedSources[item.videoId].orEmpty().toSet()
        // Ролик уже на ПК, а мы дома — берём оттуда.
        val tryPc = item.cache == "cached" && Source.PC !in failed
        return withContext(Dispatchers.IO) {
            // Скачан на телефон — из файла, без сети вовсе.
            if (Source.PHONE !in failed) {
                Someday.files(app, item.videoId)?.let { (video, audio) ->
                    val quality = Someday.meta(app, item.videoId)?.quality?.removeSuffix("p")?.toIntOrNull()
                    return@withContext Built(Sources.localSource(video, audio, item), Source.PHONE,
                        quality = quality.takeIf { video != null })
                }
            }
            if (tryPc) {
                PcLink.mediaUrl(app, item.videoId)?.let { url ->
                    return@withContext Built(Sources.pcSource(url, item), Source.PC)
                }
            }
            val wanted = wantedQuality(item.videoId)
            val playable = cachedPlayable(item.videoId)
                ?: YouTube.resolve(item.videoId, maxHeight = wanted).also(::rememberPlayable)
            val video = YouTube.pickVideo(playable.videoStreams, wanted) ?: playable.video
            Built(
                Sources.mediaSource(playable.copy(video = video), item.thumbnail.ifEmpty { null }),
                Source.YOUTUBE,
                related = playable.related,
                quality = video?.let(YouTube::qualityOf),
                qualities = playable.qualities,
            )
        }
    }

    private fun noteSource(item: FeedItem, built: Built) {
        sourceOf[item.videoId] = built.kind
        built.related?.let { related[item.videoId] = it }
        if (built.quality != null) qualityOf[item.videoId] = built.quality else qualityOf -= item.videoId
        qualitiesOf[item.videoId] = built.qualities
        fetchSegments(item.videoId)
    }

    private fun cachedPlayable(videoId: String): Playable? = synchronized(resolved) {
        val p = resolved[videoId] ?: return null
        if (fresh(p)) p else null.also { resolved -= videoId }
    }

    private fun rememberPlayable(p: Playable) = synchronized(resolved) {
        resolved -= p.videoId
        resolved[p.videoId] = p
        while (resolved.size > 8) resolved -= resolved.keys.first()
    }

    private fun forgetPlayable(videoId: String) = synchronized(resolved) { resolved -= videoId }

    /** Ссылки YouTube сами говорят, до какого времени живут (expire, в
     *  секундах): брать их снова — пока до конца больше получаса. */
    private fun fresh(p: Playable): Boolean {
        val expire = Uri.parse(p.audio.content).getQueryParameter("expire")?.toLongOrNull() ?: return false
        return expire * 1000 - System.currentTimeMillis() > 30 * 60_000L
    }

    /** Разметка рекламы: у скачанного — из файла, иначе у SponsorBlock. */
    private fun fetchSegments(videoId: String) {
        if (segments.containsKey(videoId)) return
        Someday.segments(app, videoId)?.let {
            segments[videoId] = it
            return
        }
        segments[videoId] = emptyList()
        scope.launch(Dispatchers.IO) { segments[videoId] = SponsorBlock.segments(videoId) }
    }

    /** Дошли до начала рекламного отрезка — прыжок в его конец. */
    private fun checkSponsor() {
        val exo = player ?: return
        val id = exo.currentMediaItem?.mediaId ?: return
        val pos = exo.currentPosition
        val last = if (lastPosMs < 0) pos - 1 else lastPosMs
        lastPosMs = pos
        val duration = exo.duration.takeIf { it != C.TIME_UNSET }
        val segment = segments[id].orEmpty().firstOrNull {
            it.uuid !in allowed && last < it.startMs + 1 && pos >= it.startMs && pos < it.endMs &&
                SponsorBlock.fits(it, duration)
        } ?: return
        Log.i(TAG, "пропускаю рекламу в $id: ${segment.startMs}–${segment.endMs}")
        exo.seekTo(segment.endMs)
        lastPosMs = segment.endMs
        _state.update { it.copy(skipped = Skipped(id, segment, System.currentTimeMillis())) }
    }

    private fun resumeMs(item: FeedItem): Long {
        val duration = item.duration ?: Int.MAX_VALUE
        return if (item.position > 5 && item.position < duration - 10) (item.position * 1000).toLong() else 0
    }

    /** play = false — подготовить и не запускать (сменили качество на паузе). */
    private fun load(i: Int, keepPositionMs: Long? = null, play: Boolean = true) {
        val item = queue.getOrNull(i) ?: return
        loadJob?.cancel()
        prefetchJob?.cancel()
        prefetching = null
        // Прежний ролик пропустили или выбрали другой — он замолкает сразу. Иначе,
        // не загрузись новый (YouTube просит доказать, что не робот), продолжал бы
        // играть пропущенный — уже удалённый из ленты.
        player?.let { exo ->
            if (exo.currentMediaItem?.mediaId != item.videoId) exo.stop()
        }
        publish(loading = true)
        loadJob = scope.launch {
            val built = try {
                buildSource(item)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                skip(item, e)
                return@launch
            }
            val exo = player ?: return@launch
            noteSource(item, built)
            exo.setMediaSource(built.source, keepPositionMs ?: resumeMs(item))
            inPlayer.clear()
            inPlayer += item.videoId
            exo.prepare()
            if (play) exo.play()
            publish(loading = false)
            prefetch()
        }
    }

    private fun prefetch() {
        val next = queue.getOrNull(index + 1) ?: return
        if (next.videoId in inPlayer || next.videoId == prefetching) return
        prefetchJob?.cancel()
        prefetching = next.videoId
        prefetchJob = scope.launch {
            val built = try {
                buildSource(next)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // Не страшно: когда дойдёт очередь, попробуем ещё раз — и
                // если опять не выйдет, ролик будет пропущен с объяснением.
                Log.w(TAG, "заранее не подготовился ${next.videoId}: ${e.message}")
                return@launch
            } finally {
                if (prefetching == next.videoId) prefetching = null
            }
            if (queue.getOrNull(index + 1)?.videoId == next.videoId) {
                noteSource(next, built)
                player?.addMediaSource(built.source)
                inPlayer += next.videoId
            }
        }
    }

    /** Ролик не играется — говорим почему и идём дальше. */
    private fun skip(item: FeedItem, e: Exception) {
        val why = describe(e)
        Log.w(TAG, "не играется ${item.videoId}: $why", e)
        _state.update { it.copy(error = "«${item.title.orEmpty().take(60)}»: $why") }
        // «Докажи, что не робот» — это про весь IP, а не про ролик: следующие
        // ролики с YouTube не откроются тоже, а каждая попытка только продлевает
        // запрет. Но то, что лежит на ПК, YouTube не нужно: дома идём к нему.
        if (isBotCheck(e)) {
            publish(loading = false)
            nextFromPc(item)
            return
        }
        if (index + 1 < queue.size) {
            index += 1
            load(index)
        } else {
            publish(loading = false)
        }
    }

    /** YouTube не пускает — следующий по ленте ролик, который лежит на ПК, если
     *  ПК рядом. Пропущенный остаётся в ленте непросмотренным. */
    private fun nextFromPc(failed: FeedItem) {
        val at = index
        val list = queue
        val next = (at + 1 until list.size).firstOrNull {
            list[it].cache == "cached" && Source.PC !in failedSources[list[it].videoId].orEmpty()
        } ?: return
        scope.launch {
            val home = withContext(Dispatchers.IO) { PcLink.isHome(app) }
            // Пока проверяли, могли выбрать другой ролик — тогда не вмешиваемся.
            if (!home || index != at || queue !== list) return@launch
            _state.update {
                it.copy(error = "«${failed.title.orEmpty().take(60)}»: YouTube просит доказать, " +
                    "что ты не робот, — ролик остался в ленте. Пока играет то, что есть на ПК")
            }
            index = next
            load(index)
        }
    }

    private fun isBotCheck(e: Throwable): Boolean =
        e is SignInConfirmNotBotException || e is ReCaptchaException ||
            e.cause?.let(::isBotCheck) == true

    private fun describe(e: Throwable): String = when {
        e is NotPlayable -> e.message.orEmpty()
        isBotCheck(e) -> "YouTube временно просит доказать, что ты не робот (так бывает после " +
            "частых запросов с домашнего IP). Пока — «Открыть в YouTube»; обычно проходит за час-другой"
        e is AgeRestrictedContentException -> "ролик 18+ — без входа в аккаунт YouTube его не отдаёт"
        e is GeographicRestrictionException -> "ролик недоступен в этой стране"
        e is PrivateContentException -> "ролик скрыт автором"
        e is ContentNotAvailableException -> "ролик недоступен: ${e.message?.take(80)}"
        e is IOException -> "нет связи с YouTube"
        else -> e.message?.take(120) ?: e.javaClass.simpleName
    }

    // --- отметки и позиции на сервере ---------------------------------------

    /** Досмотрел до конца. Ролик из истории, уже отправленный в архив, так
     *  и остаётся в архиве: иначе сервер не уберёт его копию с ПК. */
    private fun markWatched(item: FeedItem) {
        if (item.state != "archived") mark(item, "watched")
    }

    private fun mark(item: FeedItem, state: String) {
        if (!marked.add(item.videoId)) return
        scope.launch {
            runCatching { Api.feed.setState(item.videoId, StateBody(state)) }
                .onFailure { Log.w(TAG, "отметка не дошла: ${it.message}") }
            _done.emit(item.videoId)
        }
    }

    private fun reportPosition() {
        val exo = player ?: return
        val id = exo.currentMediaItem?.mediaId ?: return
        if (id in marked) return
        val position = exo.currentPosition / 1000.0
        if (position < 5) return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET }?.div(1000)?.toInt()
        queue = queue.map { if (it.videoId == id) it.copy(position = position, duration = duration) else it }
        _positions.tryEmit(Watched(id, position, duration))
        scope.launch {
            runCatching { Api.feed.setPosition(id, PositionBody(position, duration)) }
        }
    }

    private fun publish(loading: Boolean = _state.value.loading) {
        val current = queue.getOrNull(index)
        _state.update {
            it.copy(
                current = current,
                upNext = queue.drop(index + 1).take(30),
                loading = loading,
                isPlaying = player?.isPlaying == true,
                source = current?.let { c -> sourceOf[c.videoId] },
                related = current?.let { c -> related[c.videoId] }.orEmpty(),
                quality = current?.let { c -> qualityOf[c.videoId] },
                qualities = current?.let { c -> qualitiesOf[c.videoId] }.orEmpty(),
            )
        }
    }

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val id = mediaItem?.mediaId ?: return
            val newIndex = queue.indexOfFirst { it.videoId == id }
            if (newIndex < 0) return
            val previous = queue.getOrNull(index)
            // Сам перешёл к следующему — значит, прежний досмотрен до конца.
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && previous != null && previous.videoId != id) {
                markWatched(previous)
            }
            index = newIndex
            lastPosMs = -1
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
                resumeMs(queue[index]).takeIf { it > 0 }?.let { player?.seekTo(it) }
            }
            publish()
            prefetch()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_ENDED) return
            // Кончился последний ролик плейлиста — заранее следующий не
            // подготовился. Отмечаем и берём его сейчас.
            queue.getOrNull(index)?.let(::markWatched)
            // Встал на паузу сам — по таймеру сна «в конце ролика»: дальше не идём.
            if (player?.playWhenReady == false) {
                publish(loading = false)
                return
            }
            if (index + 1 < queue.size) {
                index += 1
                load(index)
            } else {
                publish(loading = false)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // Таймер «в конце ролика»: плеер встал на последнем кадре.
            if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                queue.getOrNull(index)?.let(::markWatched)
                setSleepTimer(null)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            publish()
            sponsorJob?.cancel()
            if (isPlaying) {
                sponsorJob = scope.launch {
                    while (isActive) {
                        checkSponsor()
                        delay(250)
                    }
                }
            }
            reportJob?.cancel()
            if (isPlaying) {
                reportJob = scope.launch {
                    while (isActive) {
                        delay(REPORT_EVERY_MS)
                        reportPosition()
                    }
                }
            } else {
                reportPosition()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val item = queue.getOrNull(index) ?: return
            // С ПК не играет — уснул, ушли из дома, копию как раз стёрли; файл
            // на телефоне испорчен. Тот же ролик следующим способом, с того же
            // места; попытку YouTube это не тратит.
            val kind = sourceOf[item.videoId]
            if (kind == Source.PC || kind == Source.PHONE) {
                Log.w(TAG, "$kind не играет, беру иначе: ${error.errorCodeName}")
                failedSources.getOrPut(item.videoId) { mutableSetOf() } += kind
                sourceOf -= item.videoId
                if (kind == Source.PC) PcLink.forget()
                load(index, keepPositionMs = player?.currentPosition ?: 0)
                return
            }
            // Ссылки YouTube живут несколько часов: после долгой паузы сервер
            // отвечает 403. Берём свежие и продолжаем с того же места.
            if (retried.add(item.videoId)) {
                Log.w(TAG, "ошибка плеера, беру свежие ссылки: ${error.errorCodeName}")
                forgetPlayable(item.videoId)
                load(index, keepPositionMs = player?.currentPosition ?: 0)
            } else {
                skip(item, error)
            }
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            _state.update { it.copy(speed = playbackParameters.speed) }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            // Перемотали сами — в рекламу, значит, хотят её видеть.
            if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            ) {
                lastPosMs = newPosition.positionMs
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            // Пустой список — ролик ещё грузится: прежнее значение честнее.
            if (tracks.groups.isEmpty()) return
            val hasVideo = tracks.containsType(C.TRACK_TYPE_VIDEO)
            if (hasVideo != _state.value.hasVideo) _state.update { it.copy(hasVideo = hasVideo) }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            // Нули приходят, когда видеодорожку выключили (экран погас), —
            // прежнее значение тогда честнее.
            if (videoSize.width <= 0 || videoSize.height <= 0) return
            val aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
            _state.update { it.copy(videoAspect = aspect) }
            // Из файла (с ПК, скачанный) качество видно только по кадру. У потока
            // YouTube оно известно заранее — по подписи.
            val id = player?.currentMediaItem?.mediaId ?: return
            if (sourceOf[id] != Source.YOUTUBE) {
                qualityOf[id] = YouTube.snapQuality(minOf(videoSize.width, videoSize.height))
                publish()
            }
        }
    }
}
