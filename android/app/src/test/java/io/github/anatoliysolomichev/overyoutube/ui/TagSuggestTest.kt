package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.github.anatoliysolomichev.overyoutube.data.TagInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Подсказки тегов в «В архив». Палка в тексте — курсор. */
class TagSuggestTest {
    private val known = listOf(
        TagInfo("история", 5), TagInfo("наука", 2), TagInfo("ссср", 1), TagInfo("конституция", 0),
        TagInfo("конспирология", 0), TagInfo("геноцид", 0),
    )

    private fun at(text: String): TextFieldValue {
        val cursor = text.indexOf('|')
        check(cursor >= 0) { "нет курсора: $text" }
        return TextFieldValue(text.removeRange(cursor, cursor + 1), TextRange(cursor))
    }

    private fun shown(value: TextFieldValue) =
        value.text.replaceRange(value.selection.end, value.selection.end, "|")

    /** Подошедшие к написанному — те, что стоят первыми и выделены. */
    private fun fitting(text: String, tags: List<TagInfo>) =
        tagHints(at(text), tags).filter { it.fits }.map { it.tag }

    private fun tags(vararg names: String) = names.map { TagInfo(it, 1) }

    @Test
    fun typingTagBeforeTheCursor() {
        assertEquals("кон", typingTag(at("Хорошая лекция #Кон|")))
        assertEquals("", typingTag(at("текст #|")))
        assertEquals("кон", typingTag(at("лекция #кон| и дальше")))
        assertNull(typingTag(at("#наука и дальше|")))
        assertNull(typingTag(at("язык C#|")))
        assertNull(typingTag(at("без тегов|")))
    }

    @Test
    fun afterTheHashOnlyMatching() {
        assertEquals(listOf("конституция", "конспирология"), tagHints(at("лекция #кон|"), known).map { it.tag })
        // По середине слова — после совпадающих по началу.
        assertEquals(listOf("геноцид"), tagHints(at("#ноц|"), known).map { it.tag })
        assertEquals(known.take(3).map { it.tag }, tagHints(at("#|"), known, limit = 3).map { it.tag })
    }

    @Test
    fun nothingTypedShowsFrequent() {
        // Самые частые, кроме уже стоящих.
        assertEquals(listOf("наука", "ссср"), tagHints(at("#история |"), known).map { it.tag })
        assertTrue(tagHints(at("|"), known).none { it.fits })
    }

    @Test
    fun wordWithoutHashFindsTheTag() {
        // Подходящие — первыми, частые остаются следом.
        assertEquals(
            listOf("конституция", "конспирология", "история", "наука", "ссср"),
            tagHints(at("Хорошая лекция Кон|"), known).map { it.tag },
        )
        // Точное совпадение — раньше более длинных, начало — раньше части.
        val many = tags("политика_украины", "украинцы", "украина", "права_украинцев")
        assertEquals(listOf("украинцы", "украина", "политика_украины", "права_украинцев"), fitting("укра|", many))
        assertEquals("украина", fitting("украина|", many).first())
        // Одна буква — предлог или союз, а не тег.
        assertEquals(emptyList<String>(), fitting("фильм о|", tags("общество")))
        // Ё набирают не всегда.
        assertEquals(listOf("чёрное_море"), fitting("черн|", tags("чёрное_море")))
    }

    @Test
    fun severalWordsFindTheTag() {
        val tags = tags("россия", "история_россии", "нон_фикшн")
        assertEquals(listOf("история_россии", "россия"), fitting("Лекция: история росс|", tags))
        assertEquals("Лекция: #история_россии |", shown(insertTag(at("Лекция: история росс|"), "история_россии")))
        assertEquals("Лекция: история #россия |", shown(insertTag(at("Лекция: история росс|"), "россия")))
        // Начали с решётки, а дальше — через пробел.
        assertEquals("Лекция #история_россии |", shown(insertTag(at("Лекция #история росс|"), "история_россии")))
        assertEquals(listOf("нон_фикшн"), fitting("Нон-фик|", tags))
        assertEquals("#нон_фикшн |", shown(insertTag(at("Нон-фик|"), "нон_фикшн")))
        // Через запятую — уже разные слова.
        assertEquals(listOf("россия", "история_россии"), fitting("история, росс|", tags))
        assertEquals("история, #история_россии |", shown(insertTag(at("история, росс|"), "история_россии")))
    }

    @Test
    fun writtenWordFindsTheTagInAnyCase() {
        val tags = tags("наука", "украина", "путин", "капитализм", "история_россии", "рф", "суд")
        assertEquals(listOf("украина"), fitting("Ситуация в украине|", tags))
        // Ближе к концу текста — раньше.
        assertEquals(listOf("капитализм", "путин"), fitting("Критика путина и капитализма. |", tags))
        assertEquals(listOf("история_россии"), fitting("Об истории России |", tags))
        assertEquals(emptyList<String>(), fitting("Об истории |", tags))   // слов тега должно хватать
        assertEquals(listOf("рф"), fitting("законы РФ |", tags))
        assertEquals(emptyList<String>(), fitting("чья-то судьба |", tags))
        // Уже стоит — не предлагается.
        assertEquals(emptyList<String>(), fitting("Ситуация в украине #украина |", tags))
    }

    @Test
    fun sameWordInDifferentCases() {
        for ((a, b) in listOf("украине" to "украина", "путина" to "путин", "россии" to "россия", "суда" to "суд",
            "войны" to "война", "историей" to "история", "жизни" to "жизнь", "евреев" to "евреи")) {
            assertTrue("$a — $b", sameWord(a, b))
        }
        for ((a, b) in listOf("судьба" to "суд", "историк" to "история", "правда" to "право", "войска" to "война",
            "сталинизм" to "сталин", "кино" to "кинотеатр", "мы" to "мир")) {
            assertFalse("$a — $b", sameWord(a, b))
        }
    }

    @Test
    fun typedWordBecomesTheTag() {
        // Ради этого всё: ни «укра #украина», ни решётки руками.
        assertEquals("#украина |", shown(insertTag(at("укра|"), "украина")))
        assertEquals("Ситуация в #украина |", shown(insertTag(at("Ситуация в Укра|"), "украина")))
        assertEquals("лекция #конституция |", shown(insertTag(at("лекция #кон|"), "конституция")))
        assertEquals("- #украина |", shown(insertTag(at("- укра|"), "украина")))
        // Посреди текста — на своём месте, второго пробела не будет.
        assertEquals("про #украина |и дальше", shown(insertTag(at("про укра| и дальше"), "украина")))
        assertEquals("(#украина|) дальше", shown(insertTag(at("(укра|) дальше"), "украина")))
        assertEquals("#украина |\nдальше", shown(insertTag(at("укра|\nдальше"), "украина")))
    }

    @Test
    fun finishedWordStaysAndTheTagGoesToTheEnd() {
        assertEquals("Ситуация в украине #украина |", shown(insertTag(at("Ситуация в украине|"), "украина")))
        assertEquals("про украина #украина |", shown(insertTag(at("про украина |"), "украина")))
        assertEquals("лекция #наука |", shown(insertTag(at("лекция|"), "наука")))
        assertEquals("лекция #наука |", shown(insertTag(at("лекция |"), "наука")))
        assertEquals("лекция\n#наука |", shown(insertTag(at("лекция\n|"), "наука")))
        assertEquals("#ссср |", shown(insertTag(at("|"), "ссср")))
        // Курсор посреди текста — там и остаётся.
        assertEquals("лек|ция про космос #наука ", shown(insertTag(at("лек|ция про космос"), "наука")))
    }
}
