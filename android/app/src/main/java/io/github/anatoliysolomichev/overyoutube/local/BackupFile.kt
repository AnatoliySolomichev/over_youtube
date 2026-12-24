package io.github.anatoliysolomichev.overyoutube.local

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Файл с копией данных приложения — zip, который человек хранит сам:
 *
 * - about.json — чьё это, когда сделано и сколько внутри строк: по числам видно, что
 *   файл цел, и по ним же решают, восстанавливать ли;
 * - <таблица>.jsonl — строка таблицы на строку файла; пустые столбцы пропущены;
 * - settings.json — настройки.
 *
 * Здесь только сам файл, без Android: что в него класть и как из него
 * восстанавливать, знают Backup и LocalHub.
 */
object BackupFile {
    private const val KIND = "over_youtube"
    private const val ABOUT = "about.json"
    private const val SETTINGS = "settings.json"

    /** Растёт, только если прежнее приложение поймёт новую копию неверно. Новый столбец
     *  или таблица — не повод: незнакомое пропускается. */
    private const val FORMAT = 1

    private const val FOREIGN =
        "Это не копия данных over_youtube. Файл копии называется так: over_youtube-2026-12-25.zip, дата — своя."
    private const val NEWER = "Копия сделана более новой версией приложения. Обнови его и попробуй снова."
    private const val BROKEN = "Копия повреждена: файл сохранился или скачался не целиком. Попробуй другую."

    /** Выбрали что-то другое. */
    fun foreign() = LocalHub.Failure(FOREIGN)

    @Serializable
    data class About(
        val kind: String = "",
        val format: Int = 0,
        /** Версия приложения, сделавшего копию. */
        val app: String = "",
        @SerialName("made_at") val madeAt: Double = 0.0,
        val totals: Totals = Totals(),
        /** Таблица → сколько в ней строк. */
        val rows: Map<String, Int> = emptyMap(),
    )

    /** Сколько чего накоплено — словами, понятными человеку. */
    @Serializable
    data class Totals(
        val subscriptions: Int = 0,
        /** Непросмотренных в ленте. */
        val feed: Int = 0,
        val history: Int = 0,
        /** В «Загрузках». */
        val downloads: Int = 0,
        val notes: Int = 0,
    ) {
        val isEmpty: Boolean get() = subscriptions + feed + history + downloads + notes == 0
    }

    /** null — в копии этого нет: остаётся, как на телефоне. */
    @Serializable
    data class Settings(
        @SerialName("screen_on_minutes") val screenOn: Int? = null,
        @SerialName("pause_screen_seconds") val pauseScreen: Int? = null,
        @SerialName("play_quality") val playQuality: Int? = null,
        @SerialName("download_quality") val downloadQuality: String? = null,
        @SerialName("sleep_custom_minutes") val sleepCustom: Int? = null,
    )

    /** Таблица для записи: сколько в ней строк и как их пройти. */
    class Table(val name: String, val count: Int, val each: ((JsonObject) -> Unit) -> Unit)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    fun write(
        out: OutputStream, app: String, madeAt: Double, totals: Totals, settings: Settings, tables: List<Table>,
    ): About {
        val about = About(KIND, FORMAT, app, madeAt, totals, tables.associate { it.name to it.count })
        val zip = ZipOutputStream(out.buffered())
        fun entry(name: String, content: () -> Unit) {
            zip.putNextEntry(ZipEntry(name))
            content()
            zip.closeEntry()
        }
        // Первым: по нему копию узнают, не читая файл дальше.
        entry(ABOUT) { zip.write(json.encodeToString(About.serializer(), about).toByteArray()) }
        entry(SETTINGS) { zip.write(json.encodeToString(Settings.serializer(), settings).toByteArray()) }
        for (table in tables) entry("${table.name}.jsonl") {
            var written = 0
            table.each { row ->
                zip.write((row.toString() + "\n").toByteArray())
                written++
            }
            if (written != table.count) throw IOException("${table.name}: строк $written вместо ${table.count}")
        }
        zip.finish()
        zip.flush()
        return about
    }

    /** Похоже ли на копию — по началу файла; дальше он может быть и повреждён. */
    fun looksLike(input: InputStream): Boolean = try {
        ZipInputStream(input).nextEntry?.name == ABOUT
    } catch (e: IOException) {
        false
    }

    /** Открывает копию и проверяет её целиком, до последней строки: данные на телефоне
     *  меняют, только когда точно есть на что. Не вышло — LocalHub.Failure. */
    fun open(file: File): Copy {
        val zip = try {
            ZipFile(file)
        } catch (e: IOException) {
            // Начало от копии, а оглавления в конце нет — обрезана.
            throw if (file.inputStream().use(::looksLike)) LocalHub.Failure(BROKEN) else foreign()
        }
        try {
            val copy = readable {
                val about = zip.text(ABOUT)?.let { json.decodeFromString(About.serializer(), it) }
                if (about == null || about.kind != KIND) throw foreign()
                if (about.format > FORMAT) throw LocalHub.Failure(NEWER)
                Copy(zip, about, zip.text(SETTINGS)?.let { json.decodeFromString(Settings.serializer(), it) } ?: Settings())
            }
            for ((table, count) in copy.about.rows) {
                var found = 0
                copy.rows(table) { found++ }
                if (found != count) throw LocalHub.Failure(BROKEN)
            }
            return copy
        } catch (e: Throwable) {
            zip.close()
            throw e
        }
    }

    /** Проверенная копия. */
    class Copy internal constructor(
        private val zip: ZipFile, val about: About, val settings: Settings,
    ) : Closeable by zip {
        /** Строки таблицы по одной; нет такой таблицы — ни одной. */
        fun rows(table: String, row: (JsonObject) -> Unit) = readable {
            zip.read("$table.jsonl") { input ->
                input.bufferedReader().forEachLine { row(json.parseToJsonElement(it).jsonObject) }
            }
        }
    }

    private fun ZipFile.text(name: String): String? = read(name) { it.readBytes().toString(Charsets.UTF_8) }

    /** ZipFile контрольную сумму не сверяет — сверяем сами. */
    private fun <T> ZipFile.read(name: String, block: (InputStream) -> T): T? {
        val entry = getEntry(name) ?: return null
        val input = CheckedInputStream(getInputStream(entry), CRC32())
        return input.use {
            block(it).also { if (input.checksum.value != entry.crc) throw ZipException("$name: не сходится сумма") }
        }
    }

    /** Что не разобралось, то повреждено. */
    private fun <T> readable(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw LocalHub.Failure(BROKEN)
    } catch (e: SerializationException) {
        throw LocalHub.Failure(BROKEN)
    } catch (e: IllegalArgumentException) {
        throw LocalHub.Failure(BROKEN)
    }
}
