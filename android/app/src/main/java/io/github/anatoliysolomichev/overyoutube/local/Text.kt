package io.github.anatoliysolomichev.overyoutube.local

import java.net.URI
import java.text.Normalizer

/**
 * Теги и ссылки — так же, как их разбирает сервер (ytarchive/tags.py и
 * links.py): без сервера телефон ведёт заметки и реестр тегов сам, и
 * «#Нон-Фикшн» с любой клавиатуры должен давать тот же «нон_фикшн».
 */
object Tags {
    private val TAG_RE = Regex("""#([^\s#]+)""")
    private val INVISIBLE = setOf('\u00A0', '\u200B', '\u200C', '\u200D', '\u2060', '\uFE0E', '\uFE0F', '\uFEFF')
    private val SEPARATORS = Regex("""[\s\-‑‒–—]+""")
    // Как \w у Python: буквы, цифры, подчёркивание. Флага (?U) Android не знает.
    private val NOT_WORD = Regex("""[^\p{L}\p{N}_]""")

    /** «#Нон-Фикшн», «#нон фикшн», «#нон_фикшн» → «нон_фикшн». */
    fun normalize(tag: String): String {
        var t = tag.trimStart('#')
        t = Normalizer.normalize(t, Normalizer.Form.NFKC)
        t = t.filterNot { it in INVISIBLE }.trim().lowercase()
        t = SEPARATORS.replace(t, "_")
        t = NOT_WORD.replace(t, "")
        return t.trim('_')
    }

    /** Решётка после буквы — не тег («C#»), кроме слитной цепочки «#а#б». */
    private fun accepted(text: String): List<MatchResult> {
        val out = mutableListOf<MatchResult>()
        var prevEnd = -1
        for (m in TAG_RE.findAll(text)) {
            val start = m.range.first
            if (start != 0 && start != prevEnd && text[start - 1].isLetterOrDigit()) continue
            prevEnd = m.range.last + 1
            out += m
        }
        return out
    }

    /** Теги из текста по порядку, без повторов; «#1», «#12» — нумерация, не теги. */
    fun extract(text: String): List<String> {
        val seen = LinkedHashSet<String>()
        for (m in accepted(text)) {
            val tag = normalize(m.groupValues[1])
            if (tag.isEmpty() || (tag.all { it.isDigit() } && tag.length < 3)) continue
            seen += tag
        }
        return seen.toList()
    }

    /** Текст без тегов; keepLines — абзацы остаются абзацами. */
    fun stripTags(text: String, keepLines: Boolean = false): String {
        if (!keepLines) return TAG_RE.replace(text, "").split(Regex("""\s+""")).filter { it.isNotEmpty() }.joinToString(" ")
        val lines = text.lines().map { line ->
            TAG_RE.replace(line, "").split(Regex("""\s+""")).filter { it.isNotEmpty() }.joinToString(" ")
        }
        return lines.joinToString("\n").replace(Regex("""\n{3,}"""), "\n\n").trim()
    }

    /** Меняет в тексте тег old на new (null — убирает), как бы он ни был записан. */
    fun replaceTag(text: String, old: String, new: String?): String {
        if (text.isEmpty() || old.isEmpty()) return text
        val sb = StringBuilder()
        var last = 0
        var changed = false
        for (m in accepted(text)) {
            if (normalize(m.groupValues[1]) != old) continue
            sb.append(text, last, m.range.first)
            if (new != null) sb.append('#').append(new)
            last = m.range.last + 1
            changed = true
        }
        if (!changed) return text
        sb.append(text, last, text.length)
        var result = sb.toString()
        if (new == null) {
            result = result.lines().joinToString("\n") { it.replace(Regex("""[ \t]{2,}"""), " ").trim() }.trim()
        }
        return result
    }

    /** Похожесть строк как у difflib.SequenceMatcher.ratio() на сервере. */
    fun ratio(a: String, b: String): Double {
        if (a.isEmpty() && b.isEmpty()) return 1.0
        return 2.0 * matching(a, 0, a.length, b, 0, b.length) / (a.length + b.length)
    }

    private fun matching(a: String, alo: Int, ahi: Int, b: String, blo: Int, bhi: Int): Int {
        var bestI = alo
        var bestJ = blo
        var best = 0
        for (i in alo until ahi) {
            for (j in blo until bhi) {
                var k = 0
                while (i + k < ahi && j + k < bhi && a[i + k] == b[j + k]) k++
                if (k > best) {
                    bestI = i; bestJ = j; best = k
                }
            }
        }
        if (best == 0) return 0
        return best + matching(a, alo, bestI, b, blo, bestJ) +
            matching(a, bestI + best, ahi, b, bestJ + best, bhi)
    }

    /** Пары, которые, возможно, стоит слить: похожие написанием или одна —
     *  начало другой («конспирология» — «конспирология_теория_заговора»). */
    fun similarPairs(tags: List<String>, threshold: Double = 0.8): List<Pair<String, String>> {
        val sorted = tags.toSortedSet().toList()
        val pairs = mutableListOf<Pair<String, String>>()
        for (i in sorted.indices) {
            for (j in i + 1 until sorted.size) {
                val a = sorted[i]
                val b = sorted[j]
                val (short, long) = if (a.length <= b.length) a to b else b to a
                val prefix = short.length >= 5 && long.startsWith(short)
                if (prefix || ratio(a, b) >= threshold) pairs += a to b
            }
        }
        return pairs
    }
}

object Links {
    private val URL_RE = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private val ID_RE = Regex("""[A-Za-z0-9_-]{11}""")
    private val CHANNEL_ID_RE = Regex("""UC[A-Za-z0-9_-]{22}""")
    private val CHANNEL_URL_RE = Regex("""youtube\.com/channel/(UC[A-Za-z0-9_-]{22})(?![A-Za-z0-9_-])""")
    private val HANDLE_RE = Regex("""@[\p{L}\p{N}._·-]{2,}""")
    private const val SITE = "https://www.youtube.com"
    private val HOSTS = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be", "www.youtu.be")

    fun isVideoId(text: String) = ID_RE.matches(text)
    fun isChannelId(text: String) = CHANNEL_ID_RE.matches(text)

    /** id канала из «UC…» или из ссылки youtube.com/channel/UC…; @имя — нет. */
    fun channelId(text: String): String? {
        val t = text.trim()
        if (isChannelId(t)) return t
        return CHANNEL_URL_RE.find(t)?.groupValues?.get(1)
    }

    /** Ссылка на канал из того, что вставили или набрали: youtube.com/@имя (и без
     *  https://, и с хвостом /videos или ?si=…), /channel/UC…, /c/…, /user/…, само
     *  «@имя» или id. На канал не похоже — null. */
    fun findChannel(text: String): String? {
        val t = text.trim()
        if (isChannelId(t)) return "$SITE/channel/$t"
        if (HANDLE_RE.matches(t)) return "$SITE/$t"
        val uri = URL_RE.find(if ("://" in t) t else "https://$t")?.let { uri(it.value) } ?: return null
        if (uri.host?.lowercase() !in HOSTS) return null
        val parts = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        val first = parts.firstOrNull() ?: return null
        if (first.length > 1 && first.startsWith("@")) return "$SITE/$first"
        val name = parts.getOrNull(1) ?: return null
        val known = if (first == "channel") isChannelId(name) else first == "c" || first == "user"
        return if (known) "$SITE/$first/$name" else null
    }

    /** Ссылка из текста: знаки в конце — уже не её. */
    private fun uri(url: String): URI? =
        runCatching { URI(url.trim().trimEnd('.', ',', ';', ':', '!', '?', ')', '»', '"', '\'')) }.getOrNull()

    /** id ролика из любой формы ссылки YouTube. */
    fun videoId(url: String): String? {
        val uri = uri(url) ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (host !in HOSTS) return null
        val path = uri.path.orEmpty()
        if (host.endsWith("youtu.be")) return path.trim('/').substringBefore('/').takeIf(::isVideoId)
        if (path == "/watch") {
            val v = uri.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("v=") }?.removePrefix("v=")
            return v?.takeIf(::isVideoId)
        }
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.size >= 2 && parts[0] in setOf("shorts", "live", "embed", "v")) return parts[1].takeIf(::isVideoId)
        return null
    }

    /** Все ролики из текста, без повторов. */
    fun extract(text: String): List<String> =
        URL_RE.findAll(text).mapNotNull { videoId(it.value) }.distinct().toList()

    /** id ролика из поиска: ссылка любой формы, в том числе без https://, или сам id. */
    fun findVideoId(text: String): String? {
        val t = text.trim()
        if (isVideoId(t)) return t
        return extract(if ("://" in t) t else "https://$t").firstOrNull()
    }

    /** Текст без ссылок на ролики: заметку из Telegram правят без ссылки. */
    fun stripVideoLinks(text: String): String =
        URL_RE.replace(text) { if (videoId(it.value) != null) "" else it.value }
            .lines().joinToString("\n") { it.trim() }.trim()

    fun canonical(videoId: String) = "https://www.youtube.com/watch?v=$videoId"
}
