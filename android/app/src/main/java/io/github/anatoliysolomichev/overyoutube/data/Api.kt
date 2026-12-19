package io.github.anatoliysolomichev.overyoutube.data

import io.github.anatoliysolomichev.overyoutube.BuildConfig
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
    /** new | started | watched | dismissed */
    val state: String = "new",
    /** Секунда, на которой остановился. */
    val position: Double = 0.0,
    val duration: Int? = null,
    @SerialName("is_short") val isShort: Boolean = false,
    val source: String = "rss",
    val thumbnail: String = "",
    /** Копия на домашнем ПК: cached — лежит, delete — стирается; null — нет. */
    val cache: String? = null,
    @SerialName("cache_bytes") val cacheBytes: Long? = null,
)

/** Что лежит на ПК: сперва ждущее решения. */
@Serializable
data class CacheResponse(
    val items: List<FeedItem> = emptyList(),
    val count: Int = 0,
    val bytes: Long = 0,
    /** Просмотрено или отклонено, а копия ещё на ПК — ждёт решения. */
    val undecided: Int = 0,
)

@Serializable
data class ArchiveBody(val comment: String, val profile: String? = null)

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

@Serializable
data class AddBody(val url: String? = null, val title: String? = null)

@Serializable
data class RefreshResponse(val started: Boolean = false)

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

    @POST("api/refresh")
    suspend fun refresh(): RefreshResponse

    @POST("api/feed/{id}/archive")
    suspend fun archive(@Path("id") videoId: String, @Body body: ArchiveBody): FeedItem

    @POST("api/feed/{id}/cache/delete")
    suspend fun deleteFromPc(@Path("id") videoId: String): FeedItem

    @GET("api/cache")
    suspend fun cache(): CacheResponse

    @GET("api/meta")
    suspend fun meta(): Meta
}

object Api {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    val feed: FeedApi by lazy {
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

    /** Ошибка запроса — человеческими словами для всплывающего сообщения. */
    fun describe(error: Throwable): String = when (error) {
        is HttpException -> when (error.code()) {
            401 -> "Сервер не принял токен — пересобери приложение с верным токеном"
            404 -> "Этого ролика на сервере уже нет"
            429 -> "Слишком много запросов, попробуй через минуту"
            in 500..599 -> "Сервер не отвечает (${error.code()})"
            else -> "Сервер ответил ошибкой ${error.code()}"
        }
        is IOException -> "Нет связи с сервером"
        else -> error.message ?: error.javaClass.simpleName
    }
}
