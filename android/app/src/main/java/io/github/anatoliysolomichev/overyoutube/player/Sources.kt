package io.github.anatoliysolomichev.overyoutube.player

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.youtube.NewPipeDownloader
import io.github.anatoliysolomichev.overyoutube.youtube.Playable
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.ItagItem
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeProgressiveDashManifestCreator
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * Из потоков ролика — источник для ExoPlayer, так же, как в NewPipe: из
 * каждого потока строится DASH-манифест, и плеер берёт данные небольшими
 * кусками по диапазонам байт, а видео и звук идут параллельно.
 */
@OptIn(UnstableApi::class)
object Sources {
    private const val TAG = "Sources"

    private val visionOsUserAgent by lazy { YoutubeParsingHelper.getVisionOsUserAgent(Localization.DEFAULT) }

    /** Номер запроса (rn) — как у плеера NewPipe и самого YouTube. */
    private val requestNumber = AtomicLong()
    private val POST_BODY = byteArrayOf(0x78, 0)

    /**
     * Сеть для видеоданных — запросы как у плеера NewPipe: POST с телом «x\0»,
     * параметр rn, для потоков клиента visionOS — его User-Agent (с другим
     * YouTube середину файла не отдаёт). Поверх — перемотка вперёд
     * прыжками (UnlockingDataSource).
     */
    val dataSourceFactory: DataSource.Factory by lazy {
        val http = DefaultHttpDataSource.Factory()
            // Недолго: на краю Wi-Fi соединение виснет, и чем раньше это понять,
            // тем скорее пойдёт новое — уже по другой сети.
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(10_000)
            .setAllowCrossProtocolRedirects(true)
        val resolving = ResolvingDataSource.Factory(http) { spec ->
            val url = spec.uri.toString()
            val headers = when {
                YoutubeParsingHelper.isVisionOsStreamingUrl(url) ->
                    mapOf("User-Agent" to visionOsUserAgent)
                YoutubeParsingHelper.isWebStreamingUrl(url) -> mapOf(
                    "User-Agent" to NewPipeDownloader.USER_AGENT,
                    "Origin" to "https://www.youtube.com",
                    "Referer" to "https://www.youtube.com/",
                )
                else -> mapOf("User-Agent" to NewPipeDownloader.USER_AGENT)
            }
            val withHeaders = spec.withAdditionalHeaders(headers + ("TE" to "trailers"))
            if (UnlockingDataSource.streamKey(spec.uri) == null) withHeaders
            else withHeaders.buildUpon()
                .setUri(spec.uri.buildUpon()
                    .appendQueryParameter("rn", requestNumber.incrementAndGet().toString())
                    .build())
                .setHttpMethod(DataSpec.HTTP_METHOD_POST)
                .setHttpBody(POST_BODY)
                .build()
        }
        UnlockingDataSource.Factory(resolving)
    }

    fun metadata(p: Playable, thumbnail: String?): MediaMetadata =
        MediaMetadata.Builder()
            .setTitle(p.title)
            .setArtist(p.uploader)
            .setArtworkUri(thumbnail?.toUri())
            .build()

    /** Источник для ролика. mediaId у MediaItem — id ролика: по нему плеер
     *  знает, что сейчас играет. */
    fun mediaSource(p: Playable, thumbnail: String?): MediaSource {
        val meta = metadata(p, thumbnail)
        val audio = streamSource(p.audio, p, meta)
        val video = p.video ?: return audio
        // Первым — видео: его MediaItem плеер покажет в уведомлении.
        return MergingMediaSource(true, streamSource(video, p, meta), audio)
    }

    private fun metadata(item: FeedItem): MediaMetadata = MediaMetadata.Builder()
        .setTitle(item.title)
        .setArtist(item.channelTitle)
        .setArtworkUri(item.thumbnail.ifEmpty { "https://i.ytimg.com/vi/${item.videoId}/hqdefault.jpg" }.toUri())
        .build()

    /** Ролик, который ещё готовится: название и картинка для уведомления. */
    fun mediaItem(item: FeedItem, uri: Uri? = null): MediaItem = MediaItem.Builder()
        .setMediaId(item.videoId)
        .setUri(uri)
        .setMediaMetadata(metadata(item))
        .build()

    /** Копия с домашнего ПК: обычный mp4 по HTTP — без NewPipe и без YouTube. */
    fun pcSource(url: String, item: FeedItem): MediaSource =
        ProgressiveMediaSource.Factory(PcLink.dataSourceFactory()).createMediaSource(mediaItem(item, url.toUri()))

    /** Скачанное на телефон («Загрузки»): видео и звук — отдельные файлы,
     *  плеер играет их вместе. video = null — только звук. */
    fun localSource(video: File?, audio: File, item: FeedItem): MediaSource {
        val factory = ProgressiveMediaSource.Factory(FileDataSource.Factory())
        fun source(file: File) = factory.createMediaSource(mediaItem(item, Uri.fromFile(file)))
        val sound = source(audio)
        return if (video == null) sound else MergingMediaSource(true, source(video), sound)
    }

    private fun streamSource(stream: Stream, p: Playable, meta: MediaMetadata): MediaSource {
        val item = MediaItem.Builder()
            .setMediaId(p.videoId)
            .setUri(stream.content)
            .setMediaMetadata(meta)
            .build()
        val itag: ItagItem? = when (stream) {
            is VideoStream -> stream.itagItem
            is AudioStream -> stream.itagItem
            else -> null
        }
        if (itag != null) {
            try {
                val xml = YoutubeProgressiveDashManifestCreator.fromProgressiveStreamingUrl(
                    stream.content, itag, p.durationSec,
                )
                val manifest = DashManifestParser().parse(
                    Uri.parse(stream.content), ByteArrayInputStream(xml.toByteArray()),
                )
                return DashMediaSource.Factory(dataSourceFactory).createMediaSource(manifest, item)
            } catch (e: Exception) {
                Log.w(TAG, "DASH-манифест не построился, играю как файл: ${e.message}")
            }
        }
        return ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(item)
    }
}
