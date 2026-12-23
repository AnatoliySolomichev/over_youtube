package io.github.anatoliysolomichev.overyoutube.youtube

import org.junit.Assert.assertEquals
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.services.youtube.ItagItem
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.VideoStream

/** Какой поток плеер берёт для выбранного качества и звука. */
class StreamPickTest {
    private fun video(itag: Int, format: MediaFormat, label: String): VideoStream = VideoStream.Builder()
        .setId(itag.toString())
        .setContent("https://example.com/v$itag", true)
        .setMediaFormat(format)
        .setResolution(label)
        .setIsVideoOnly(true)
        .setItagItem(ItagItem.getItag(itag))
        .build()

    private fun audio(itag: Int, format: MediaFormat, kbps: Int, type: AudioTrackType = AudioTrackType.ORIGINAL): AudioStream =
        AudioStream.Builder()
            .setId(itag.toString())
            .setContent("https://example.com/a$itag", true)
            .setMediaFormat(format)
            .setAverageBitrate(kbps)
            .setAudioTrackType(type)
            .setItagItem(ItagItem.getItag(itag))
            .build()

    private val streams = listOf(
        video(160, MediaFormat.MPEG_4, "144p"),
        video(134, MediaFormat.MPEG_4, "360p"),
        video(136, MediaFormat.MPEG_4, "720p"),
        video(298, MediaFormat.MPEG_4, "720p60"),
        video(137, MediaFormat.MPEG_4, "1080p"),
        video(248, MediaFormat.WEBM, "1080p"),
    )

    @Test
    fun qualityIsTheLabelNotTheHeight() {
        assertEquals(720, YouTube.qualityOf(streams[3]))
        assertEquals(1080, YouTube.qualityOf(streams[5]))
    }

    @Test
    fun pickVideoForQuality() {
        assertEquals("136", YouTube.pickVideo(streams, 720)?.id) // 30 кадров лучше 60
        assertEquals("137", YouTube.pickVideo(streams, 1080)?.id) // H.264, а не VP9
        assertEquals("134", YouTube.pickVideo(streams, 480)?.id) // нет 480 — пониже
        assertEquals("160", YouTube.pickVideo(streams, 144)?.id)
        assertEquals("160", YouTube.pickVideo(streams, 100)?.id) // ниже нет — самое низкое
    }

    @Test
    fun qualitiesOfVideo() {
        val p = Playable("x", "", "", 60, streams[2], audio(140, MediaFormat.M4A, 128), videoStreams = streams)
        assertEquals(listOf(1080, 720, 360, 144), p.qualities)
    }

    @Test
    fun audioOriginalBestOrThrifty() {
        val list = listOf(
            audio(140, MediaFormat.M4A, 128),
            audio(251, MediaFormat.WEBMA_OPUS, 160),
            audio(249, MediaFormat.WEBMA_OPUS, 50),
            audio(599, MediaFormat.M4A, 32),
            audio(139, MediaFormat.M4A, 128, AudioTrackType.DUBBED),
        )
        assertEquals("140", YouTube.pickAudio(list)?.id)
        // Для 144p — самый лёгкий нормальный: не «ультранизкие» 32 кбит/с и не дубляж.
        assertEquals("249", YouTube.pickAudio(list, thrifty = true)?.id)
        assertEquals("140", YouTube.pickAudio(list.filter { it.id != "249" }, thrifty = true)?.id)
    }

    @Test
    fun snapToUsualQuality() {
        assertEquals(360, YouTube.snapQuality(338))
        assertEquals(240, YouTube.snapQuality(270))
        assertEquals(1080, YouTube.snapQuality(1080))
        assertEquals(144, YouTube.snapQuality(100))
    }
}
