package io.github.anatoliysolomichev.overyoutube.local

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/**
 * Файл, который показали приложению: архив Google с подписками. Что внутри,
 * узнаётся по содержимому, а не по именам: папки и файлы в выгрузке названы на
 * языке аккаунта («подписки/подписки.csv»). Распаковал сам — годится и таблица.
 */
object PickedFile {
    /** Таблица подписок и для тысяч каналов — меньше мегабайта. */
    private const val MAX_CSV = 8 * 1024 * 1024

    private const val NO_SUBSCRIPTIONS =
        "В этом файле нет подписок. Проверь на странице Google: тот ли это аккаунт, с которым ты " +
            "смотришь YouTube, и отмечены ли «подписки». Прислал Google несколько архивов — попробуй другие."
    private const val BROKEN = "Файл повреждён: похоже, он скачался не целиком. Скачай его ещё раз."

    /** id канала → название. Не тот файл — LocalHub.Failure с подсказкой. */
    fun subscriptions(input: InputStream): Map<String, String> {
        val file = BufferedInputStream(input)
        val head = file.peek(4)
        val found = when {
            head.startsWith(0x50, 0x4B) -> try {
                fromZip(ZipInputStream(file))
            } catch (e: ZipException) {
                throw LocalHub.Failure(BROKEN)
            } catch (e: EOFException) {
                throw LocalHub.Failure(BROKEN)
            }
            head.startsWith(0x1F, 0x8B) -> throw LocalHub.Failure(
                "Это архив .tgz. Создай экспорт ещё раз и оставь формат ZIP."
            )
            else -> parseSubscriptions(file.head(MAX_CSV).lineSequence())
        }
        if (found.isEmpty()) throw LocalHub.Failure(NO_SUBSCRIPTIONS)
        return found
    }

    private fun fromZip(zip: ZipInputStream): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        while (true) {
            val entry = zip.nextEntry ?: break
            if (entry.isDirectory || !entry.name.endsWith(".csv", ignoreCase = true)) continue
            // Читателя не закрываем: вместе с ним закрылся бы и весь архив.
            found += parseSubscriptions(zip.bufferedReader().lineSequence())
        }
        return found
    }

    /** Строки «id канала, ссылка на канал, название»; прочие таблицы выгрузки — мимо. */
    internal fun parseSubscriptions(lines: Sequence<String>): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        for (line in lines) {
            if ("youtube.com/channel/" !in line) continue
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

    private fun ByteArray.startsWith(vararg bytes: Int) =
        size >= bytes.size && bytes.indices.all { this[it] == bytes[it].toByte() }

    private fun BufferedInputStream.peek(count: Int): ByteArray {
        mark(count)
        return bytes(count).also { reset() }
    }

    private fun InputStream.head(limit: Int): String = bytes(limit).toString(Charsets.UTF_8)

    private fun InputStream.bytes(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(minOf(limit, 64 * 1024))
        while (out.size() < limit) {
            val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}
