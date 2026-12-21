package io.github.anatoliysolomichev.overyoutube.ui

import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Заглавная буква заметки, время «где / сколько», отметки архива. */
class NoteAndTimeTest {
    @Test
    fun firstLetterBecomesCapital() {
        assertEquals("Хорошая лекция #наука", capitalizeFirst("хорошая лекция #наука"))
        assertEquals("\n  Хорошая", capitalizeFirst("\n  хорошая"))
        assertEquals("#тег и текст", capitalizeFirst("#тег и текст"))   // тег — не буква
        assertEquals("Уже", capitalizeFirst("Уже"))
        assertEquals("", capitalizeFirst(""))
        assertEquals("2026 год", capitalizeFirst("2026 год"))
    }

    @Test
    fun positionAndDuration() {
        assertEquals("12:34 / 25:00", clockPair(754.0, 1500.0))
        assertEquals("0:12:34 / 1:02:05", clockPair(754.0, 3725.0))
        assertEquals("1:02:05", clock(3725.0))
        assertEquals("0:01:15", clock(75.0, withHours = true))
    }

    @Test
    fun archiveMarks() {
        val item = FeedItem("VIDEO000001")
        assertNull(archiveLabel(item))
        assertFalse(item.inArchive)
        assertEquals("ждёт ПК", archiveLabel(item.copy(archive = "pending")))
        assertTrue(item.copy(archive = "done").inArchive)
        // Не скачался — снова «В архив», а не правка заметки.
        assertFalse(item.copy(archive = "failed").inArchive)
        assertTrue(item.copy(state = "archived").inArchive)
    }
}
