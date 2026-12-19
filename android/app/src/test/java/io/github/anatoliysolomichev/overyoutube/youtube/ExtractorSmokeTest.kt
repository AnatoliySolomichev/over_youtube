package io.github.anatoliysolomichev.overyoutube.youtube

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.PoTokenProvider
import org.schabi.newpipe.extractor.services.youtube.PoTokenResult
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamInfo

/**
 * Живая проверка: достаёт ли NewPipeExtractor потоки и отдаёт ли YouTube по
 * ним данные. Ходит в интернет, поэтому запускается только по требованию:
 *   OVERYOUTUBE_ONLINE=1 ./gradlew testDebugUnitTest --tests '*ExtractorSmokeTest*'
 */
class ExtractorSmokeTest {

    private val http = OkHttpClient()

    private fun clen(url: String): Long =
        Regex("[?&]clen=(\\d+)").find(url)?.groupValues?.get(1)?.toLong() ?: 0

    /** Запрос, как делает плеер NewPipe: POST с телом «x\\0», параметр rn. */
    private fun probe(label: String, stream: Stream, ua: String, post: Boolean) {
        val url = stream.content
        val size = clen(url)
        var rn = 1
        for ((name, start) in listOf("начало" to 0L, "середина" to size / 2, "конец" to size - 70_000)) {
            val end = minOf(start + 65535, size - 1)
            val target = if (post) "$url&rn=${rn++}" else url
            val request = okhttp3.Request.Builder().url(target)
                .header("Range", "bytes=$start-$end")
                .header("User-Agent", if (YoutubeParsingHelper.isWebStreamingUrl(url)) NewPipeDownloader.USER_AGENT else ua)
            if (YoutubeParsingHelper.isWebStreamingUrl(url)) {
                request.header("Origin", "https://www.youtube.com").header("Referer", "https://www.youtube.com/")
            }
            request
                .header("TE", "trailers")
                .header("Accept-Encoding", "identity")
            if (post) request.post(byteArrayOf(0x78, 0).toRequestBody())
            http.newCall(request.build()).execute().use { r ->
                println("RESULT $label $name (из $size): HTTP ${r.code}, ${r.body?.bytes()?.size ?: 0} байт")
            }
        }
    }

    @Test
    fun streamsArePlayable() {
        assumeTrue(System.getenv("OVERYOUTUBE_ONLINE") == "1")
        NewPipe.init(NewPipeDownloader())
        // OVERYOUTUBE_POT=адрес bgutil — брать PO-токены у него, как будет брать телефон.
        System.getenv("OVERYOUTUBE_POT")?.let { pot ->
            YoutubeStreamExtractor.setPoTokenProvider(object : PoTokenProvider {
                fun mint(binding: String?): Pair<String, String> {
                    val body = (if (binding == null) "{}" else "{\"content_binding\":\"$binding\"}")
                    val req = okhttp3.Request.Builder().url("$pot/get_pot")
                        .post(body.toRequestBody()).header("Content-Type", "application/json").build()
                    http.newCall(req).execute().use { r ->
                        val json = r.body!!.string()
                        val token = Regex("\"poToken\":\"([^\"]+)\"").find(json)!!.groupValues[1]
                        val bound = Regex("\"contentBinding\":\"([^\"]+)\"").find(json)!!.groupValues[1]
                        return bound to token
                    }
                }
                override fun getWebClientPoToken(videoId: String): PoTokenResult {
                    val (visitorData, streaming) = mint(null)
                    val (_, player) = mint(videoId)
                    println("RESULT PO-токены получены (visitorData ${visitorData.take(12)}…)")
                    return PoTokenResult(visitorData, player, streaming)
                }
            })
        }

        val videoId = System.getenv("OVERYOUTUBE_VIDEO") ?: "aircAruvnKk"
        val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
        println("RESULT ролик: ${info.name} · ${info.duration} с · ${info.streamType}")
        println("RESULT потоков: muxed ${info.videoStreams.size}, video-only ${info.videoOnlyStreams.size}, audio ${info.audioStreams.size}")
        (info.videoStreams + info.videoOnlyStreams + info.audioStreams).take(40).forEach { s ->
            val kind = when {
                YoutubeParsingHelper.isVisionOsStreamingUrl(s.content) -> "visionOS"
                YoutubeParsingHelper.isWebStreamingUrl(s.content) -> "web"
                else -> "other"
            }
            println("RESULT   ${s.javaClass.simpleName} ${s.format} ${s.deliveryMethod} $kind ${s.content.take(60)}")
        }

        val audio = info.audioStreams.filter { it.format?.name == "M4A" }.maxByOrNull { it.averageBitrate }
            ?: info.audioStreams.first()
        val video = info.videoOnlyStreams
            .filter { it.format?.name == "MPEG_4" && (it.resolution.substringBefore("p").toIntOrNull() ?: 0) in 1..720 }
            .maxByOrNull { it.resolution.substringBefore("p").toIntOrNull() ?: 0 } ?: info.videoOnlyStreams.first()
        println("RESULT выбраны: звук ${audio.format} ${audio.averageBitrate} кбит/с; видео ${video.resolution} ${video.codec}")

        val ua = if (YoutubeParsingHelper.isVisionOsStreamingUrl(audio.content))
            YoutubeParsingHelper.getVisionOsUserAgent(Localization.DEFAULT) else NewPipeDownloader.USER_AGENT
        if (System.getenv("OVERYOUTUBE_HOP") == "1") {
            // Прыжки: кусок по 64 КБ через каждые ~60 с ролика — сдвигается ли граница.
            val fresh = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
            val stream = YouTube.pickVideo(fresh.videoOnlyStreams, 720)!!
            val url = stream.content
            val size = clen(url)
            val hop = size / fresh.duration * 60
            var rn = 0
            var pos = 0L
            val started = System.currentTimeMillis()
            while (pos < size - 65_536) {
                val req = okhttp3.Request.Builder().url("$url&rn=${rn++}")
                    .header("Range", "bytes=$pos-${pos + 65_535}").header("User-Agent", ua)
                    .post(byteArrayOf(0x78, 0).toRequestBody()).build()
                val code = http.newCall(req).execute().use { it.code }
                println("RESULT hop ${stream.resolution} ${pos / 1024} КБ из ${size / 1024}: HTTP $code")
                if (code != 206) break
                pos += hop
            }
            println("RESULT hop итого ${System.currentTimeMillis() - started} мс, запросов $rn")
        } else if (System.getenv("OVERYOUTUBE_GAP") == "1") {
            // Насколько вперёд можно прыгнуть после первого куска: каждый раз свежие ссылки.
            for (kind in listOf("audio", "video")) {
                for (gap in listOf(512L * 1024, 2L * 1024 * 1024, 8L * 1024 * 1024)) {
                    val fresh = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
                    val stream: Stream = if (kind == "audio") YouTube.pickAudio(fresh.audioStreams)!! else YouTube.pickVideo(fresh.videoOnlyStreams, 720)!!
                    val url = stream.content
                    val size = clen(url)
                    if (gap + 262_144 >= size) continue
                    fun get(start: Long, rn: Int): Int {
                        val req = okhttp3.Request.Builder().url("$url&rn=$rn")
                            .header("Range", "bytes=$start-${start + 65_535}").header("User-Agent", ua)
                            .post(byteArrayOf(0x78, 0).toRequestBody()).build()
                        return http.newCall(req).execute().use { it.code }
                    }
                    val first = get(0, 0)
                    val jump = get(65_536 + gap, 1)
                    println("RESULT gap $kind (${size / 1024} КБ, ${if (stream is org.schabi.newpipe.extractor.stream.VideoStream) stream.resolution else "звук"}): прыжок на ${gap / 1024} КБ вперёд → $first/$jump")
                }
            }
        } else if (System.getenv("OVERYOUTUBE_SEQ") == "1") {
            // Подряд кусками по 256 КБ, затем прыжки: что разрешено после чтения с начала.
            val url = audio.content
            val size = clen(url)
            var rn = 0
            fun get(start: Long, label: String) {
                val end = minOf(start + 262_143, size - 1)
                val req = okhttp3.Request.Builder().url("$url&rn=${rn++}")
                    .header("Range", "bytes=$start-$end").header("User-Agent", ua)
                    .header("TE", "trailers").header("Accept-Encoding", "identity")
                    .post(byteArrayOf(0x78, 0).toRequestBody()).build()
                http.newCall(req).execute().use { r ->
                    println("RESULT seq $label $start..$end: HTTP ${r.code} ${r.body?.bytes()?.size ?: 0}")
                }
            }
            var pos = 0L
            while (pos < size) { get(pos, "подряд"); pos += 262_144 }
            get(size / 2, "прыжок в середину после полного чтения")
            get(size / 4, "прыжок назад")
        } else {
            probe("звук GET", audio, ua, post = false)
            probe("звук POST", audio, ua, post = true)
            probe("видео POST", video, ua, post = true)
        }
    }
}
