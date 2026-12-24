package io.github.anatoliysolomichev.overyoutube.player

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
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
import androidx.media3.datasource.HttpDataSource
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
import kotlinx.coroutines.channels.BufferOverflow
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
 * Пропала связь — ролик ни при чём: плеер стоит на месте, ждёт её и
 * продолжает (awaitRetry, Recovery.kt), к следующему не переходит. Так можно
 * ходить по дому от одного Wi-Fi к другому.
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
    /** Сколько ждать связь; дальше ролик встаёт на паузу на том же месте. */
    private const val PATIENCE_MS = 10 * 60_000L
    /** Столько проиграл подряд — связь наладилась, прежние обрывы не в счёт. */
    private const val STEADY_MS = 5_000L
    /** Новой сети нужна секунда, чтобы заработать. */
    private const val SETTLE_MS = 700L
    /** Сколько раз подряд ролику оборваться с ПК, чтобы взять его с YouTube. */
    private const val PC_TRIES = 2
    /** Сколько раз пробовать подготовить следующий ролик заранее. */
    private const val AHEAD_TRIES = 10
    /** Играет чужой звук — как часто проверять, не кончился ли. */
    private const val OTHER_SOUND_MS = 5_000L

    data class State(
        val current: FeedItem? = null,
        /** Что дальше — выше по ленте. */
        val upNext: List<FeedItem> = emptyList(),
        val loading: Boolean = false,
        /** Связь пропала: ролик стоит на своём месте и ждёт её. */
        val waiting: Boolean = false,
        /** Последняя неудача — ролик не открылся или встал без связи. */
        val error: String? = null,
        val isPlaying: Boolean = false,
        /** Играет или заиграет, как только догрузится: на кнопке — «пауза». */
        val wantsPlay: Boolean = false,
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

    /** Ролик перемотали — полоса на экране переставит кружок сразу, а не через
     *  полсекунды, когда снова посмотрит, где ролик. */
    private val _moved = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val moved: SharedFlow<Unit> = _moved.asSharedFlow()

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
    /** Каким роликам брали свежие ссылки взамен отвергнутых. */
    private val refreshes = mutableMapOf<String, Refresh>()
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
    private val resolved = LinkedHashMap<String, Links>()
    /** Качество, выбранное в плеере, — для одного ролика. */
    private val qualityFor = mutableMapOf<String, Int>()
    /** Какое качество у ролика сейчас и какие ещё есть у YouTube. */
    private val qualityOf = mutableMapOf<String, Int>()
    private val qualitiesOf = mutableMapOf<String, List<Int>>()
    /** Где плеер был при прошлой проверке рекламы: пропуск — только когда
     *  ролик сам дошёл до начала отрезка, а не когда туда перемотали. */
    private var lastPosMs = -1L
    /** Перемотали, пока ролик ещё готовился: какой и куда — оттуда он и начнётся. */
    private var startAt: Pair<String, Long>? = null
    private var sponsorJob: Job? = null
    private var loadJob: Job? = null
    private var prefetchJob: Job? = null
    /** Какой ролик сейчас готовится заранее — чтобы не просить YouTube дважды. */
    private var prefetching: String? = null
    private var reportJob: Job? = null
    private var sleepJob: Job? = null
    /** Сколько попыток подряд сорвалось без связи и когда это началось. */
    private var tries = 0
    private var stuckSince = 0L
    /** Какой была сеть (NetworkWatch.changes) при последней попытке. */
    private var triedOn = 0
    /** Что уже показано уведомлению: какой ролик готовится и занят ли плеер. */
    private var sessionSaw: Pair<String?, Boolean>? = null
    /** Сколько окон с видео сейчас на экране и видно ли приложение вообще. */
    private var surfaces = 0
    private var foreground = false
    private var videoJob: Job? = null

    private val prefs by lazy { app.getSharedPreferences("player", Context.MODE_PRIVATE) }
    private val audio by lazy { app.getSystemService(AudioManager::class.java) }

    /** Экран погашен, а ролик готовится или ждёт связь: ExoPlayer процессор в
     *  это время не держит, и ожидание замерло бы вместе с ним. */
    private val awake by lazy {
        app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "overyoutube:waiting")
            .apply { setReferenceCounted(false) }
    }

    /** Чего ExoPlayer сам не знает — для уведомления, наушников и экранов. */
    private val sessionHost = object : SessionPlayer.Host {
        override val busy get() = _state.value.loading || _state.value.waiting
        override val pending get() = pending()
        override fun resumeMs(item: FeedItem) = PlayerController.resumeMs(item)
        override fun onNext() = skip()
        override fun onPlay(play: Boolean) = resume(play)
    }

    fun ensurePlayer(context: Context): ExoPlayer {
        player?.let { return it }
        app = context.applicationContext
        AppSettings.load(app)
        NetworkWatch.start(app)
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
        sessionPlayer = SessionPlayer(exo, sessionHost)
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
        refreshes.clear()
        failedSources.clear()
        // Сразу «готовится»: уведомление не должно мигнуть остановленным плеером.
        _state.update { it.copy(error = null, loading = true, waiting = false) }
        exo.stop()
        exo.clearMediaItems()
        load(index, play = true)
    }

    /** Следующий по ленте; текущий не отмечается. */
    fun next() {
        val exo = player ?: return
        reportPosition()
        // Плеер стоит без связи — перемотка на следующий его бы не запустила.
        val ready = exo.hasNextMediaItem() && exo.playbackState != Player.STATE_IDLE
        if (ready) exo.seekToNextMediaItem() else jumpTo(index + 1)
    }

    fun jumpTo(i: Int) {
        if (i !in queue.indices) return
        reportPosition()
        index = i
        inPlayer.clear()
        // Выбрали другой ролик — что было с прежним, уже не важно.
        _state.update { it.copy(error = null) }
        load(index, play = true)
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
        queue = emptyList()
        startAt = null
        inPlayer.clear()
        player?.run { stop(); clearMediaItems() }
        _state.update { State(speed = it.speed) }
        publish()
        if (::app.isInitialized) app.stopService(Intent(app, PlaybackService::class.java))
    }

    /** PlaybackService уничтожается — плеер больше не нужен. */
    fun release() {
        reportPosition()
        loadJob?.cancel()
        prefetchJob?.cancel()
        sleepJob?.cancel()
        videoJob?.cancel()
        if (player != null && awake.isHeld) awake.release()
        player?.run { removeListener(listener); release() }
        player = null
        sessionPlayer = null
        sessionSaw = null
        queue = emptyList()
        inPlayer.clear()
        _state.update { State(speed = it.speed) }
    }

    // --- пауза, скорость, таймер сна, видео в фоне --------------------------

    /** Кнопка ▶/❚❚ на экране. Пауза работает и пока ролик догружается или
     *  ждёт связь. */
    fun togglePlay() {
        if (_state.value.wantsPlay) player?.pause() else resume()
    }

    /** ▶ — с экрана, из шторки, с наушников. Ролик встал без связи — пробуем
     *  сразу, с того же места. play = false — только подготовить. */
    fun resume(play: Boolean = true) {
        val exo = player ?: return
        val item = queue.getOrNull(index) ?: return
        if (play) exo.play()
        if (play && exo.playbackState == Player.STATE_ENDED) exo.seekToDefaultPosition()
        if (exo.playbackState != Player.STATE_IDLE) return
        // Готовится — заиграет сам, а ждёт связь — ждать следующей попытки незачем.
        if (loadJob?.isActive == true && !_state.value.waiting) return
        tries = 0
        _state.update { it.copy(error = null) }
        loadJob?.cancel()
        loadJob = scope.launch { again(item) }
    }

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
        load(index, keepPosition = true)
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

    fun currentPositionSec(): Int = (progressMs().first / 1000).toInt()

    /** Где играет и сколько длится, мс; длительность 0 — не известна. Ролик ещё
     *  готовится — откуда он пойдёт: в плеере пока прежний. */
    fun progressMs(): Pair<Long, Long> {
        val exo = player ?: return 0L to 0L
        val known = (queue.getOrNull(index)?.duration ?: 0) * 1000L
        pending()?.let { return resumeMs(it) to known }
        val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: known
        return exo.currentPosition.coerceAtLeast(0) to duration
    }

    /** Перемотка полосой. Ролик ещё готовится — начнётся с этого места. */
    fun seekTo(positionMs: Long) {
        val item = pending()
        if (item == null) {
            player?.seekTo(positionMs)
            return
        }
        startAt = item.videoId to positionMs
        _moved.tryEmit(Unit)
        (sessionPlayer as? SessionPlayer)?.refresh()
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
            val network = NetworkWatch.changes
            val playable = cachedPlayable(item.videoId)
                ?: YouTube.resolve(item.videoId, maxHeight = wanted).also { rememberPlayable(it, network) }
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

    /** Потоки ролика и сеть, в которой их взяли (NetworkWatch.changes). */
    private class Links(val playable: Playable, val network: Int)

    /** Прежние ссылки, если годятся: взяты недавно и в этой же сети. */
    private fun cachedPlayable(videoId: String): Playable? = synchronized(resolved) {
        resolved[videoId]?.takeIf { it.network == NetworkWatch.changes && fresh(it.playable) }?.playable
    }

    /** Ещё могут играть: в другой сети — как повезёт, но проверить дешевле, чем
     *  просить новые. */
    private fun hasLinks(videoId: String): Boolean = synchronized(resolved) {
        resolved[videoId]?.let { fresh(it.playable) } == true
    }

    private fun rememberPlayable(p: Playable, network: Int) = synchronized(resolved) {
        resolved -= p.videoId
        resolved[p.videoId] = Links(p, network)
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
        startAt?.let { (id, ms) -> if (id == item.videoId) return ms }
        val duration = item.duration ?: Int.MAX_VALUE
        return if (item.position > 5 && item.position < duration - 10) (item.position * 1000).toLong() else 0
    }

    /**
     * Готовит ролик i и ставит его в плеер. keepPosition — если в плеере он же,
     * то с того же места. play — играть ли потом; дальше это помнит сам плеер:
     * пауза, нажатая, пока ролик готовится, паузой и останется.
     */
    private fun load(
        i: Int,
        keepPosition: Boolean = false,
        play: Boolean = player?.playWhenReady == true,
    ) {
        val item = queue.getOrNull(i) ?: return
        val exo = player ?: return
        loadJob?.cancel()
        prefetchJob?.cancel()
        prefetching = null
        if (startAt?.first != item.videoId) startAt = null
        publish(loading = true, waiting = false)
        // Прежний ролик пропустили или выбрали другой — он замолкает сразу. Иначе,
        // не загрузись новый (YouTube просит доказать, что не робот), продолжал бы
        // играть пропущенный — уже удалённый из ленты.
        if (exo.currentMediaItem?.mediaId != item.videoId) {
            exo.stop()
            tries = 0
        }
        exo.playWhenReady = play
        loadJob = scope.launch { open(item, keepPosition) }
    }

    /** Источник ролика — и в плеер. Нет связи — ждёт её, а не идёт к следующему. */
    private suspend fun open(item: FeedItem, keepPosition: Boolean) {
        while (true) {
            triedOn = NetworkWatch.changes
            val built = try {
                buildSource(item)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // Сеть сменилась, пока спрашивали, — ответ мог прийти не весь.
                val torn = NetworkWatch.changes != triedOn && !isBotCheck(e) && e !is ContentNotAvailableException
                if (!connectionLost(e) && !torn) {
                    skip(item, e)
                    return
                }
                Log.w(TAG, "нет связи, жду с ${item.videoId}: ${e.message}")
                if (!awaitRetry(item)) return
                continue
            }
            start(item, built, keepPosition)
            return
        }
    }

    private fun start(item: FeedItem, built: Built, keepPosition: Boolean) {
        val exo = player ?: return
        noteSource(item, built)
        // Место берём сейчас, а не когда начали готовить: пока ждали связь, ролик
        // могли перемотать, а при смене качества он ещё и играл.
        val here = exo.currentMediaItem?.mediaId == item.videoId
        exo.setMediaSource(built.source, if (keepPosition && here) exo.currentPosition else resumeMs(item))
        startAt = null
        inPlayer.clear()
        inPlayer += item.videoId
        exo.prepare()
        publish(loading = false)
        prefetch()
    }

    private fun prefetch() {
        val next = queue.getOrNull(index + 1) ?: return
        if (next.videoId in inPlayer || next.videoId == prefetching) return
        prefetchJob?.cancel()
        prefetching = next.videoId
        prefetchJob = scope.launch {
            val built = try {
                buildAhead(next)
            } finally {
                if (prefetching == next.videoId) prefetching = null
            }
            if (built != null && queue.getOrNull(index + 1)?.videoId == next.videoId) {
                noteSource(next, built)
                player?.addMediaSource(built.source)
                inPlayer += next.videoId
            }
        }
    }

    /** Следующий — заранее. Нет связи — ещё раз, когда она сменится, или погодя:
     *  текущий ещё играет, спешить некуда. */
    private suspend fun buildAhead(next: FeedItem): Built? {
        for (attempt in 1..AHEAD_TRIES) {
            val network = NetworkWatch.changes
            try {
                return buildSource(next)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // Не страшно: когда дойдёт очередь, попробуем ещё раз — и
                // если опять не выйдет, ролик будет пропущен с объяснением.
                Log.w(TAG, "заранее не подготовился ${next.videoId}: ${e.message}")
                if (!connectionLost(e)) return null
                if (NetworkWatch.awaitChange(network, timeoutMs = attempt * 15_000L)) delay(SETTLE_MS)
            }
        }
        return null
    }

    // --- пропала связь ------------------------------------------------------

    /** Ролик оборвался: дождаться связи и продолжить с того же места. */
    private fun recover(item: FeedItem) {
        loadJob?.cancel()
        // Сразу, а не когда проснётся корутина: уведомление не успеет решить,
        // что плеер встал насовсем.
        publish(loading = false, waiting = player?.playWhenReady == true)
        loadJob = scope.launch { if (awaitRetry(item)) again(item) }
    }

    /**
     * Ждёт, чтобы попробовать снова: сменилась сеть — сразу, не сменилась — всё
     * реже. false — больше не пробуем: ролик на паузе (поставили сами или вышло
     * терпение), с того же места его продолжит ▶ (resume).
     */
    private suspend fun awaitRetry(item: FeedItem): Boolean {
        if (tries == 0) stuckSince = SystemClock.elapsedRealtime()
        fun tired() = SystemClock.elapsedRealtime() - stuckSince > PATIENCE_MS
        val exo = player ?: return false
        if (!exo.playWhenReady || tired()) {
            park(item, tired())
            return false
        }
        publish(waiting = true)
        if (NetworkWatch.awaitChange(triedOn, retryDelayMs(tries++))) {
            // Новой сети первая попытка может и не удаться — дальше снова часто.
            tries = 1
            delay(SETTLE_MS)
        }
        // Пока ждали, включили другой звук — не перебиваем его.
        while (audio.isMusicActive && !exo.isPlaying) {
            if (tired()) {
                park(item, tired = true)
                return false
            }
            delay(OTHER_SOUND_MS)
        }
        return true
    }

    /** Больше не ждём. Связи не было долго — пауза и объяснение: сам ролик через
     *  час уже не включится. */
    private fun park(item: FeedItem, tired: Boolean) {
        tries = 0
        publish(loading = false, waiting = false)
        // Меняли качество, а ролик играет и без новой связи — пусть играет.
        if (!tired || player?.playbackState != Player.STATE_IDLE) return
        _state.update {
            it.copy(error = "Связи нет уже ${PATIENCE_MS / 60_000} минут — «${item.title.orEmpty().take(60)}» " +
                "на паузе. Появится — нажми ▶, продолжит с того же места")
        }
        player?.pause()
    }

    /** Ещё попытка на том же месте. Ссылки YouTube прежние: свежие возьмём, только
     *  если сервер эти отвергнет. С ПК — заново выясняем, рядом ли он. */
    private suspend fun again(item: FeedItem) {
        val exo = player ?: return
        triedOn = NetworkWatch.changes
        val here = exo.currentMediaItem?.mediaId == item.videoId
        if (here && sourceOf[item.videoId] == Source.YOUTUBE && hasLinks(item.videoId)) {
            exo.prepare()
        } else {
            publish(loading = true)
            open(item, keepPosition = true)
        }
    }

    /** Играет без остановок — прежние обрывы забыты. */
    private fun steady() {
        tries = 0
        val id = queue.getOrNull(index)?.videoId ?: return
        refreshes[id]?.let { refreshes[id] = it.played() }
    }

    /** Ролик, который ещё готовится: в плеере пока прежний или пусто. */
    private fun pending(): FeedItem? =
        queue.getOrNull(index)?.takeIf { it.videoId != player?.currentMediaItem?.mediaId }

    /** Ролик не играется — говорим почему и идём дальше. */
    private fun skip(item: FeedItem, e: Exception) {
        val why = describe(e)
        Log.w(TAG, "не играется ${item.videoId}: $why", e)
        _state.update { it.copy(error = "Не открылся «${item.title.orEmpty().take(60)}»: $why") }
        // «Докажи, что не робот» — это про весь IP, а не про ролик: следующие
        // ролики с YouTube не откроются тоже, а каждая попытка только продлевает
        // запрет. Но то, что лежит на ПК, YouTube не нужно: дома идём к нему.
        if (isBotCheck(e)) {
            publish(loading = false, waiting = false)
            nextFromPc(item)
            return
        }
        if (index + 1 < queue.size) {
            index += 1
            load(index)
        } else {
            publish(loading = false, waiting = false)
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
                it.copy(error = "Не открылся «${failed.title.orEmpty().take(60)}»: YouTube просит доказать, " +
                    "что ты не робот, — ролик остался в ленте. Пока играет то, что есть на ПК")
            }
            index = next
            load(index)
        }
    }

    private fun isBotCheck(e: Throwable): Boolean =
        e is SignInConfirmNotBotException || e is ReCaptchaException ||
            e.cause?.let(::isBotCheck) == true

    private fun httpStatus(e: Throwable): Int? = generateSequence(e) { it.cause }.take(10)
        .firstNotNullOfOrNull { (it as? HttpDataSource.InvalidResponseCodeException)?.responseCode }

    private fun describe(e: Throwable): String = when {
        e is NotPlayable -> e.message.orEmpty()
        isBotCheck(e) -> "YouTube временно просит доказать, что ты не робот (так бывает после " +
            "частых запросов с домашнего IP). Пока — «Открыть в YouTube»; обычно проходит за час-другой"
        e is AgeRestrictedContentException -> "ролик 18+ — без входа в аккаунт YouTube его не отдаёт"
        e is GeographicRestrictionException -> "ролик недоступен в этой стране"
        e is PrivateContentException -> "ролик скрыт автором"
        e is ContentNotAvailableException -> "ролик недоступен: ${e.message?.take(80)}"
        e is IOException -> "нет связи с YouTube"
        e is PlaybackException -> httpStatus(e)?.let { "YouTube не отдаёт видео (ответ $it)" }
            ?: "плеер с ним не справился (${e.errorCodeName})"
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

    private fun publish(
        loading: Boolean = _state.value.loading,
        waiting: Boolean = _state.value.waiting,
    ) {
        val current = queue.getOrNull(index)
        val playback = player?.playbackState
        val soon = loading || waiting || playback == Player.STATE_BUFFERING || playback == Player.STATE_READY
        _state.update {
            it.copy(
                current = current,
                upNext = queue.drop(index + 1).take(30),
                loading = loading,
                waiting = waiting,
                isPlaying = player?.isPlaying == true,
                wantsPlay = player?.playWhenReady == true && soon,
                source = current?.let { c -> sourceOf[c.videoId] },
                related = current?.let { c -> related[c.videoId] }.orEmpty(),
                quality = current?.let { c -> qualityOf[c.videoId] },
                qualities = current?.let { c -> qualitiesOf[c.videoId] }.orEmpty(),
            )
        }
        val exo = player ?: return
        if (exo.playWhenReady && sessionHost.busy) awake.acquire(PATIENCE_MS + 60_000L)
        else if (awake.isHeld) awake.release()
        // ExoPlayer об этом не знает и сам не сообщит. Отдельным сообщением:
        // publish зовут и посреди его событий.
        val seen = pending()?.videoId to sessionHost.busy
        if (seen != sessionSaw) {
            sessionSaw = seen
            scope.launch { (sessionPlayer as? SessionPlayer)?.refresh() }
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
            // Прежнему меняли качество, и он всё ещё ждёт связь, — вернувшись, она
            // утащила бы плеер назад.
            val moved = newIndex != index
            if (moved) loadJob?.cancel()
            index = newIndex
            lastPosMs = -1
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
                resumeMs(queue[index]).takeIf { it > 0 }?.let { player?.seekTo(it) }
            }
            if (moved) publish(loading = false, waiting = false) else publish()
            prefetch()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_ENDED) {
                // Готов играть — связь, значит, вернулась.
                publish(waiting = _state.value.waiting && playbackState != Player.STATE_READY)
                return
            }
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
            // Пауза, пока ждали связь: ждать больше незачем, продолжит ▶.
            if (!playWhenReady && _state.value.waiting) {
                loadJob?.cancel()
                publish(loading = false, waiting = false)
            } else {
                publish()
            }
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
                    delay(STEADY_MS)
                    steady()
                    delay(REPORT_EVERY_MS - STEADY_MS)
                    while (isActive) {
                        reportPosition()
                        delay(REPORT_EVERY_MS)
                    }
                }
            } else {
                reportPosition()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val item = queue.getOrNull(index) ?: return
            val kind = sourceOf[item.videoId]
            // Пропала связь — ролик ни при чём: ждём её на том же месте. С ПК он
            // рвётся раз за разом, хотя ПК и отвечает, — берём иначе.
            if (connectionLost(error.errorCode) && !(kind == Source.PC && tries >= PC_TRIES)) {
                Log.w(TAG, "связь оборвалась (${error.errorCodeName}), жду: ${item.videoId}")
                if (kind == Source.PC) PcLink.forget()
                recover(item)
                return
            }
            // С ПК не играет — уснул, ушли из дома, копию как раз стёрли; файл
            // на телефоне испорчен. Тот же ролик следующим способом, с того же
            // места; попытку YouTube это не тратит.
            if (kind == Source.PC || kind == Source.PHONE) {
                Log.w(TAG, "$kind не играет, беру иначе: ${error.errorCodeName}")
                failedSources.getOrPut(item.videoId) { mutableSetOf() } += kind
                sourceOf -= item.videoId
                if (kind == Source.PC) PcLink.forget()
                load(index, keepPosition = true)
                return
            }
            // Ссылки YouTube живут несколько часов и только в той сети, где их
            // взяли: после долгой паузы или другого Wi-Fi сервер отвечает 403.
            // Берём свежие и продолжаем с того же места.
            val network = NetworkWatch.changes
            val now = SystemClock.elapsedRealtime()
            val last = refreshes[item.videoId]
            if (mayRefresh(last, network, now)) {
                Log.w(TAG, "ошибка плеера, беру свежие ссылки: ${error.errorCodeName}")
                refreshes[item.videoId] = refreshed(last, network, now)
                forgetPlayable(item.videoId)
                load(index, keepPosition = true)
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
            _moved.tryEmit(Unit)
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
