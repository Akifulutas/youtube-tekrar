package app.ezberle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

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
    fun maskClockKeepsColon() {
        fun typed(keys: String) = keys.fold("") { acc, c -> TimeUtils.maskClock(acc + c, acc.length + 1).first }
        assertEquals("00:05", typed("5"))
        assertEquals("05:30", typed("530"))
        assertEquals("05:30", typed("0530"))
        assertEquals("05:30", typed("05:30"))
        assertEquals("1:05:30", typed("10530"))
        assertEquals("12:34:56", typed("1234567"))
        // Backspace at the end, then a deleted colon, then everything deleted
        assertEquals("00:53" to 5, TimeUtils.maskClock("05:3", 4))
        assertEquals("05:30" to 3, TimeUtils.maskClock("0530", 2))
        assertEquals("00:00" to 5, TimeUtils.maskClock("", 0))
    }

    @Test
    fun parseClockLenientCarriesOverflow() {
        assertEquals(150L, TimeUtils.parseClockLenient("01:90"))
        assertEquals(330L, TimeUtils.parseClockLenient("05:30"))
        assertEquals(7530L, TimeUtils.parseClockLenient("1:65:30"))
        assertNull(TimeUtils.parseClockLenient(""))
        assertNull(TimeUtils.parseClockLenient("a:b"))
    }

    private val tr = TimeUtils.Labels("%1\$d sn", "%1\$d dk", "%1\$s saat", Locale.forLanguageTag("tr"))
    private val en = TimeUtils.Labels("%1\$d sec", "%1\$d min", "%1\$s hr", Locale.ENGLISH)

    @Test
    fun formatTotalDurationInBothLanguages() {
        assertNull(TimeUtils.formatTotalDuration(0, tr))
        assertEquals("45 sn", TimeUtils.formatTotalDuration(45, tr))
        assertEquals("1 dk", TimeUtils.formatTotalDuration(60, tr))
        assertEquals("59 dk", TimeUtils.formatTotalDuration(3599, tr))
        assertEquals("1 saat", TimeUtils.formatTotalDuration(3600, tr))
        assertEquals("1,25 saat", TimeUtils.formatTotalDuration(4500, tr))
        assertEquals("1,5 saat", TimeUtils.formatTotalDuration(5400, tr))
        assertEquals("2,64 saat", TimeUtils.formatTotalDuration(1899L * 5L, tr))
        assertEquals("10 saat", TimeUtils.formatTotalDuration(36000L, tr))

        assertEquals("45 sec", TimeUtils.formatTotalDuration(45, en))
        assertEquals("30 min", TimeUtils.formatTotalDuration(1800, en))
        assertEquals("1.25 hr", TimeUtils.formatTotalDuration(4500, en))
    }

    @Test
    fun formatSizeUsesTheLanguageSeparator() {
        assertEquals("1 KB", TimeUtils.formatSize(10, tr.locale))
        assertEquals("1,5 MB", TimeUtils.formatSize(1_572_864, tr.locale))
        assertEquals("1.5 MB", TimeUtils.formatSize(1_572_864, en.locale))
        assertEquals("2.25 GB", TimeUtils.formatSize(2_415_919_104, en.locale))
    }

    @Test
    fun filenamesKeepEveryScript() {
        assertEquals("سورة-يس-3x.mp3", TimeUtils.sanitizeFilename("سورة يس", 3, "mp3"))
        assertEquals("日本語-レッスン.mp3", TimeUtils.sanitizeFilename("日本語 レッスン!", 1, "mp3"))
        assertEquals("한국어.mp3", TimeUtils.sanitizeFilename("한국어", 1, "mp3"))
        assertEquals("Lecon-dete.mp3", TimeUtils.sanitizeFilename("Leçon d’été 🎧", 1, "mp3"))
        assertEquals("etc-passwd.mp3", TimeUtils.sanitizeFilename("../../etc-passwd", 1, "mp3"))
        assertEquals("Ders.mp3", TimeUtils.sanitizeFilename("Ders", 1, "../MP3"))
        assertEquals("Ders.mp3", TimeUtils.sanitizeFilename("Ders", 1, "///"))
        val prev = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"))
            assertEquals("Ders.avi", TimeUtils.sanitizeFilename("Ders", 1, "AVI"))
        } finally {
            Locale.setDefault(prev)
        }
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
        assertEquals(
            "https://youtu.be/abc123XYZ",
            TimeUtils.extractYoutubeUrl("youtu.be/abc123XYZ")
        )
        assertNull(TimeUtils.extractYoutubeUrl("merhaba dünya"))

        assertEquals(
            "24Cuz-Ok-Takipli-Hizli-Mukabele-5x.mp3",
            TimeUtils.sanitizeFilename("24.Cüz | Ok Takipli | Hızlı Mukabele", 5, "mp3")
        )
        assertEquals(
            "ezberle-3x.mp4",
            TimeUtils.sanitizeFilename("!!!", 3, "mp4")
        )

        assertEquals(0L to 1899L, TimeUtils.clampRange(-10L, 9999L, 1899L))
        assertEquals(1898L to 1899L, TimeUtils.clampRange(5000L, 9999L, 1899L))
        assertEquals(300L to 301L, TimeUtils.clampRange(300L, 120L, 1899L))
    }

    @Test
    fun libraryMetadataHelpers() {
        assertEquals("24Cuz Hizli Mukabele", LibraryRepository.cleanTitleFromFilename("24Cuz-Hizli-Mukabele-5x.mp3"))
        assertEquals(5, LibraryRepository.extractRepeatsFromFilename("24Cuz-Hizli-Mukabele-5x.mp3"))
        assertEquals(1, LibraryRepository.extractRepeatsFromFilename("Yasin-Suresi.mp4"))

        val mp3 = LibraryItem("1", "Yasin", "yasin.mp3", "content://1", "audio/mpeg", 120L, 1024L, 2, 1L)
        val mp4 = LibraryItem("2", "Mulk", "mulk.mp4", "content://2", "video/mp4", 180L, 2048L, 3, 2L)
        assertEquals(false, mp3.isVideo)
        assertEquals(true, mp4.isVideo)
    }
}
