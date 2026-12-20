package io.github.anatoliysolomichev.overyoutube.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Разметка рекламы: берём только то, в чём уверены. */
class SponsorBlockTest {
    private val body = """
        [{"videoID":"other123456","segments":[{"category":"sponsor","actionType":"skip",
          "segment":[1,50],"UUID":"x","votes":5,"locked":0,"videoDuration":600}]},
         {"videoID":"abcDEF12345","segments":[
          {"category":"sponsor","actionType":"skip","segment":[60.5,95.0],"UUID":"good","votes":3,"locked":0,"videoDuration":600.2},
          {"category":"sponsor","actionType":"skip","segment":[10,40],"UUID":"downvoted","votes":-1,"locked":0,"videoDuration":600},
          {"category":"sponsor","actionType":"skip","segment":[200,230],"UUID":"locked","votes":-3,"locked":1,"videoDuration":600},
          {"category":"selfpromo","actionType":"skip","segment":[300,320],"UUID":"selfpromo","votes":9,"locked":0,"videoDuration":600},
          {"category":"sponsor","actionType":"mute","segment":[400,420],"UUID":"mute","votes":9,"locked":0,"videoDuration":600},
          {"category":"sponsor","actionType":"skip","segment":[500,500.4],"UUID":"tiny","votes":9,"locked":0,"videoDuration":600}
        ]}]
    """.trimIndent()

    @Test
    fun onlyTrustedSponsorSkips() {
        val segments = SponsorBlock.parse("abcDEF12345", body)
        assertEquals(listOf("good", "locked"), segments.map { it.uuid })
        assertEquals(60_500L, segments[0].startMs)
        assertEquals(95_000L, segments[0].endMs)
    }

    @Test
    fun otherVideoOrEmpty() {
        assertTrue(SponsorBlock.parse("nothing1234", body).isEmpty())
        assertTrue(SponsorBlock.parse("abcDEF12345", "[]").isEmpty())
    }

    @Test
    fun markupMustFitTheVideo() {
        val segment = SponsorBlock.parse("abcDEF12345", body).first()
        assertTrue(SponsorBlock.fits(segment, 600_000))
        assertTrue(SponsorBlock.fits(segment, 602_000))       // секунда-другая — не страшно
        assertFalse(SponsorBlock.fits(segment, 540_000))      // перемонтирован — разметка уехала
        assertTrue(SponsorBlock.fits(segment, null))
        val whole = segment.copy(startMs = 0, endMs = 590_000, videoMs = 0)
        assertFalse(SponsorBlock.fits(whole, 600_000))        // «реклама» на весь ролик
    }
}
