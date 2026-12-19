package io.github.anatoliysolomichev.overyoutube.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.util.concurrent.ConcurrentHashMap

/**
 * Перемотка вперёд для потоков YouTube.
 *
 * Проверено на живых роликах (декабрь 2026): поток отдаётся, если читать его
 * по порядку; забежать вперёд можно минуты на две от прочитанного, дальше —
 * 403. Поэтому продолжение с середины ролика или перемотка далеко вперёд
 * падали. Здесь перед таким запросом поток проходится «прыжками»: кусок
 * в 64 КБ через каждую минуту ролика — граница сдвигается, а качать весь файл
 * не нужно. Конец часового ролика — около 60 коротких запросов.
 */
@OptIn(UnstableApi::class)
class UnlockingDataSource(private val upstream: DataSource) : DataSource {

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = UnlockingDataSource(upstream.createDataSource())
    }

    private var key: String? = null
    private var position = 0L

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val k = streamKey(dataSpec.uri)
        if (k != null) unlockUpTo(dataSpec, k)
        val length = upstream.open(dataSpec)
        key = k
        position = dataSpec.position
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = upstream.read(buffer, offset, length)
        if (n > 0) {
            position += n
            key?.let { progress.merge(it, position, ::maxOf) }
        }
        return n
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        key = null
        upstream.close()
    }

    private fun unlockUpTo(dataSpec: DataSpec, k: String) {
        val perSecond = bytesPerSecond(dataSpec.uri) ?: return
        val hop = maxOf(perSecond * HOP_SECONDS, MIN_HOP_BYTES)
        var reached = progress[k] ?: 0L
        while (dataSpec.position > reached + hop) {
            val at = reached + hop
            upstream.open(dataSpec.buildUpon().setPosition(at).setLength(PROBE_BYTES).build())
            try {
                val sink = ByteArray(16 * 1024)
                while (upstream.read(sink, 0, sink.size) != C.RESULT_END_OF_INPUT) Unit
            } finally {
                upstream.close()
            }
            reached = at + PROBE_BYTES
            progress.merge(k, reached, ::maxOf)
        }
    }

    companion object {
        /** Минута ролика: забегать проверенно можно на две. */
        private const val HOP_SECONDS = 60L
        private const val MIN_HOP_BYTES = 512L * 1024
        private const val PROBE_BYTES = 64L * 1024

        /** Докуда прочитан каждый поток. Свежие ссылки — новый ключ, отсчёт заново. */
        private val progress = ConcurrentHashMap<String, Long>()

        fun streamKey(uri: Uri): String? =
            if (uri.host?.endsWith("googlevideo.com") == true && uri.path?.startsWith("/videoplayback") == true)
                uri.toString() else null

        /** Средний поток байт в секунду — из размера (clen) и длительности (dur) в ссылке. */
        fun bytesPerSecond(uri: Uri): Long? {
            val size = uri.getQueryParameter("clen")?.toLongOrNull() ?: return null
            val seconds = uri.getQueryParameter("dur")?.toDoubleOrNull()?.takeIf { it > 0 } ?: return null
            return (size / seconds).toLong().coerceAtLeast(1)
        }
    }
}
