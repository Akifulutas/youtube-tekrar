package com.yasemin.kurantekrar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TimeUtilsTest {

    @Test
    fun parseAndFormatClock() {
        assertEquals(0L, TimeUtils.parseClock("00:00"))
        assertEquals(300L, TimeUtils.parseClock("5"))
        assertEquals(330L, TimeUtils.parseClock("05:30"))
        assertEquals(3930L, TimeUtils.parseClock("1:05:30"))
        assertNull(TimeUtils.parseClock("05:75"))
        assertNull(TimeUtils.parseClock("abc"))

        assertEquals("00:00", TimeUtils.formatClock(0))
        assertEquals("31:39", TimeUtils.formatClock(1899))
        assertEquals("2:38:15", TimeUtils.formatClock(9495))
    }

    @Test
    fun formatTotalDurationTurkish() {
        assertEquals("45 sn", TimeUtils.formatTotalDuration(45))
        assertEquals("30 dk · 0,50 saat", TimeUtils.formatTotalDuration(1800))
        assertEquals("1 saat", TimeUtils.formatTotalDuration(3600))
        assertEquals("2 saat 38 dk", TimeUtils.formatTotalDuration(1899L * 5L))
        assertEquals("10 saat", TimeUtils.formatTotalDuration(36000L))
    }

    @Test
    fun extractYoutubeUrlAndSanitizeFilename() {
        assertEquals(
            "https://youtu.be/abc123XYZ",
            TimeUtils.extractYoutubeUrl("Bunu dinle: https://youtu.be/abc123XYZ.")
        )
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            TimeUtils.extractYoutubeUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertNull(TimeUtils.extractYoutubeUrl("merhaba dünya"))

        assertEquals(
            "24Cuz-Ok-Takipli-Hizli-Mukabele-5x.mp3",
            TimeUtils.sanitizeFilename("24.Cüz | Ok Takipli | Hızlı Mukabele", 5, "mp3")
        )
        assertEquals(
            "kuran-3x.mp4",
            TimeUtils.sanitizeFilename("!!!", 3, "mp4")
        )
    }
}
