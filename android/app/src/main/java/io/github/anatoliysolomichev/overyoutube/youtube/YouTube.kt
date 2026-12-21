package io.github.anatoliysolomichev.overyoutube.youtube

import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import java.util.Locale
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeStreamLinkHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream

/** Ролик, готовый к проигрыванию: выбранные потоки и подписи для уведомления. */
data class Playable(
    val videoId: String,
    val title: String,
    val uploader: String,
    val durationSec: Long,
    /** null — только звук. */
    val video: VideoStream?,
    val audio: AudioStream,
    /** Похожие со страницы ролика — тем же запросом, без лишних. */
    val related: List<FeedItem> = emptyList(),
)

/** Ролик не сыграть своим плеером — объяснение для человека. */
class NotPlayable(message: String) : Exception(message)

/**
 * Обёртка над NewPipeExtractor: по id ролика достаёт его потоки у YouTube —
 * сами видеоданные, без рекламы, которую YouTube показывает своим плеерам.
 */
object YouTube {
    @Volatile
    private var ready = false

    fun init() {
        if (ready) return
        synchronized(this) {
            if (ready) return
            val locale = Locale.getDefault()
            NewPipe.init(
                NewPipeDownloader(),
                Localization.fromLocale(locale),
                ContentCountry(locale.country.ifEmpty { "US" }),
            )
            ready = true
        }
    }

    /** Достаёт потоки. Ходит в сеть — звать не из главного потока. */
    fun resolve(videoId: String, maxHeight: Int = 720, audioOnly: Boolean = false): Playable {
        init()
        val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
        when (info.streamType) {
            StreamType.LIVE_STREAM, StreamType.AUDIO_LIVE_STREAM ->
                throw NotPlayable("Это трансляция — её пока смотреть в YouTube")
            else -> Unit
        }
        val audio = pickAudio(info.audioStreams)
            ?: throw NotPlayable("У ролика не нашлось звуковой дорожки")
        val video = if (audioOnly) null else pickVideo(info.videoOnlyStreams, maxHeight)
        if (video == null && !audioOnly && info.videoOnlyStreams.isNotEmpty()) {
            throw NotPlayable("Не нашлось видеопотока, который умеет плеер")
        }
        return Playable(videoId, info.name, info.uploaderName, info.duration, video, audio, related(info))
    }

    /** Похожие ролики: без входа в аккаунт YouTube они не личные — по самому
     *  ролику, а не по нашей истории. Ходит в сеть. */
    fun related(videoId: String): List<FeedItem> {
        init()
        return related(StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId"))
    }

    private fun related(info: StreamInfo): List<FeedItem> = info.relatedItems
        .filterIsInstance<StreamInfoItem>()
        .filter { it.streamType != StreamType.LIVE_STREAM && it.streamType != StreamType.AUDIO_LIVE_STREAM }
        .mapNotNull { item ->
            val id = runCatching { YoutubeStreamLinkHandlerFactory.getInstance().getId(item.url) }
                .getOrNull() ?: return@mapNotNull null
            FeedItem(
                videoId = id,
                title = item.name,
                channelId = CHANNEL_IN_URL.find(item.uploaderUrl.orEmpty())?.groupValues?.get(1),
                channelTitle = item.uploaderName,
                duration = item.duration.takeIf { it > 0 }?.toInt(),
                isShort = item.isShortFormContent,
                source = "related",
            )
        }
        .distinctBy { it.videoId }

    private val CHANNEL_IN_URL = Regex("""/channel/(UC[A-Za-z0-9_-]{22})""")

    /** Канал по ссылке любой формы (/@имя, /channel/UC…, /c/…): id и название.
     *  Ходит в сеть. */
    fun channel(url: String): Pair<String, String> {
        init()
        val info = org.schabi.newpipe.extractor.channel.ChannelInfo.getInfo(ServiceList.YouTube, url)
        return info.id to info.name
    }

    /** Высота из подписи качества: «720p60» → 720. */
    internal fun heightOf(stream: VideoStream): Int =
        stream.height.takeIf { it > 0 }
            ?: stream.resolution.substringBefore('p').toIntOrNull()
            ?: 0

    /**
     * Видео: H.264 (mp4) — его аппаратно декодирует любой телефон; не выше
     * maxHeight; при равной высоте 30 кадров лучше 60 — на скорости 4× это
     * вдвое меньше работы. Нужен itag: по нему строится DASH-манифест.
     */
    internal fun pickVideo(streams: List<VideoStream>, maxHeight: Int): VideoStream? {
        val usable = streams.filter {
            it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.itagItem != null
        }
        fun best(format: MediaFormat?): VideoStream? = usable
            .filter { (format == null || it.format == format) && heightOf(it) in 1..maxHeight }
            .sortedWith(compareByDescending<VideoStream> { heightOf(it) }.thenBy { it.fps })
            .firstOrNull()
        return best(MediaFormat.MPEG_4) ?: best(MediaFormat.WEBM) ?: best(null)
            ?: usable.minByOrNull { heightOf(it) }
    }

    /**
     * Звук: оригинальная дорожка, а не автоматический дубляж, который YouTube
     * теперь добавляет к роликам; из них — AAC (m4a) с наибольшим битрейтом.
     */
    internal fun pickAudio(streams: List<AudioStream>): AudioStream? {
        val usable = streams.filter {
            it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.itagItem != null
        }.ifEmpty { streams }
        val original = usable.filter {
            it.audioTrackType == AudioTrackType.ORIGINAL || it.audioTrackType == null
        }.ifEmpty { usable }
        return original.filter { it.format == MediaFormat.M4A }.maxByOrNull { it.averageBitrate }
            ?: original.maxByOrNull { it.averageBitrate }
    }
}
