package io.github.anatoliysolomichev.overyoutube.youtube

import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException

/**
 * Сетевой слой для NewPipeExtractor: через него он ходит к YouTube за
 * страницами и ответами плеера. Сами видеоданные качает не он, а плеер.
 */
class NewPipeDownloader : Downloader() {
    @Volatile
    private var client = OkHttpClient.Builder()
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /**
     * Сеть сменилась — новые соединения, а запросы в пути бросаем. Прежняя сеть
     * гаснет не сразу, и соединения в ней ещё живы, но ссылки на видео
     * привязаны к адресу, с которого их спросили: взятые по старому соединению
     * в новой сети не годятся.
     */
    fun onNetworkChanged() {
        val old = client
        client = old.newBuilder().dispatcher(Dispatcher()).connectionPool(ConnectionPool()).build()
        old.dispatcher.cancelAll()
        old.connectionPool.evictAll()
    }

    override fun execute(request: Request): Response {
        val data = request.dataToSend()
        val body = when {
            data != null -> data.toRequestBody()
            request.httpMethod() == "POST" -> ByteArray(0).toRequestBody()
            else -> null
        }
        val builder = okhttp3.Request.Builder()
            .url(request.url())
            .method(request.httpMethod(), body)
            .header("User-Agent", USER_AGENT)
        for ((name, values) in request.headers()) {
            builder.removeHeader(name)
            values.forEach { builder.addHeader(name, it) }
        }

        client.newCall(builder.build()).execute().use { response ->
            // 429 у YouTube — это «докажи, что не робот». Экстрактор ждёт
            // именно это исключение, чтобы сказать об этом понятно.
            if (response.code == 429) {
                throw ReCaptchaException("YouTube просит пройти проверку", request.url())
            }
            return Response(
                response.code,
                response.message,
                response.headers.toMultimap(),
                response.body?.string(),
                response.request.url.toString(),
            )
        }
    }

    companion object {
        /** Обычный браузер: так экстрактор получает те же ответы, что сайт. */
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
    }
}
