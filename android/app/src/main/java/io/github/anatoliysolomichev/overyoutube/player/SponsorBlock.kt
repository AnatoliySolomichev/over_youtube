package io.github.anatoliysolomichev.overyoutube.player

import android.util.Log
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * SponsorBlock (sponsor.ajay.app): отрезки с рекламой, которую автор вшил
 * в видео, — их отмечают сами зрители.
 *
 * Чтобы не резать лишнего:
 * - только категория «sponsor» — оплаченная реклама; самопиар, просьбы
 *   подписаться, вступления и прочее не трогаем;
 * - только отрезки, которые просят пропускать, с неотрицательным счётом
 *   голосов или подтверждённые модератором;
 * - отрезок, размеченный на ролике другой длины, пропускается: ролик могли
 *   перемонтировать, и разметка уехала (сверяет плеер — ему длина известна);
 * - пропуск виден в плеере с кнопкой «Вернуть».
 *
 * Сервису id ролика не называем: шлём первые 4 знака SHA-256 от него,
 * а свой ролик выбираем из ответа сами.
 */
object SponsorBlock {
    private const val TAG = "SponsorBlock"
    private const val API = "https://sponsor.ajay.app/api/skipSegments/"

    @Serializable
    data class Segment(
        val uuid: String,
        val startMs: Long,
        val endMs: Long,
        /** Длина ролика, на котором отрезок размечен; 0 — неизвестна. */
        val videoMs: Long = 0,
    )

    @Serializable
    private data class Entry(val videoID: String, val segments: List<Raw> = emptyList())

    @Serializable
    private data class Raw(
        val category: String,
        val actionType: String = "skip",
        val segment: List<Double>,
        @SerialName("UUID") val uuid: String,
        val locked: Int = 0,
        val votes: Int = 0,
        val videoDuration: Double = 0.0,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /** Рекламные отрезки ролика; пусто — их нет или сервис не ответил. Ходит в сеть. */
    fun segments(videoId: String): List<Segment> {
        val url = API + sha256(videoId).take(4) +
            "?categories=%5B%22sponsor%22%5D&actionTypes=%5B%22skip%22%5D"
        return try {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return emptyList()   // 404 — разметки нет
                parse(videoId, response.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            Log.i(TAG, "без разметки для $videoId: ${e.message}")
            emptyList()
        }
    }

    internal fun parse(videoId: String, body: String): List<Segment> =
        json.decodeFromString<List<Entry>>(body)
            .firstOrNull { it.videoID == videoId }?.segments.orEmpty()
            .filter { it.category == "sponsor" && it.actionType == "skip" && it.segment.size == 2 }
            .filter { it.votes >= 0 || it.locked == 1 }
            .map {
                Segment(
                    uuid = it.uuid,
                    startMs = (it.segment[0] * 1000).toLong(),
                    endMs = (it.segment[1] * 1000).toLong(),
                    videoMs = (it.videoDuration * 1000).toLong(),
                )
            }
            .filter { it.endMs - it.startMs >= 1000 }
            .sortedBy { it.startMs }

    /** Разметка годится для ролика этой длины: не дольше 3 секунд разницы и не
     *  больше 80% ролика — вдруг кто-то отметил весь ролик. */
    fun fits(segment: Segment, durationMs: Long?): Boolean {
        if (durationMs == null || durationMs <= 0) return true
        if (segment.videoMs > 0 && kotlin.math.abs(segment.videoMs - durationMs) > 3000) return false
        return segment.endMs - segment.startMs < durationMs * 0.8
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
