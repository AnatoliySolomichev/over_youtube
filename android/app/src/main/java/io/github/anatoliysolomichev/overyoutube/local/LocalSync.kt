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
import java.io.BufferedReader
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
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

/**
 * Подписки из Google Takeout (zip) прямо на телефоне — для того, у кого нет
 * своего сервера. Таблица подписок узнаётся по содержимому: папки в выгрузке
 * названы на языке аккаунта.
 */
object TakeoutImport {
    /** id канала → название. */
    internal fun parseSubscriptions(csv: String): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        for (line in csv.lineSequence()) {
            val cells = splitCsv(line)
            if (cells.size < 2 || "youtube.com/channel/" !in cells[1]) continue
            val id = Links.channelId(cells[0]) ?: continue
            found[id] = cells.getOrNull(2)?.trim().orEmpty()
        }
        return found
    }

    private fun splitCsv(line: String): List<String> {
        val out = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' && quoted && i + 1 < line.length && line[i + 1] == '"' -> { cell.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                ch == ',' && !quoted -> { out += cell.toString(); cell.clear() }
                else -> cell.append(ch)
            }
            i++
        }
        out += cell.toString()
        return out
    }

    /** Подписывает на каналы из выгрузки. Возвращает (новых, всего в выгрузке). */
    suspend fun run(context: Context, uri: Uri): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, String>()
        context.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory || !entry.name.endsWith(".csv", ignoreCase = true)) continue
                    val text = BufferedReader(zip.reader(Charsets.UTF_8)).readText()
                    found += parseSubscriptions(text)
                }
            }
        } ?: throw LocalHub.Failure("Файл не открылся")
        if (found.isEmpty()) throw LocalHub.Failure("В выгрузке нет подписок — нужен zip из Google Takeout с «YouTube»")
        var added = 0
        for ((id, title) in found) if (LocalHub.subscribeNow(id, title, "takeout")) added++
        LocalRefresher.start(all = true)
        added to found.size
    }
}
