package io.github.anatoliysolomichev.overyoutube.local

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.BuildConfig
import io.github.anatoliysolomichev.overyoutube.someday.Someday
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Копия данных: без сервера подписки, лента, история и заметки есть только на
 * телефоне, и вместе с ним пропали бы. Копия — обычный файл (что внутри — BackupFile):
 * куда его положить, человек выбирает сам — в папку, на карту, в облако.
 *
 * Скачанных роликов в ней нет, только список «Загрузок»: их телефон скачает заново.
 */
object Backup {
    private const val DOWNLOADS = "downloads"
    /** Где в kv записано, когда сохраняли копию. */
    internal const val SAVED_AT = "copy_saved_at"

    /** «over_youtube-2026-12-25.zip». */
    fun fileName(): String = "over_youtube-" + SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date()) + ".zip"

    /** Когда последний раз сохраняли копию; null — ещё ни разу. */
    fun savedAt(): Double? = LocalHub.kv(SAVED_AT)?.toDoubleOrNull()

    /** Сохраняет копию туда, куда показали, и сверяет, что записалось. */
    suspend fun save(context: Context, uri: Uri): BackupFile.Totals = withContext(Dispatchers.IO) {
        val file = File(context.cacheDir, "copy-out.zip")
        try {
            val about = write(context, file)
            put(context.contentResolver, file, uri)
            if (!arrived(context.contentResolver, file, uri)) {
                throw LocalHub.Failure(
                    "Копия записана, но прочитать её обратно не вышло. Проверь, что файл на месте, " +
                        "или сохрани копию в другую папку.",
                )
            }
            LocalHub.setKv(SAVED_AT, about.madeAt.toString())
            about.totals
        } finally {
            file.delete()
        }
    }

    private fun put(resolver: ContentResolver, file: File, uri: Uri) {
        var opened = false
        try {
            output(resolver, uri).use { out ->
                opened = true
                file.inputStream().use { it.copyTo(out) }
            }
        } catch (e: Exception) {
            // Недописанная копия хуже, чем никакой: на неё бы понадеялись. А не открылось на
            // запись — на этом месте может быть цела прежняя, стираем, только если там пусто.
            if (opened || isEmpty(resolver, uri)) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            val why = e.message?.let { if ("ENOSPC" in it) "кончилось место" else it } ?: "сюда не пишется"
            throw LocalHub.Failure("Копия не сохранилась: $why. Выбери другую папку.")
        }
    }

    private fun isEmpty(resolver: ContentResolver, uri: Uri): Boolean =
        runCatching { resolver.openInputStream(uri)?.use { it.read() < 0 } }.getOrNull() == true

    /** Дошло ли всё до места. Облако отдаёт записанное не сразу — несколько секунд ждём. */
    private suspend fun arrived(resolver: ContentResolver, file: File, uri: Uri): Boolean {
        for (pause in listOf(0L, 500L, 1500L, 3000L)) {
            delay(pause)
            val whole = runCatching {
                resolver.openInputStream(uri)?.use { saved -> file.inputStream().use { same(it, saved) } }
            }
            if (whole.getOrNull() == true) return true
        }
        return false
    }

    private fun write(context: Context, file: File): BackupFile.About {
        val wanted = Someday.all(context)
        val downloads = BackupFile.Table(DOWNLOADS, wanted.size) { row ->
            for (meta in wanted) {
                row(JsonObject(mapOf("video_id" to JsonPrimitive(meta.videoId), "quality" to JsonPrimitive(meta.quality))))
            }
        }
        val about = LocalHub.snapshot { totals, tables ->
            file.outputStream().use { out ->
                BackupFile.write(out, BuildConfig.VERSION_NAME, LocalHub.now(), totals, AppSettings.toCopy(), tables + downloads)
            }
        }
        BackupFile.open(file).close()
        return about
    }

    /** «wt» — стереть прежнее: сохраняют и поверх старой копии. Не все облака его знают. */
    private fun output(resolver: ContentResolver, uri: Uri): OutputStream =
        runCatching { resolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: resolver.openOutputStream(uri) ?: throw IOException("сюда не пишется")

    private fun same(a: InputStream, b: InputStream): Boolean {
        val left = a.buffered()
        val right = b.buffered()
        while (true) {
            val byte = left.read()
            if (byte != right.read()) return false
            if (byte < 0) return true
        }
    }

    // --- восстановление ------------------------------------------------------

    /** Копия, которую выбрали, — уже у себя: облако второй раз не спрашиваем. */
    private fun chosen(context: Context) = File(context.cacheDir, "copy-in.zip")

    /** Что было на телефоне до последнего восстановления: выбрал не ту копию — вернёт. */
    private fun before(context: Context) = File(context.filesDir, "before-restore.zip")

    suspend fun isCopy(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(uri)?.use(BackupFile::looksLike) ?: false
    }

    /** Забирает выбранную копию и проверяет её целиком. Данные пока не тронуты. */
    suspend fun take(context: Context, uri: Uri): BackupFile.About = withContext(Dispatchers.IO) {
        val file = chosen(context)
        (context.contentResolver.openInputStream(uri) ?: throw LocalHub.Failure("Файл не открылся"))
            .use { input -> file.outputStream().use { input.copyTo(it) } }
        BackupFile.open(file).use { it.about }
    }

    /** Передумал восстанавливать. */
    fun drop(context: Context) {
        chosen(context).delete()
    }

    /** Что сейчас на телефоне — то, что восстановление заменит. */
    suspend fun here(): BackupFile.Totals = withContext(Dispatchers.IO) { LocalHub.totals() }

    suspend fun restore(context: Context): BackupFile.Totals = replace(context, chosen(context)) { copy ->
        LocalHub.setKv(SAVED_AT, copy.about.madeAt.toString())   // эта копия и есть последняя
    }

    fun canUndo(context: Context): Boolean = before(context).exists()

    /** Что вернёт undo. */
    suspend fun beforeRestore(context: Context): BackupFile.About = withContext(Dispatchers.IO) {
        BackupFile.open(before(context)).use { it.about }
    }

    /** Возвращает то, что было до восстановления. И это можно отменить так же. */
    suspend fun undo(context: Context): BackupFile.Totals = replace(context, before(context))

    /** Меняет всё, что есть, на то, что в копии. Прежнее остаётся рядом, файлом. */
    private suspend fun replace(
        context: Context, from: File, then: (BackupFile.Copy) -> Unit = {},
    ): BackupFile.Totals = withContext(Dispatchers.IO) {
        val spare = File(context.filesDir, "before-restore.tmp")
        val keep = !LocalHub.totals().isEmpty
        try {
            if (keep) write(context, spare)
            BackupFile.open(from).use { copy ->
                LocalHub.replaceWith(copy)
                // В базе прежнего уже нет — сперва оно, остальное потом. Копия открыта, и
                // стереть её файл можно: дочитается.
                from.delete()
                if (keep) spare.renameTo(before(context))
                then(copy)
                AppSettings.fromCopy(context, copy.settings)
                // Список «Загрузок» — в базе; не записалось качество — скачаются в обычном.
                runCatching { restoreDownloads(context, copy) }
            }
        } finally {
            spare.delete()
        }
        AppSettings.setServerless(context, true)
        // Пока копия лежала, вышло новое; а задания архива из неё ждут ПК.
        LocalRefresher.start(all = true, queued = true)
        PcAgent.syncSoon()
        LocalHub.totals()
    }

    /** «Загрузки» скачаются заново — в том же качестве, что были. */
    private fun restoreDownloads(context: Context, copy: BackupFile.Copy) {
        val quality = HashMap<String, String>()
        copy.rows(DOWNLOADS) { row ->
            fun text(name: String) = (row[name] as? JsonPrimitive)?.content.orEmpty()
            if (text("quality") in Someday.QUALITIES) quality[text("video_id")] = text("quality")
        }
        Someday.add(context, LocalHub.somedayNow().map { it to (quality[it.videoId] ?: AppSettings.downloadQuality.value) })
    }
}
