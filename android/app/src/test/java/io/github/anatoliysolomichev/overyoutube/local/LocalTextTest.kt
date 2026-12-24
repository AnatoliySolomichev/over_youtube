package io.github.anatoliysolomichev.overyoutube.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** То, что без сервера делает телефон, — так же, как сервер (tests/test_hub.py). */
class LocalTextTest {
    @Test
    fun normalizeLikeServer() {
        assertEquals("нон_фикшн", Tags.normalize("#Нон-Фикшн"))
        assertEquals("нон_фикшн", Tags.normalize("нон фикшн"))
        assertEquals("наука", Tags.normalize("#наука."))
        assertEquals("ложь", Tags.normalize("Ложь\u200B"))
    }

    @Test
    fun extractTags() {
        assertEquals(listOf("история", "русь"), Tags.extract("Лекция #История #русь #История"))
        assertEquals(listOf("а", "б"), Tags.extract("#а#б"))
        assertEquals(emptyList<String>(), Tags.extract("язык C# и пункт #1"))
        assertEquals(listOf("2024"), Tags.extract("год #2024"))
    }

    @Test
    fun replaceTagLikeServer() {
        val text = "Маск лжёт.\n#антисоветизм #Лож #сталин, а #ложь не трогаем"
        assertEquals("Маск лжёт.\n#антисоветизм #ложь #сталин, а #ложь не трогаем", Tags.replaceTag(text, "лож", "ложь"))
        assertEquals("текст #b", Tags.replaceTag("текст #a #b\n#a", "a", null))
        assertEquals("без тегов", Tags.replaceTag("без тегов", "a", null))
    }

    @Test
    fun stripTagsKeepsParagraphs() {
        assertEquals("Первое\n\nвторое", Tags.stripTags("Первое  #a\n\n\n\nвторое #b", keepLines = true))
        assertEquals("Первое второе", Tags.stripTags("Первое #a\nвторое"))
    }

    @Test
    fun similarTags() {
        val pairs = Tags.similarPairs(listOf("конспирология", "конспирология_теория_заговора", "наука", "антисоветизм", "антисоветчик"))
        assertTrue("конспирология" to "конспирология_теория_заговора" in pairs)
        assertTrue("антисоветизм" to "антисоветчик" in pairs)
        assertFalse(pairs.any { it.first == "наука" || it.second == "наука" })
        assertEquals(1.0, Tags.ratio("abc", "abc"), 0.0)
    }

    @Test
    fun videoLinks() {
        assertEquals("7jR3QgUGPcQ", Links.videoId("https://youtu.be/7jR3QgUGPcQ?si=abc"))
        assertEquals("7jR3QgUGPcQ", Links.videoId("https://www.youtube.com/watch?v=7jR3QgUGPcQ&t=40s"))
        assertEquals("7jR3QgUGPcQ", Links.videoId("https://youtube.com/shorts/7jR3QgUGPcQ"))
        assertNull(Links.videoId("https://example.com/watch?v=7jR3QgUGPcQ"))
        assertEquals("7jR3QgUGPcQ", Links.findVideoId("youtube.com/watch?v=7jR3QgUGPcQ"))
        assertNull(Links.findVideoId("просто слова"))
        assertEquals("Хорошо, см. https://example.com #a",
            Links.stripVideoLinks("https://youtu.be/7jR3QgUGPcQ\nХорошо, см. https://example.com #a"))
        assertEquals("UCaaaaaaaaaaaaaaaaaaaaaa", Links.channelId("https://www.youtube.com/channel/UCaaaaaaaaaaaaaaaaaaaaaa"))
    }

    @Test
    fun channelLinks() {
        val channel = "https://www.youtube.com/@SomeChannel"
        for (text in listOf(
            channel, "$channel/", "$channel/videos", "$channel?si=AbC_d-1", " $channel\n", "Смотри: $channel.",
            "https://youtube.com/@SomeChannel?si=AbC", "https://m.youtube.com/@SomeChannel/shorts",
            "youtube.com/@SomeChannel", "www.youtube.com/@SomeChannel", "@SomeChannel",
        )) assertEquals(text, channel, Links.findChannel(text))

        val id = "UCaaaaaaa-aaaaa_aaaaaaaa"
        for (text in listOf(id, "https://www.youtube.com/channel/$id", "https://youtube.com/channel/$id/videos?view=0")) {
            assertEquals(text, "https://www.youtube.com/channel/$id", Links.findChannel(text))
            assertEquals(text, id, Links.channelId(Links.findChannel(text)!!))
        }
        assertEquals("https://www.youtube.com/c/Name", Links.findChannel("https://www.youtube.com/c/Name/about"))
        assertEquals("https://www.youtube.com/user/name", Links.findChannel("https://www.youtube.com/user/name"))
        assertEquals("https://www.youtube.com/@%D0%98%D0%BC%D1%8F", Links.findChannel("https://www.youtube.com/@%D0%98%D0%BC%D1%8F?si=1"))

        for (text in listOf(
            "", "@", "@a", "Канал", "Некий канал", "почта a@example.com", "https://youtu.be/7jR3QgUGPcQ?si=abc",
            "https://www.youtube.com/watch?v=7jR3QgUGPcQ&ab_channel=Name", "https://www.youtube.com/shorts/7jR3QgUGPcQ",
            "https://www.youtube.com", "https://www.youtube.com/channel/", "https://www.youtube.com/channel/UCкороткий",
            "https://www.youtube.com/feed/subscriptions", "https://example.com/@SomeChannel",
        )) assertNull(text, Links.findChannel(text))
    }

    @Test
    fun newChannelShowsLastWeek() {
        val day = 86_400.0
        val moved = 100 * day
        // Переехал с сервера: всё, что вышло до переезда, уже решено там.
        assertEquals(moved, LocalHub.newSince(subscribedAt = 10 * day, cutoff = moved), 0.0)
        // Подписался уже на телефоне, хоть через час после переезда, — неделя до подписки.
        assertEquals(moved + 3600 - 7 * day, LocalHub.newSince(moved + 3600, moved), 0.0)
        // Сервера не было вовсе.
        assertEquals(93 * day, LocalHub.newSince(100 * day, cutoff = 0.0), 0.0)
    }

    @Test
    fun parseRss() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
              <title>Канал &amp; Ко</title>
              <entry>
                <yt:videoId>VIDEO000001</yt:videoId>
                <yt:channelId>UCaaaaaaaaaaaaaaaaaaaaaa</yt:channelId>
                <title>Ролик «один»</title>
                <link rel="alternate" href="https://www.youtube.com/watch?v=VIDEO000001"/>
                <author><name>Автор</name></author>
                <published>2026-12-20T10:00:00+00:00</published>
              </entry>
              <entry>
                <yt:videoId>VIDEO000002</yt:videoId>
                <yt:channelId>UCaaaaaaaaaaaaaaaaaaaaaa</yt:channelId>
                <title>Короткий</title>
                <link rel="alternate" href="https://www.youtube.com/shorts/VIDEO000002"/>
                <published>2026-12-20T11:00:00+00:00</published>
              </entry>
            </feed>""".trimIndent()
        val feed = Rss.parse(xml.byteInputStream())
        assertEquals("Канал & Ко", feed.title)
        assertEquals(listOf("VIDEO000001", "VIDEO000002"), feed.entries.map { it.videoId })
        assertEquals("Автор", feed.entries[0].channelTitle)
        assertEquals("Канал & Ко", feed.entries[1].channelTitle)
        assertFalse(feed.entries[0].isShort)
        assertTrue(feed.entries[1].isShort)
        assertEquals(1_797_760_800.0, feed.entries[0].publishedAt, 0.0)   // 2026-12-20 10:00 UTC
    }

    @Test
    fun refreshScheduleIsRarerThanServer() {
        val now = 1_800_000_000.0
        val day = 86_400.0
        fun due(checkedAgo: Double, newestAgo: Double?, fails: Int = 0) =
            LocalRefresher.isDue(LocalHub.Due("UC", now - checkedAgo, fails, newestAgo?.let { now - it }), now)
        assertTrue(LocalRefresher.isDue(LocalHub.Due("UC", null, 0, null), now))   // ни разу не проверен
        assertFalse(due(20 * 60.0, 1 * day))            // живой: раз в 30 минут
        assertTrue(due(31 * 60.0, 1 * day))
        assertFalse(due(90 * 60.0, 20 * day))           // за месяц: раз в 2 часа
        assertTrue(due(121 * 60.0, 20 * day))
        assertFalse(due(20 * 3600.0, 400 * day))         // заброшенный: раз в сутки
        assertTrue(due(25 * 3600.0, null))
        assertFalse(due(31 * 60.0, 1 * day, fails = 2))  // после ошибок — реже
        // Ни разу не удалось проверить — не заброшенный: ждём час, а не двое суток.
        fun never(checkedAgo: Double, fails: Int) =
            LocalRefresher.isDue(LocalHub.Due("UC", now - checkedAgo, fails, null, everOk = false), now)
        assertFalse(never(50 * 60.0, fails = 1))
        assertTrue(never(61 * 60.0, fails = 1))
        assertFalse(never(3 * 3600.0, fails = 3))
        assertTrue(never(9 * 3600.0, fails = 9))
    }
}
