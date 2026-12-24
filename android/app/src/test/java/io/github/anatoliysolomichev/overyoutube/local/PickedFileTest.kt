package io.github.anatoliysolomichev.overyoutube.local

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Файл, который показали приложению, — тот ли он и что в нём. */
class PickedFileTest {
    private val a = "UCaaaaaaaaaaaaaaaaaaaaaa"
    private val b = "UC-_bbbbbbbbbbbbbbbbbbbb"
    private val russian = "Идентификатор канала,URL канала,Название канала\n" +
        "$a,http://www.youtube.com/channel/$a,\"Канал, с \"\"запятой\"\"\"\n" +
        "$b,http://www.youtube.com/channel/$b,Второй\n"
    private val both = mapOf(a to "Канал, с \"запятой\"", b to "Второй")

    private fun zip(vararg files: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            for ((name, text) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun read(bytes: ByteArray) = PickedFile.subscriptions(bytes.inputStream())

    private fun refusal(bytes: ByteArray): String =
        assertThrows(LocalHub.Failure::class.java) { read(bytes) }.message.orEmpty()

    @Test
    fun findsSubscriptionsAmongOtherFiles() {
        val archive = zip(
            "Takeout/archive_browser.html" to "<html></html>",
            // В чужих таблицах тоже бывают ссылки на каналы — это не подписки.
            "Takeout/YouTube и YouTube Music/комментарии/комментарии.csv" to
                "id,Канал,Текст\nx1,$a,\"смотри http://www.youtube.com/channel/$b, хороший\"\n",
            "Takeout/YouTube и YouTube Music/подписки/подписки.csv" to russian,
            "Takeout/YouTube и YouTube Music/плейлисты/мой.csv" to "id,Время\n7jR3QgUGPcQ,2026\n",
        )
        assertEquals(both, read(archive))
    }

    @Test
    fun readsUnpackedTable() {
        assertEquals(both, read(russian.toByteArray()))
        assertEquals(both, read(("\uFEFF" + russian.replace("\n", "\r\n")).toByteArray()))
    }

    @Test
    fun ignoresRowsThatAreNotSubscriptions() {
        val csv = "Channel Id,Channel Url,Channel Title\n$a,http://www.youtube.com/channel/$a,\n$b,https://example.com,Не подписка\n"
        assertEquals(mapOf(a to ""), read(csv.toByteArray()))
    }

    @Test
    fun explainsWhatIsWrong() {
        assertTrue("нет подписок" in refusal(zip("Takeout/YouTube/history.csv" to "a,b\n1,2\n")))
        assertTrue("нет подписок" in refusal("просто текст".toByteArray()))
        assertTrue("нет подписок" in refusal(ByteArray(0)))
        val tgz = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(russian.toByteArray()) } }
        assertTrue("ZIP" in refusal(tgz.toByteArray()))
    }

    @Test
    fun noticesTruncatedArchive() {
        // Длинный, чтобы обрыв пришёлся на середину таблицы.
        val long = russian + (1..5_000).joinToString("\n") { "строка $it,${it * 7919},${it * 104729}" }
        val archive = zip("Takeout/подписки.csv" to long)
        assertTrue("повреждён" in refusal(archive.copyOf(archive.size / 2)))
    }
}
