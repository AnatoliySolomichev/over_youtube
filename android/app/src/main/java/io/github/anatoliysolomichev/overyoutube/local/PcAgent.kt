package io.github.anatoliysolomichev.overyoutube.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import io.github.anatoliysolomichev.overyoutube.BuildConfig
import io.github.anatoliysolomichev.overyoutube.data.PcInfo
import java.net.Inet4Address
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Домашний ПК без сервера: телефон сам несёт ему задания архива и правки
 * заметок и спрашивает, что скачалось (ytarchive/phone.py на ПК). Только по
 * Wi-Fi и только на адреса домашней сети: ключ ПК идёт открытым текстом.
 *
 * Где ПК: прошлый адрес, адрес из сборки (overyoutube.pc), а нет — перебор
 * домашней сети (порт 8098), не чаще раза в 5 минут.
 */
object PcAgent {
    private const val TAG = "PcAgent"
    private const val PORT = 8098
    private const val SCAN_EVERY_MS = 5 * 60_000L

    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    @Serializable
    data class TaskOut(
        @SerialName("video_id") val videoId: String,
        val profile: String? = null,
        val comment: String = "",
        val raw: String = "",
        val tags: List<String> = emptyList(),
        @SerialName("note_updated_at") val noteUpdatedAt: Double? = null,
        val title: String = "",
        @SerialName("channel_title") val channelTitle: String = "",
    )

    @Serializable
    data class NoteOut(
        @SerialName("video_id") val videoId: String,
        val text: String,
        val raw: String,
        val tags: List<String>,
        @SerialName("updated_at") val updatedAt: Double,
    )

    @Serializable
    data class Saved(@SerialName("video_id") val videoId: String, @SerialName("updated_at") val updatedAt: Double? = null)

    @Serializable
    private data class SavedResponse(val saved: List<Saved> = emptyList())

    @Serializable
    data class PcTask(
        @SerialName("video_id") val videoId: String,
        val status: String = "pending",
        val error: String? = null,
        @SerialName("finished_at") val finishedAt: Double? = null,
    )

    @Serializable
    data class PcVideo(
        @SerialName("video_id") val videoId: String,
        val title: String? = null,
        val channel: String? = null,
        val bytes: Long? = null,
        val profile: String? = null,
        @SerialName("downloaded_at") val downloadedAt: Double? = null,
    )

    @Serializable
    data class Status(
        val tasks: List<PcTask> = emptyList(),
        val videos: List<PcVideo> = emptyList(),
        val pc: PcInfo = PcInfo(),
        @SerialName("warn_at_percent") val warnAtPercent: Double = 70.0,
        @SerialName("backup_pending") val backupPending: Boolean = false,
    )

    @Serializable
    private data class Tasks(val tasks: List<TaskOut>)

    @Serializable
    private data class Notes(val notes: List<NoteOut>)

    /** ПК отвечал только что. */
    @Volatile var online = false
        private set

    /** Где ПК нашёлся: http://192.168.x.y:8098. */
    @Volatile var base: String? = null
        private set

    @Volatile private var scannedAt = 0L
    private val mutex = Mutex()
    private var soon: Job? = null

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }
    private val scanClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(400, TimeUnit.MILLISECONDS)
            .readTimeout(1000, TimeUnit.MILLISECONDS)
            .build()
    }
    private val JSON_TYPE = "application/json".toMediaType()

    val configured: Boolean get() = BuildConfig.PC_KEY.isNotEmpty()

    /** Сверить с ПК сейчас же, в фоне: после «В архив», правки, «на диск». */
    fun syncSoon() {
        if (!configured) return
        soon?.cancel()
        soon = LocalHub.scope.launch { sync(LocalHub.context) }
    }

    /** Отдать ПК задания и правки, забрать, что скачалось. false — ПК не рядом. */
    suspend fun sync(context: Context): Boolean = mutex.withLock {
        if (!configured || !onWifi(context)) {
            online = false
            return false
        }
        val pc = find(context) ?: run {
            online = false
            return false
        }
        try {
            withContext(Dispatchers.IO) {
                val queued = LocalHub.queuedTasks()
                if (queued.isNotEmpty()) {
                    post(pc, "/archive/tasks", json.encodeToString(Tasks.serializer(), Tasks(queued)))
                    LocalHub.markTasksSent(queued)
                }
                val notes = LocalHub.notesToSend()
                if (notes.isNotEmpty()) {
                    val answer = post(pc, "/archive/notes", json.encodeToString(Notes.serializer(), Notes(notes)))
                    LocalHub.markNotesSent(json.decodeFromString(SavedResponse.serializer(), answer).saved)
                }
                if (LocalHub.kv("backup_requested") != null) {
                    post(pc, "/archive/backup", "{}")
                    LocalHub.setKv("backup_requested", null)
                }
                val status = json.decodeFromString(Status.serializer(), get(pc, "/archive/status"))
                LocalHub.applyPcStatus(status)
            }
            online = true
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "обмен с ПК не удался: ${e.message}")
            online = false
            base = null
            false
        }
    }

    private fun request(url: String) = Request.Builder().url(url).header("Authorization", "Bearer ${BuildConfig.PC_KEY}")

    private fun get(pc: String, path: String): String =
        client.newCall(request(pc + path).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("ПК ответил ${resp.code}")
            resp.body?.string().orEmpty()
        }

    private fun post(pc: String, path: String, body: String): String =
        client.newCall(request(pc + path).post(body.toRequestBody(JSON_TYPE)).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("ПК ответил ${resp.code}")
            resp.body?.string().orEmpty()
        }

    private fun ping(pc: String, http: OkHttpClient = client): Boolean = runCatching {
        http.newCall(request("$pc/ping").build()).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    /** ПК в домашней сети: прошлый адрес, адрес из сборки, иначе перебор. */
    private suspend fun find(context: Context): String? = withContext(Dispatchers.IO) {
        val known = listOfNotNull(base, LocalHub.kv("pc_base"), BuildConfig.PC_URL.ifEmpty { null })
            .distinct().filter(::isHomeUrl)
        known.firstOrNull { ping(it) }?.let { return@withContext remember(it) }
        val now = System.currentTimeMillis()
        if (now - scannedAt < SCAN_EVERY_MS) return@withContext null
        scannedAt = now
        val own = wifiAddress(context) ?: return@withContext null
        val prefix = own.substringBeforeLast('.')
        val found = coroutineScope {
            val gate = Semaphore(32)
            (1..254).map { host ->
                async {
                    val url = "http://$prefix.$host:$PORT"
                    if ("$prefix.$host" == own) null else gate.withPermit { if (ping(url, scanClient)) url else null }
                }
            }.awaitAll().firstOrNull { it != null }
        }
        found?.let(::remember)
    }

    private fun remember(url: String): String {
        base = url
        LocalHub.setKv("pc_base", url)
        return url
    }

    fun onWifi(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun wifiAddress(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val props = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return props.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>()
            .map { it.hostAddress.orEmpty() }.firstOrNull { isHomeUrl("http://$it") }
    }

    /** Только http и только адреса домашней сети — ключ идёт открытым текстом. */
    fun isHomeUrl(url: String): Boolean = io.github.anatoliysolomichev.overyoutube.player.isHomeAddress(url)
}
