package io.github.anatoliysolomichev.overyoutube.someday

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import io.github.anatoliysolomichev.overyoutube.data.Api
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException

/**
 * Скачивает «Загрузки» (до 0.7 — «Посмотреть когда-нибудь») на телефон. Запускается только по Wi-Fi
 * (ограничение WorkManager): берёт список с сервера, стирает то, что из него
 * ушло, и качает недостающее по одному ролику. Пока качает — уведомление:
 * без него Android прервал бы долгое скачивание.
 */
class SomedayWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        var rounds = 0
        while (rounds++ < 5) {
            val items = try {
                Api.feed.someday().items
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return Result.retry()
            }
            Someday.cleanup(context, items.mapTo(HashSet()) { it.videoId })
            val todo = items.filter { Someday.files(context, it.videoId) == null }
            if (todo.isEmpty()) return Result.success()
            for ((n, item) in todo.withIndex()) {
                if (isStopped) return Result.retry()
                if (!Someday.hasRoom(context)) {
                    Someday.fail(context, item, "нет места: лимит 20 ГБ или память телефона почти полна")
                    return Result.success()
                }
                foreground("Скачиваю на телефон: ${n + 1} из ${todo.size}", item.title.orEmpty())
                try {
                    withContext(Dispatchers.IO) { Someday.download(context, item) }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "не скачался ${item.videoId}", e)
                    Someday.fail(context, item, describe(e))
                    // «Не робот» — это про весь IP: остальное тоже не скачается сейчас.
                    if (isBotCheck(e) || e is IOException) return Result.retry()
                } finally {
                    Someday.report(item.videoId, null)
                }
            }
            // Пока качали, в список могли добавить ещё — пройдём снова.
        }
        return Result.success()
    }

    private suspend fun foreground(title: String, text: String) {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Загрузки на телефон", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .build()
        val info = if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
        // Из фона Android может не дать: тогда качаем без уведомления.
        runCatching { setForeground(info) }.onFailure { Log.i(TAG, "без уведомления: ${it.message}") }
    }

    private fun isBotCheck(e: Throwable): Boolean =
        e is SignInConfirmNotBotException || e is ReCaptchaException || e.cause?.let(::isBotCheck) == true

    private fun describe(e: Throwable): String = when {
        isBotCheck(e) -> "YouTube просит доказать, что не робот, — попробую позже"
        e is IOException -> "оборвалась связь — докачаю"
        else -> e.message?.take(100) ?: e.javaClass.simpleName
    }

    companion object {
        private const val TAG = "Someday"
        private const val CHANNEL = "someday"
        private const val NOTIFICATION_ID = 7
    }
}

