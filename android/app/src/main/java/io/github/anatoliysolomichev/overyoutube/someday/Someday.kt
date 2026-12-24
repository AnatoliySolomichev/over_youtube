package io.github.anatoliysolomichev.overyoutube.someday

import android.content.Context
import android.net.Uri
import android.os.StatFs
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.player.Sources
import io.github.anatoliysolomichev.overyoutube.player.SponsorBlock
import io.github.anatoliysolomichev.overyoutube.youtube.YouTube
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * «Загрузки» (до 0.7 — «Посмотреть когда-нибудь») на телефоне: ролики из этого списка скачиваются
 * сюда по Wi-Fi, чтобы смотреть без интернета.
 *
 * Лежат обычными файлами в папке приложения
 * (Android/data/<пакет>/files/someday/<id ролика>/): видео и звук отдельно —
 * так их отдаёт YouTube, плеер склеивает на лету, — и meta.json с названием
 * и разметкой SponsorBlock, чтобы реклама пропускалась и без интернета.
 * Файлы стираются, когда ролик уходит из списка: посмотрен, вернулся в ленту
 * или удалён. Всё вместе — не больше LIMIT_BYTES.
 */
@OptIn(UnstableApi::class)
object Someday {
    const val LIMIT_BYTES = 20L * 1024 * 1024 * 1024
    /** Сколько оставлять свободным в памяти телефона. */
    private const val KEEP_FREE_BYTES = 2L * 1024 * 1024 * 1024
    /** Кусок, которым качается поток: читать его надо по порядку, как плеер. */
    private const val CHUNK = 2L * 1024 * 1024
    /** Что можно выбрать в «Скачать на телефон». 144p — с экономным звуком. */
    val QUALITIES = listOf("144p", "240p", "360p", "480p", "720p", "1080p", "audio")

    /** Сколько весит час ролика, МБ, — на глаз, для подсказки в диалоге. */
    val MB_PER_HOUR = mapOf(
        "144p" to 70, "240p" to 160, "360p" to 200, "480p" to 300,
        "720p" to 500, "1080p" to 1000, "audio" to 60,
    )

    @Serializable
    data class Meta(
        val videoId: String,
        val title: String = "",
        val channelTitle: String = "",
        val duration: Int? = null,
        /** 144p | 240p | 360p | 480p | 720p | 1080p | audio */
        val quality: String = "360p",
        /** Имена файлов; videoFile = null — только звук. */
        val videoFile: String? = null,
        val audioFile: String? = null,
        val videoItag: Int? = null,
        val audioItag: Int? = null,
        val videoBytes: Long = 0,
        val audioBytes: Long = 0,
        val complete: Boolean = false,
        val error: String? = null,
        val segments: List<SponsorBlock.Segment> = emptyList(),
    )

    /** Ход скачивания: сколько байт из скольких. */
    data class Progress(val done: Long, val total: Long)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _progress = MutableStateFlow<Map<String, Progress>>(emptyMap())
    val progress: StateFlow<Map<String, Progress>> = _progress.asStateFlow()

    /** Растёт, когда на телефоне что-то скачалось или стёрлось. */
    private val _changed = MutableStateFlow(0)
    val changed: StateFlow<Int> = _changed.asStateFlow()

    fun root(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "someday")

    private fun dir(context: Context, videoId: String) = File(root(context), videoId)

    fun meta(context: Context, videoId: String): Meta? {
        val file = File(dir(context, videoId), "meta.json")
        if (!file.exists()) return null
        return runCatching { json.decodeFromString<Meta>(file.readText()) }.getOrNull()
    }

    private fun write(context: Context, meta: Meta) {
        val dir = dir(context, meta.videoId).apply { mkdirs() }
        val tmp = File(dir, "meta.json.tmp")
        tmp.writeText(json.encodeToString(Meta.serializer(), meta))
        tmp.renameTo(File(dir, "meta.json"))
        _changed.update { it + 1 }
    }

    /** Всё, что лежит на телефоне, — для списка без интернета. */
    fun all(context: Context): List<Meta> =
        root(context).listFiles()?.filter { it.isDirectory }?.mapNotNull { meta(context, it.name) }.orEmpty()

    fun usedBytes(context: Context): Long =
        root(context).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Файлы скачанного ролика для плеера; null — не скачан (или скачан не весь). */
    fun files(context: Context, videoId: String): Pair<File?, File>? {
        val meta = meta(context, videoId)?.takeIf { it.complete } ?: return null
        val dir = dir(context, videoId)
        val audio = File(dir, meta.audioFile ?: return null).takeIf { it.exists() } ?: return null
        val video = meta.videoFile?.let { File(dir, it) }
        if (video != null && !video.exists()) return null
        return video to audio
    }

    fun segments(context: Context, videoId: String): List<SponsorBlock.Segment>? =
        meta(context, videoId)?.takeIf { it.complete }?.segments

    /** Отправили в «Загрузки»: запоминаем качество и ставим скачивание. */
    fun add(context: Context, item: FeedItem, quality: String) = add(context, listOf(item to quality))

    /** То же для нескольких сразу: ролик → качество. Скачанное в этом качестве остаётся. */
    fun add(context: Context, items: List<Pair<FeedItem, String>>) {
        for ((item, quality) in items) {
            val old = meta(context, item.videoId)
            if (old != null && old.quality == quality) continue
            if (old != null) dir(context, item.videoId).deleteRecursively()
            write(context, Meta(item.videoId, item.title.orEmpty(), item.channelTitle.orEmpty(),
                item.duration, quality))
        }
        schedule(context, added = true)
    }

    fun delete(context: Context, videoId: String) {
        dir(context, videoId).deleteRecursively()
        _changed.update { it + 1 }
    }

    /** Стирает то, чего в списке больше нет: посмотрено, вернулось в ленту, удалено. */
    fun cleanup(context: Context, keep: Set<String>) {
        val gone = root(context).listFiles()?.filter { it.isDirectory && it.name !in keep }.orEmpty()
        gone.forEach { it.deleteRecursively() }
        if (gone.isNotEmpty()) _changed.update { it + 1 }
    }

    /** Качать в фоне, когда есть Wi-Fi. added — в список только что добавили:
     *  если скачивание уже идёт, новое встанет следом. */
    fun schedule(context: Context, added: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<SomedayWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresStorageNotLow(true)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "someday",
            if (added) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
            request,
        )
    }

    internal fun hasRoom(context: Context): Boolean {
        val free = StatFs(root(context).apply { mkdirs() }.path).availableBytes
        return usedBytes(context) < LIMIT_BYTES && free > KEEP_FREE_BYTES
    }

    internal fun report(videoId: String, progress: Progress?) = _progress.update {
        if (progress == null) it - videoId else it + (videoId to progress)
    }

    internal fun fail(context: Context, item: FeedItem, why: String) {
        val meta = meta(context, item.videoId) ?: Meta(item.videoId, item.title.orEmpty(), item.channelTitle.orEmpty())
        write(context, meta.copy(error = why))
    }

    /** Скачивает ролик целиком. Обрыв не страшен: недокачанное лежит в .part
     *  и в следующий раз докачивается с того же места. Ходит в сеть. */
    internal fun download(context: Context, item: FeedItem) {
        var meta = meta(context, item.videoId)
            ?: Meta(item.videoId, item.title.orEmpty(), item.channelTitle.orEmpty(), item.duration)
        val audioOnly = meta.quality == "audio"
        val height = meta.quality.removeSuffix("p").toIntOrNull() ?: 360
        // 144p берут ради места: звук 128 кбит/с весил бы больше картинки —
        // к нему звук поэкономнее, ~50 кбит/с (речь звучит нормально).
        val playable = YouTube.resolve(item.videoId, maxHeight = height, audioOnly = audioOnly,
            thriftyAudio = !audioOnly && height <= 144)
        val video = playable.video
        val audio = playable.audio
        val dir = dir(context, item.videoId).apply { mkdirs() }
        val videoName = video?.let { "video." + (it.format?.suffix ?: "mp4") }
        val audioName = "audio." + (audio.format?.suffix ?: "m4a")
        // YouTube отдал другой поток, чем в прошлый раз, — недокачанное не годится.
        if (meta.videoItag != video?.itagItem?.id || meta.videoFile != videoName) {
            meta.videoFile?.let { File(dir, "$it.part").delete() }
        }
        if (meta.audioItag != audio.itagItem?.id || meta.audioFile != audioName) {
            meta.audioFile?.let { File(dir, "$it.part").delete() }
        }
        val videoTotal = video?.let(::sizeOf) ?: 0
        val audioTotal = sizeOf(audio)
        meta = meta.copy(
            title = meta.title.ifEmpty { playable.title },
            channelTitle = meta.channelTitle.ifEmpty { playable.uploader },
            duration = meta.duration ?: playable.durationSec.toInt(),
            videoFile = videoName, audioFile = audioName,
            videoItag = video?.itagItem?.id, audioItag = audio.itagItem?.id,
            videoBytes = videoTotal, audioBytes = audioTotal,
            complete = false, error = null,
        )
        write(context, meta)
        val total = videoTotal + audioTotal
        if (video != null && videoName != null) {
            fetch(video.content, File(dir, videoName), videoTotal) { report(item.videoId, Progress(it, total)) }
        }
        fetch(audio.content, File(dir, audioName), audioTotal) {
            report(item.videoId, Progress(videoTotal + it, total))
        }
        // Разметка рекламы — с собой, чтобы и без интернета пропускалась.
        write(context, meta.copy(complete = true, segments = SponsorBlock.segments(item.videoId)))
    }

    private fun sizeOf(stream: Stream): Long {
        val itag = when (stream) {
            is VideoStream -> stream.itagItem
            is AudioStream -> stream.itagItem
            else -> null
        }
        return itag?.contentLength?.takeIf { it > 0 }
            ?: Uri.parse(stream.content).getQueryParameter("clen")?.toLongOrNull()
            ?: 0
    }

    /** Поток в файл — кусками по порядку, той же сетью, что у плеера. */
    private fun fetch(url: String, target: File, total: Long, progress: (Long) -> Unit) {
        if (target.exists() && (total <= 0 || target.length() == total)) {
            progress(target.length())
            return
        }
        val part = File(target.path + ".part")
        if (total > 0 && part.length() > total) part.delete()
        var position = part.length()
        val source = Sources.dataSourceFactory.createDataSource()
        val buffer = ByteArray(64 * 1024)
        FileOutputStream(part, true).use { out ->
            while (total <= 0 || position < total) {
                val length = if (total > 0) minOf(CHUNK, total - position) else C.LENGTH_UNSET.toLong()
                source.open(DataSpec.Builder().setUri(url).setPosition(position).setLength(length).build())
                try {
                    while (true) {
                        val n = source.read(buffer, 0, buffer.size)
                        if (n == C.RESULT_END_OF_INPUT) break
                        out.write(buffer, 0, n)
                        position += n
                        progress(position)
                    }
                } finally {
                    source.close()
                }
                if (total <= 0) break
            }
        }
        if (!part.renameTo(target)) throw IOException("не удалось сохранить ${target.name}")
    }
}
