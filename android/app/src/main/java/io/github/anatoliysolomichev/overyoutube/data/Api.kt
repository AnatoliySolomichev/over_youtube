package io.github.anatoliysolomichev.overyoutube.data

import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.BuildConfig
import io.github.anatoliysolomichev.overyoutube.local.LocalHub
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.create
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

/** Ролик ленты — как его отдаёт сервер (ytarchive/feed.py). */
@Serializable
data class FeedItem(
    @SerialName("video_id") val videoId: String,
    val title: String? = null,
    @SerialName("channel_id") val channelId: String? = null,
    @SerialName("channel_title") val channelTitle: String? = null,
    @SerialName("published_at") val publishedAt: Double? = null,
    @SerialName("added_at") val addedAt: Double = 0.0,
    @SerialName("sort_at") val sortAt: Double = 0.0,
    /** new | started | watched | dismissed («Удалить») | archived | someday */
    val state: String = "new",
    /** Когда состояние менялось последний раз: для истории — когда посмотрел. */
    @SerialName("state_at") val stateAt: Double? = null,
    /** Секунда, на которой остановился. */
    val position: Double = 0.0,
    val duration: Int? = null,
    @SerialName("is_short") val isShort: Boolean = false,
    val source: String = "rss",
    val thumbnail: String = "",
    /** Копия на домашнем ПК: cached — лежит, delete — стирается; null — нет. */
    val cache: String? = null,
    @SerialName("cache_bytes") val cacheBytes: Long? = null,
    /** Задание архива: pending — ждёт ПК, running — качается, done — скачан,
     *  failed — не вышло, skipped; null — в архив не отправлен. */
    val archive: String? = null,
    @SerialName("archive_profile") val archiveProfile: String? = null,
    @SerialName("archive_error") val archiveError: String? = null,
) {
    /** В архиве или едет туда — у такого ролика правят заметку, а не
     *  отправляют его в архив заново. */
    val inArchive: Boolean
        get() = state == "archived" || archive == "pending" || archive == "running" || archive == "done"
}

/** Домашний ПК: на связи ли и как до него достучаться дома по Wi-Fi. */
@Serializable
data class PcInfo(
    val online: Boolean = false,
    /** Когда ПК последний раз был на связи с сервером (секунды от эпохи). */
    @SerialName("seen_at") val seenAt: Double? = null,
    /** Адреса ПК в домашней сети, например http://192.168.1.20:8098. */
    val lan: List<String> = emptyList(),
    /** Ключ, по которому ПК отдаёт ролики телефону. */
    @SerialName("lan_token") val lanToken: String? = null,
    // Архив на ПК — это приходит только с /api/archive.
    @SerialName("buffer_used") val bufferUsed: Long = 0,
    @SerialName("buffer_limit") val bufferLimit: Long = 0,
    @SerialName("archive_connected") val archiveConnected: Boolean = false,
    /** Скачано, но ещё не перенесено на внешний диск. */
    val waiting: Int = 0,
    val videos: Int = 0,
    @SerialName("total_bytes") val totalBytes: Long = 0,
    /** «Перенести на диск» уже поручено и ждёт ПК. */
    @SerialName("backup_pending") val backupPending: Boolean = false,
)

/** Что лежит на ПК: сперва ждущее решения. */
@Serializable
data class CacheResponse(
    val items: List<FeedItem> = emptyList(),
    val count: Int = 0,
    val bytes: Long = 0,
    /** Просмотрено или отклонено, а копия ещё на ПК — ждёт решения. */
    val undecided: Int = 0,
    /** Сам ПК; null — сервер старый и о ПК не рассказывает. */
    val pc: PcInfo? = null,
)

/** Недавно просмотренное, отклонённое и отправленное в архив — сперва свежее. */
@Serializable
data class HistoryResponse(val items: List<FeedItem> = emptyList())

/** title и прочее — для ролика не из ленты (из похожих): сервер его заведёт. */
@Serializable
data class ArchiveBody(
    val comment: String,
    val profile: String? = null,
    val title: String? = null,
    @SerialName("channel_title") val channelTitle: String? = null,
    val duration: Int? = null,
)

/** Заметка ролика в том виде, в каком её правят: текст с #тегами. */
@Serializable
data class Note(
    val comment: String = "",
    val tags: List<String> = emptyList(),
    @SerialName("updated_at") val updatedAt: Double? = null,
)

@Serializable
data class NoteBody(val comment: String)

/** Задание архива для экрана «Архив». */
@Serializable
data class ArchiveTask(
    val id: Long = 0,
    @SerialName("video_id") val videoId: String? = null,
    val url: String = "",
    val title: String = "",
    @SerialName("channel_title") val channelTitle: String = "",
    val duration: Int? = null,
    val profile: String? = null,
    /** pending | running | done | failed | skipped */
    val status: String = "pending",
    val error: String? = null,
    @SerialName("created_at") val createdAt: Double? = null,
    @SerialName("finished_at") val finishedAt: Double? = null,
    val bytes: Long? = null,
    val comment: String = "",
    val tags: List<String> = emptyList(),
)

/** То, о чём раньше писал Telegram-бот: не скачалось, архиву на ПК пора на диск. */
@Serializable
data class Notice(
    val id: String,
    /** Когда случилось — новое приложение показывает один раз. */
    val at: Double = 0.0,
    /** failed | buffer | cache */
    val kind: String = "",
    val text: String = "",
    @SerialName("video_id") val videoId: String? = null,
)

@Serializable
data class ArchiveOverview(
    /** Что искали; null — последние задания. */
    val query: String? = null,
    val tasks: List<ArchiveTask> = emptyList(),
    /** Сколько заданий ждёт ПК. */
    val pending: Int = 0,
    val pc: PcInfo = PcInfo(),
    val notices: List<Notice> = emptyList(),
    @SerialName("warn_at_percent") val warnAtPercent: Double = 70.0,
)

/** «Повторить»: retried = false — повторять нечего (ждёт ПК, качается, скачан). */
@Serializable
data class RetryResponse(val retried: Boolean = false)

@Serializable
data class BackupResponse(
    val queued: Boolean = false,
    val online: Boolean = false,
    @SerialName("archive_connected") val archiveConnected: Boolean = false,
)

@Serializable
data class Meta(
    val profiles: List<String> = emptyList(),
    @SerialName("default_profile") val defaultProfile: String = "360p",
)

@Serializable
data class FeedResponse(
    val items: List<FeedItem> = emptyList(),
    val count: Int = 0,
    val refreshing: Boolean = false,
)

@Serializable
data class StateBody(val state: String)

@Serializable
data class PositionBody(val position: Double, val duration: Int? = null)

/** Пустое тело — «в самый верх». */
@Serializable
data class MoveBody(val up: Int? = null, val above: String? = null)

@Serializable
data class MarkOlderBody(
    @SerialName("video_id") val videoId: String,
    val state: String = "watched",
    val inclusive: Boolean = false,
)

@Serializable
data class MarkedResponse(val marked: Int = 0)

/** Ролик по ссылке («Поделиться») или из похожих — тогда со всем, что о нём известно. */
@Serializable
data class AddBody(
    val url: String? = null,
    val title: String? = null,
    @SerialName("video_id") val videoId: String? = null,
    @SerialName("channel_title") val channelTitle: String? = null,
    val duration: Int? = null,
    @SerialName("is_short") val isShort: Boolean? = null,
    @SerialName("channel_id") val channelId: String? = null,
) {
    companion object {
        fun of(item: FeedItem) = AddBody(
            videoId = item.videoId, title = item.title, channelTitle = item.channelTitle,
            duration = item.duration, isShort = item.isShort, channelId = item.channelId,
        )
    }
}

@Serializable
data class ListResponse(val items: List<FeedItem> = emptyList())

@Serializable
data class TagInfo(val tag: String, val uses: Int = 0)

@Serializable
data class TagPair(val a: String, val b: String)

/** Реестр тегов: сперва частые; similar — пары, которые, возможно, стоит слить. */
@Serializable
data class TagsResponse(val tags: List<TagInfo> = emptyList(), val similar: List<TagPair> = emptyList())

@Serializable
data class TagsAddBody(val text: String)

@Serializable
data class MergeBody(val from: String, val into: String)

@Serializable
data class MergeResponse(val videos: Int = 0)

/** videos > 0 — тег спрятан из подсказок, у стольких роликов он остался. */
@Serializable
data class DeleteTagResponse(val ok: Boolean = false, val videos: Int = 0)

@Serializable
data class RefreshResponse(val started: Boolean = false)

/** Подписка — как её отдаёт сервер (GET /api/channels). */
@Serializable
data class Channel(
    @SerialName("channel_id") val channelId: String,
    val title: String = "",
    @SerialName("subscribed_at") val subscribedAt: Double? = null,
    val source: String? = null,
    @SerialName("checked_at") val checkedAt: Double? = null,
    @SerialName("ok_at") val okAt: Double? = null,
    /** Последняя ошибка RSS; null — после удачи. */
    val error: String? = null,
    @SerialName("fail_count") val failCount: Int = 0,
    /** Непросмотренных роликов канала в ленте. */
    val unwatched: Int = 0,
)

@Serializable
data class ChannelsResponse(val channels: List<Channel> = emptyList())

@Serializable
data class SubscribeBody(
    @SerialName("channel_id") val channelId: String? = null,
    val url: String? = null,
    val title: String? = null,
)

@Serializable
data class SubscribeResponse(
    @SerialName("channel_id") val channelId: String = "",
    val added: Boolean = false,
)

interface FeedApi {
    @GET("api/feed")
    suspend fun feed(@Query("shorts") shorts: Int = 1): FeedResponse

    @POST("api/feed")
    suspend fun add(@Body body: AddBody): FeedItem

    @POST("api/feed/{id}/state")
    suspend fun setState(@Path("id") videoId: String, @Body body: StateBody): FeedItem

    @POST("api/feed/{id}/position")
    suspend fun setPosition(@Path("id") videoId: String, @Body body: PositionBody): FeedItem

    @POST("api/feed/{id}/move")
    suspend fun move(@Path("id") videoId: String, @Body body: MoveBody): FeedItem

    @POST("api/feed/mark-older")
    suspend fun markOlder(@Body body: MarkOlderBody): MarkedResponse

    /** all = 1 — обойти все каналы сразу (потянули ленту); иначе — кому пора. */
    @POST("api/refresh")
    suspend fun refresh(@Query("all") all: Int? = null): RefreshResponse

    @POST("api/feed/{id}/archive")
    suspend fun archive(@Path("id") videoId: String, @Body body: ArchiveBody): FeedItem

    /** Не скачалось — снова в очередь ПК, тем же заданием; заметка не трогается. */
    @POST("api/feed/{id}/archive/retry")
    suspend fun retryArchive(@Path("id") videoId: String): RetryResponse

    @GET("api/feed/{id}/note")
    suspend fun note(@Path("id") videoId: String): Note

    @POST("api/feed/{id}/note")
    suspend fun setNote(@Path("id") videoId: String, @Body body: NoteBody): Note

    /** query — ссылка на ролик или слова: поиск по всему архиву. */
    @GET("api/archive")
    suspend fun archiveOverview(
        @Query("limit") limit: Int = 100,
        @Query("q") query: String? = null,
    ): ArchiveOverview

    @POST("api/archive/backup")
    suspend fun backup(): BackupResponse

    @POST("api/feed/{id}/cache/delete")
    suspend fun deleteFromPc(@Path("id") videoId: String): FeedItem

    @GET("api/cache")
    suspend fun cache(): CacheResponse

    @GET("api/history")
    suspend fun history(@Query("limit") limit: Int = 150): HistoryResponse

    @GET("api/someday")
    suspend fun someday(): ListResponse

    @POST("api/someday")
    suspend fun toSomeday(@Body body: AddBody): FeedItem

    @GET("api/tags")
    suspend fun tags(): TagsResponse

    @POST("api/tags")
    suspend fun addTags(@Body body: TagsAddBody)

    @POST("api/tags/merge")
    suspend fun mergeTags(@Body body: MergeBody): MergeResponse

    /** Убрать тег из подсказок; у роликов, где он стоит, он остаётся. */
    @DELETE("api/tags/{tag}")
    suspend fun deleteTag(@Path("tag") tag: String): DeleteTagResponse

    @GET("api/meta")
    suspend fun meta(): Meta

    @GET("api/channels")
    suspend fun channels(): ChannelsResponse

    @POST("api/channels")
    suspend fun subscribe(@Body body: SubscribeBody): SubscribeResponse

    @DELETE("api/channels/{id}")
    suspend fun unsubscribe(@Path("id") channelId: String): SubscribeResponse
}

object Api {
    internal val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** Лента: на телефоне (без сервера) или на сервере — как выбрано в настройках. */
    val feed: FeedApi get() = if (AppSettings.serverless.value) LocalHub else server

    /** Сам сервер — и для переезда с него на телефон. */
    val server: FeedApi by lazy {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("Authorization", "Bearer ${BuildConfig.API_TOKEN}")
                        .build()
                )
            }
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        Retrofit.Builder()
            .baseUrl(BuildConfig.SERVER_URL + "/")
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create()
    }

    /** {"error": "…"} из ответа сервера. */
    private fun errorText(body: String): String? =
        runCatching { json.decodeFromString<Map<String, String>>(body)["error"] }.getOrNull()

    /** Ошибка запроса — человеческими словами для всплывающего сообщения. */
    fun describe(error: Throwable): String = when (error) {
        is HttpException -> when (error.code()) {
            401 -> "Сервер не принял токен — пересобери приложение с верным токеном"
            404 -> "На сервере такого уже нет"
            409 -> error.response()?.errorBody()?.string()?.let(::errorText) ?: "Так нельзя"
            429 -> "Слишком много запросов, попробуй через минуту"
            in 500..599 -> "Сервер не отвечает (${error.code()})"
            else -> "Сервер ответил ошибкой ${error.code()}"
        }
        is IOException -> if (AppSettings.serverless.value) "Нет связи" else "Нет связи с сервером"
        else -> error.message ?: error.javaClass.simpleName
    }
}
