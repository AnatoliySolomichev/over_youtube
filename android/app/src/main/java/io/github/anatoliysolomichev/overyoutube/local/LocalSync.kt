package io.github.anatoliysolomichev.overyoutube.local

import android.content.Context
import android.net.Uri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.anatoliysolomichev.overyoutube.data.Api
import io.github.anatoliysolomichev.overyoutube.data.Note
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Без сервера лента живёт и в фоне: раз в полчаса телефон проверяет каналы,
 * которым пора (у затихших срок длиннее), и, если дома, сверяется с ПК.
 */
class LocalWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        LocalRefresher.run(all = false)
        PcAgent.sync(applicationContext)
        return Result.success()
    }

    companion object {
        private const val NAME = "local-feed"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<LocalWorker>(30, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(NAME)
        }
    }
}

/**
 * Переезд с сервера на телефон: подписки, лента, история, «Загрузки», теги,
 * архив с заметками. Сервер при этом не трогается — к нему можно вернуться.
 */
object ServerImport {
    suspend fun run(progress: (String) -> Unit) = withContext(Dispatchers.IO) {
        val api = Api.server
        progress("подписки")
        val channels = api.channels().channels
        progress("лента")
        val items = api.feed().items + api.history(limit = 500).items + api.someday().items
        progress("теги")
        val tags = api.tags().tags
        progress("архив")
        val archive = api.archiveOverview(limit = 500)
        val notes = HashMap<String, Note>()
        for (task in archive.tasks) {
            val id = task.videoId ?: continue
            if (id in notes) continue
            progress("заметки: ${notes.size + 1}")
            notes[id] = api.note(id)
        }
        val meta = api.meta()
        LocalHub.importAll(channels, items, tags, archive.tasks, notes, meta)
        progress("готово")
    }
}

/** Подписки из архива Google (Takeout) прямо на телефоне — серверу и ПК тут делать нечего. */
object TakeoutImport {
    /** Подписывает на каналы из файла. Возвращает (новых, всего в файле). Ролики
     *  приносит обход: он начинается сразу, за последнюю неделю — в ленту. */
    suspend fun run(context: Context, uri: Uri): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val found = (context.contentResolver.openInputStream(uri) ?: throw LocalHub.Failure("Файл не открылся"))
            .use(PickedFile::subscriptions)
        val added = LocalHub.subscribeAll(found, "takeout")
        LocalRefresher.start(all = true, queued = true)
        added to found.size
    }
}
