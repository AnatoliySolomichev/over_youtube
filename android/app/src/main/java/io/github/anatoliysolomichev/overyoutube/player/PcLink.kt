package io.github.anatoliysolomichev.overyoutube.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import io.github.anatoliysolomichev.overyoutube.data.PcInfo
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Ролики с домашнего ПК по Wi-Fi.
 *
 * Сервер сообщает, по каким адресам ПК в домашней сети и с каким ключом его
 * просить (PcInfo). Рядом ли ПК прямо сейчас, проверяем сами — коротким
 * запросом /ping, и только в Wi-Fi: из мобильной сети домашние адреса не
 * откроются, а ждать отказа — лишние секунды перед каждым роликом.
 */
@OptIn(UnstableApi::class)
object PcLink {
    private const val TAG = "PcLink"
    /** Сколько верить проверке: ПК ответил — минуту, не ответил — 20 секунд. */
    private const val OK_FOR_MS = 60_000L
    private const val FAIL_FOR_MS = 20_000L

    @Volatile private var info: PcInfo? = null
    @Volatile private var reachable: String? = null
    @Volatile private var checkedAt = 0L

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(2000, TimeUnit.MILLISECONDS)
            // Каждый раз — новым соединением: старое могло остаться в прежней сети.
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .build()
    }

    /** Свежие сведения о ПК от сервера. */
    fun update(pc: PcInfo?) {
        val old = info
        info = pc
        if (old?.lan != pc?.lan || old?.lanToken != pc?.lanToken) forget()
    }

    /** Ролик с ПК не сыграл — перед следующим проверить ПК заново. */
    fun forget() {
        reachable = null
        checkedAt = 0
    }

    /** ПК сейчас рядом и отвечает. Ходит в сеть — звать не из главного потока. */
    fun isHome(context: Context): Boolean = reachableBase(context) != null

    /** Адрес копии ролика на ПК, если ПК сейчас рядом; null — играть с YouTube.
     *  Ходит в сеть — звать не из главного потока. */
    fun mediaUrl(context: Context, videoId: String): String? =
        reachableBase(context)?.let { "$it/feed/$videoId" }

    /** Сеть для плеера: тот же ключ в каждом запросе, перемотка — запросами Range. */
    fun dataSourceFactory(): DataSource.Factory = DefaultHttpDataSource.Factory()
        .setConnectTimeoutMs(5_000)
        .setReadTimeoutMs(15_000)
        .setDefaultRequestProperties(mapOf("Authorization" to "Bearer ${info?.lanToken.orEmpty()}"))

    private fun reachableBase(context: Context): String? {
        val pc = info ?: return null
        val token = pc.lanToken ?: return null
        if (pc.lan.isEmpty() || !onHomeNetwork(context)) return null
        val now = SystemClock.elapsedRealtime()
        val trustFor = if (reachable != null) OK_FOR_MS else FAIL_FOR_MS
        if (checkedAt > 0 && now - checkedAt < trustFor) return reachable
        reachable = pc.lan.filter(::isHomeAddress).firstOrNull { ping(it, token) }
        checkedAt = now
        return reachable
    }

    private fun ping(base: String, token: String): Boolean = try {
        val request = Request.Builder().url("$base/ping").header("Authorization", "Bearer $token").build()
        client.newCall(request).execute().use { it.isSuccessful }
    } catch (e: IOException) {
        Log.i(TAG, "ПК не отвечает по $base: ${e.message}")
        false
    }

    private fun onHomeNetwork(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
}

/**
 * Только http на адрес домашней сети (10.x, 172.16–31.x, 192.168.x): ключ ПК
 * идёт открытым текстом, и в интернет его отправлять нельзя, даже если сервер
 * ошибётся с адресом.
 */
internal fun isHomeAddress(url: String): Boolean {
    val parsed = url.toHttpUrlOrNull() ?: return false
    if (parsed.scheme != "http") return false
    val parts = parsed.host.split('.')
    if (parts.size != 4) return false
    val octets = parts.map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return false }
    return octets[0] == 10 ||
        (octets[0] == 172 && octets[1] in 16..31) ||
        (octets[0] == 192 && octets[1] == 168)
}
