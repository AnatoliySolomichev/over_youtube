package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.github.anatoliysolomichev.overyoutube.data.TagInfo
import io.github.anatoliysolomichev.overyoutube.local.Tags

/*
 * Подсказки тегов под полем заметки. Решётку набирать не нужно: пишешь слова,
 * подходящие теги встают первыми, нажатие ставит тег. Сам по себе ни один тег в
 * заметку не попадает — только нажатием или решёткой.
 *
 * Слово, за которым стоит курсор, ещё пишется — тег встаёт на его место:
 * «укра» → «#украина». За пробелом слово закончено и остаётся словом, а тег
 * встаёт в конец: «Ситуация в украине » → «Ситуация в украине #украина».
 */

/** Тег под полем; fits — подошёл к написанному, а не просто частый. */
internal data class TagHint(val tag: String, val fits: Boolean)

/** Последние слова перед курсором, написанные как тег, и где они начинаются. */
private class Phrase(val start: Int, val text: String)

/**
 * Что предложить: после решётки — только подходящие, сперва по началу, потом по
 * середине. Без неё — теги к слову, которое пишется, потом к уже написанным
 * словам, потом самые частые. Уже стоящие в тексте не предлагаются.
 */
internal fun tagHints(value: TextFieldValue, known: List<TagInfo>, limit: Int = 12): List<TagHint> {
    val text = value.text
    val present = Tags.extract(text).toSet()
    val pool = known.filter { it.tag !in present }.distinctBy { it.tag }

    typingTag(value)?.let { typing ->
        if (typing.isEmpty()) return pool.take(limit).map { TagHint(it.tag, fits = false) }
        val key = fold(typing)
        val (starts, others) = pool.partition { fold(it.tag).startsWith(key) }
        return (starts + others.filter { key in fold(it.tag) }).take(limit).map { TagHint(it.tag, fits = true) }
    }

    val phrases = typedPhrases(value)
    val typed = pool.mapNotNull { info -> typedAs(phrases, info.tag)?.let { info to it.rank } }
        .sortedBy { it.second }.map { it.first }
    val words = WORD.findAll(Tags.stripTags(text)).map { fold(it.value) }.toList()
    val written = pool.mapNotNull { info -> writtenAt(words, info.tag)?.let { info to it } }
        .sortedByDescending { it.second }.map { it.first }
    val fitting = (typed + written).distinct()
    val frequent = pool.filter { it.uses > 0 && it !in fitting }
    return (fitting.map { TagHint(it.tag, fits = true) } + frequent.map { TagHint(it.tag, fits = false) }).take(limit)
}

/** Нажали на тег: он встаёт на место того, что набирается, или в конец текста. */
internal fun insertTag(value: TextFieldValue, tag: String): TextFieldValue {
    val text = value.text
    val cursor = value.selection.end
    val start = if (typingTag(value) != null) text.lastIndexOf('#', cursor - 1)
    else typedAs(typedPhrases(value), tag)?.start
    if (start == null) {
        val gap = if (text.isEmpty() || text.last().isWhitespace()) "" else " "
        val result = "$text$gap#$tag "
        // Писал в середине — курсор там и остаётся.
        val atEnd = text.substring(cursor).isBlank()
        return TextFieldValue(result, if (atEnd) TextRange(result.length) else value.selection)
    }
    val head = text.substring(0, start) + "#$tag"
    val rest = text.substring(cursor)
    val next = rest.firstOrNull()
    return when {
        next == ' ' -> TextFieldValue(head + rest, TextRange(head.length + 1))
        // Запятая или скобка сразу за словом: пробел перед ними ни к чему.
        next != null && !next.isWhitespace() && !isWordChar(next) && next != '#' ->
            TextFieldValue(head + rest, TextRange(head.length))
        else -> TextFieldValue("$head $rest", TextRange(head.length + 1))
    }
}

/** Тег после решётки, который сейчас набирается: «…#кон|» → «кон»; «#|» → «». */
internal fun typingTag(value: TextFieldValue): String? {
    if (!value.selection.collapsed) return null
    val text = value.text.substring(0, value.selection.end)
    val hash = text.lastIndexOf('#')
    if (hash < 0 || !isTagStart(text, hash)) return null
    val tail = text.substring(hash + 1)
    return if (tail.any { it.isWhitespace() }) null else tail.lowercase()
}

/** «C#» — не тег: решётка сразу после буквы. */
private fun isTagStart(text: String, hash: Int) = hash == 0 || !text[hash - 1].isLetterOrDigit()

private fun isWordChar(c: Char) = c.isLetterOrDigit() || c == '_' || c == '-'

/**
 * Последнее слово перед курсором, последние два, три, четыре: «история росс|» —
 * это и «росс», и «история_росс» для тега «история_россии». Курсор за пробелом
 * или внутри слова — ничего не пишется.
 */
private fun typedPhrases(value: TextFieldValue): List<Phrase> {
    val text = value.text
    val cursor = value.selection.end
    if (!value.selection.collapsed || text.getOrNull(cursor)?.let(::isWordChar) == true) return emptyList()
    val phrases = mutableListOf<Phrase>()
    var end = cursor
    while (phrases.size < 4) {
        var start = end
        while (start > 0 && isWordChar(text[start - 1])) start--
        while (start < end && !text[start].isLetterOrDigit()) start++   // «- слово»: тире не наше
        if (start == end) break
        val hash = start > 0 && text[start - 1] == '#' && isTagStart(text, start - 1)
        phrases += Phrase(if (hash) start - 1 else start, fold(Tags.normalize(text.substring(start, cursor))))
        end = start
        while (end > 0 && text[end - 1] == ' ') end--
        if (end == start) break
    }
    return phrases
}

private class Typed(val start: Int, val rank: Int)

/** Набирается этот тег? Слова — его начало или начало его части; больше слов — точнее. */
private fun typedAs(phrases: List<Phrase>, tag: String): Typed? {
    val key = fold(tag)
    for (i in phrases.indices.reversed()) {
        val phrase = phrases[i]
        if (phrase.text.length < 2) continue
        val rank = when {
            key == phrase.text -> 0
            key.startsWith(phrase.text) -> 1
            "_" + phrase.text in key -> 2
            else -> continue
        }
        return Typed(phrase.start, rank - 3 * i)
    }
    return null
}

/** Тег уже написан словами, в любом падеже: номер последнего из них; null — нет. */
private fun writtenAt(words: List<String>, tag: String): Int? {
    var last = -1
    for (part in fold(tag).split('_')) {
        if (part.isEmpty()) continue
        val at = words.indexOfLast { sameWord(it, part) }
        if (at < 0) return null
        last = maxOf(last, at)
    }
    return last.takeIf { it >= 0 }
}

/** Одно слово в разных падежах: «украине» и «украина», «путина» и «путин». */
internal fun sameWord(a: String, b: String): Boolean {
    if (a == b) return true
    val common = a.commonPrefixWith(b).length
    return common >= 3 && ENDING.matches(a.substring(common)) && ENDING.matches(b.substring(common))
}

private fun fold(text: String) = text.lowercase().replace('ё', 'е')

private val WORD = Regex("""[\p{L}\p{N}]+""")
/** Буквы падежных окончаний: -а, -ов, -ями, -ого… */
private val ENDING = Regex("""[аеиоуыэюяйьмхвг]{0,3}""")
