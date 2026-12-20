package io.github.anatoliysolomichev.overyoutube.ui

import io.github.anatoliysolomichev.overyoutube.data.TagInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Подсказки тегов в «В архив». */
class TagSuggestTest {
    private val known = listOf(
        TagInfo("история", 5), TagInfo("наука", 2), TagInfo("конституция", 0),
        TagInfo("конспирология", 0), TagInfo("геноцид", 0), TagInfo("ссср", 1),
    )

    @Test
    fun typingTagAtTheEnd() {
        assertEquals("кон", typingTag("Хорошая лекция #Кон"))
        assertEquals("", typingTag("текст #"))
        assertNull(typingTag("#наука и дальше"))
        assertNull(typingTag("язык C#"))
        assertNull(typingTag("без тегов"))
    }

    @Test
    fun suggestions() {
        assertEquals(listOf("конституция", "конспирология"), suggestTags("лекция #кон", known))
        // По середине слова — после совпадающих по началу.
        assertEquals(listOf("геноцид"), suggestTags("#ноц", known))
        // Ничего не набирается — самые частые, кроме уже стоящих.
        assertEquals(listOf("наука", "ссср"), suggestTags("#история ", known))
        assertEquals(known.take(3).map { it.tag }, suggestTags("#", known, limit = 3))
    }

    @Test
    fun insertingCompletesOrAppends() {
        assertEquals("лекция #конституция ", insertTag("лекция #кон", "конституция").text)
        assertEquals("лекция #наука ", insertTag("лекция", "наука").text)
        assertEquals("лекция #наука ", insertTag("лекция ", "наука").text)
        assertEquals("#ссср ", insertTag("", "ссср").text)
        val value = insertTag("а #и", "история")
        assertEquals(value.text.length, value.selection.start)
    }
}
