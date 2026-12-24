package io.github.anatoliysolomichev.overyoutube.local

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Копия данных: что записали, то и прочитали, а испорченное — не прочитали. */
class BackupFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val totals = BackupFile.Totals(subscriptions = 2, feed = 300, history = 7, downloads = 1, notes = 1)
    private val settings = BackupFile.Settings(screenOn = -1, playQuality = 480, downloadQuality = "audio")
    private val rows = mapOf(
        "feed" to (1..300).map { n ->
            row("video_id" to "id%09d".format(n), "title" to "Ролик $n", "position" to n / 7.0, "duration" to n * 60L)
        },
        "notes" to listOf(
            row("video_id" to "7jR3QgUGPcQ", "text" to "Две строки,\nкавычки «ёлочки» и \"лапки\", \\ и 🎬\r\n\tтаб", "updated_at" to 1798149097.123457),
        ),
        "tags" to emptyList(),
    )

    private fun row(vararg fields: Pair<String, Any>) = JsonObject(
        fields.associate { (name, value) ->
            name to if (value is Number) JsonPrimitive(value) else JsonPrimitive(value.toString())
        },
    )

    private fun file(bytes: ByteArray): File = folder.newFile().apply { writeBytes(bytes) }

    private fun copy(rows: Map<String, List<JsonObject>> = this.rows): ByteArray = ByteArrayOutputStream().also { out ->
        val tables = rows.map { (name, list) -> BackupFile.Table(name, list.size) { row -> list.forEach(row) } }
        BackupFile.write(out, "0.10", 1798149100.5, totals, settings, tables)
    }.toByteArray()

    /** Тот же zip, но содержимое одного файла внутри — другое. */
    private fun ByteArray.with(name: String, text: String): ByteArray = ByteArrayOutputStream().also { out ->
        ZipFile(file(this)).use { old ->
            ZipOutputStream(out).use { zip ->
                for (entry in old.entries()) {
                    zip.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == name) zip.write(text.toByteArray()) else old.getInputStream(entry).copyTo(zip)
                    zip.closeEntry()
                }
            }
        }
    }.toByteArray()

    private fun refusal(bytes: ByteArray): String =
        assertThrows(LocalHub.Failure::class.java) { BackupFile.open(file(bytes)) }.message.orEmpty()

    @Test
    fun readsBackWhatWasWritten() {
        BackupFile.open(file(copy())).use { copy ->
            assertEquals(totals, copy.about.totals)
            assertEquals(1798149100.5, copy.about.madeAt, 0.0)
            assertEquals("0.10", copy.about.app)
            assertEquals(settings, copy.settings)
            assertNull(copy.settings.pauseScreen)
            for ((table, expected) in rows) {
                val found = mutableListOf<JsonObject>()
                copy.rows(table) { found += it }
                assertEquals(expected, found)
            }
            copy.rows("нет такой таблицы") { throw AssertionError("лишняя строка $it") }
        }
    }

    /** Время заметки сверяют с временем отправки на ПК на точное равенство. */
    @Test
    fun keepsNumbersExactly() {
        val times = listOf(1798149097.123457, 0.1 + 0.2, 1.0 / 3, 1e10, -0.0, 0.0, Double.MIN_VALUE, Double.MAX_VALUE)
        val table = mapOf("t" to times.map { row("at" to it, "n" to Long.MAX_VALUE) })
        BackupFile.open(file(copy(table))).use { copy ->
            val found = mutableListOf<Double>()
            copy.rows("t") { row ->
                found += (row["at"] as JsonPrimitive).content.toDouble()
                assertEquals(Long.MAX_VALUE, (row["n"] as JsonPrimitive).content.toLong())
            }
            assertEquals(times, found)
        }
    }

    @Test
    fun refusesDamagedCopies() {
        val whole = copy()
        // Обрезан в любом месте, лишь бы было видно, что это была копия.
        for (part in listOf(whole.size / 4, whole.size / 2, whole.size - 40, whole.size - 1)) {
            assertTrue("длина $part", "повреждена" in refusal(whole.copyOf(part)))
        }
        // Испорчен один байт — где угодно внутри таблицы.
        val feedAt = String(whole, Charsets.ISO_8859_1).indexOf("feed.jsonl") + 10
        for (shift in listOf(5, 200, 900)) {
            val spoiled = whole.copyOf().also { it[feedAt + shift] = (it[feedAt + shift] + 1).toByte() }
            assertTrue("байт $shift", "повреждена" in refusal(spoiled))
        }
        // Архив цел, а строк не столько или это не строки.
        assertTrue("повреждена" in refusal(whole.with("notes.jsonl", "")))
        assertTrue("повреждена" in refusal(whole.with("notes.jsonl", "{\"video_id\":\n")))
        assertTrue("повреждена" in refusal(whole.with("notes.jsonl", "[1]\n")))
    }

    @Test
    fun refusesForeignAndNewerFiles() {
        assertTrue("не копия" in refusal("просто текст".toByteArray()))
        assertTrue("не копия" in refusal(ByteArray(0)))
        val foreign = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { it.putNextEntry(ZipEntry("Takeout/подписки.csv")); it.write(1); it.closeEntry() }
        }.toByteArray()
        assertTrue("не копия" in refusal(foreign))
        assertTrue("не копия" in refusal(copy().with("about.json", "{\"kind\":\"другое\",\"format\":1}")))
        assertTrue("более новой" in refusal(copy().with("about.json", "{\"kind\":\"over_youtube\",\"format\":2}")))
    }

    /** Новая версия добавит в копию своё — эта прочтёт то, что знает. */
    @Test
    fun toleratesUnknownFields() {
        val newer = copy(mapOf("tags" to emptyList()))
            .with("about.json", "{\"kind\":\"over_youtube\",\"format\":1,\"mood\":\"ok\",\"totals\":{\"feed\":5,\"likes\":3},\"rows\":{\"tags\":0}}")
            .with("settings.json", "{\"play_quality\":720,\"theme\":\"dark\"}")
        BackupFile.open(file(newer)).use { copy ->
            assertEquals(5, copy.about.totals.feed)
            assertEquals(720, copy.settings.playQuality)
        }
    }

    @Test
    fun recognizesCopyByItsBeginning() {
        assertTrue(BackupFile.looksLike(copy().inputStream()))
        assertTrue(BackupFile.looksLike(copy().copyOf(400).inputStream()))
        assertFalse(BackupFile.looksLike("просто текст".byteInputStream()))
        assertFalse(BackupFile.looksLike(ByteArray(0).inputStream()))
    }

    /** Счёт строк в начале файла и сами строки не сошлись — такой файл не отдаём. */
    @Test
    fun refusesToWriteWrongCount() {
        val lying = BackupFile.Table("feed", 2) { row -> row(row("video_id" to "x")) }
        assertThrows(IOException::class.java) {
            BackupFile.write(ByteArrayOutputStream(), "0.10", 0.0, totals, settings, listOf(lying))
        }
    }
}
