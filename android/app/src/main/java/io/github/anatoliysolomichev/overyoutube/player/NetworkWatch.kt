package io.github.anatoliysolomichev.overyoutube.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.util.Log
import io.github.anatoliysolomichev.overyoutube.youtube.YouTube
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Следит, не сменилась ли сеть: по дому ходят от одного Wi-Fi к другому, по
 * дороге проскакивает сотовая. Плееру это нужно дважды: продолжить сразу, как
 * связь вернулась, и понять, почему отвергнуты ссылки (Recovery.kt).
 */
object NetworkWatch {
    private const val TAG = "NetworkWatch"

    private val _changes = MutableStateFlow(0)
    /** Сколько раз сеть сменилась: другая, вернулась пропавшая или у прежней
     *  другие адреса. Сравнивают с тем, что было раньше. */
    val changes: Int get() = _changes.value

    private var started = false
    /** Первый ответ после подписки — про сеть, которая и так была: не новость. */
    private var listening = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        private var seen: Pair<Network, Set<String>>? = null

        // Приходит и сразу после появления сети, и когда у неё сменились адреса.
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
            val now = network to link.linkAddresses.mapTo(HashSet()) { it.toString() }
            if (now == seen) return
            seen = now
            if (!listening) {
                listening = true
                return
            }
            // Рядом ли ПК и какие ссылки даст YouTube — на новой сети заново.
            PcLink.forget()
            YouTube.onNetworkChanged()
            _changes.update { it + 1 }
        }

        override fun onLost(network: Network) {
            seen = null
        }
    }

    fun start(context: Context) {
        if (started) return
        started = true
        // Не вышло — не беда: плеер пробует и просто по времени.
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            // Сети сейчас нет — появится, и это уже новость.
            listening = cm.activeNetwork == null
            cm.registerDefaultNetworkCallback(callback)
        }.onFailure { Log.w(TAG, "за сменой сети не слежу: ${it.message}") }
    }

    /** Ждёт, пока сеть сменится (since — что было в changes), но не дольше
     *  timeoutMs. true — сменилась. */
    suspend fun awaitChange(since: Int, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { _changes.first { it != since } } != null
}
