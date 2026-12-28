package app.ezberle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class LibraryRepositoryTest {

    private fun item(uri: String, createdAt: Long, title: String = uri, dur: Long = 60L, pos: Long = 0L) =
        LibraryItem(uri, title, "$uri.mp3", uri, "audio/mpeg", dur, 1024L, 3, createdAt, pos)

    @Test
    fun savedLibraryReadsBackUnchanged() {
        val list = listOf(
            item("content://1", 2L, title = "Yâsîn \"Sûresi\" – سورة يس", pos = 754_000L),
            item("content://2", 1L)
        )
        assertEquals(list, LibraryRepository.parseItems(LibraryRepository.serializeItems(list)))
        assertEquals(emptyList<LibraryItem>(), LibraryRepository.parseItems("bozuk"))
    }

    @Test
    fun scanDropsMissingFilesAndAddsFoundOnes() {
        val a = item("a", 1L)
        val gone = item("gone", 2L)
        val found = item("found", 3L)
        assertEquals(
            listOf(found, a),
            LibraryRepository.mergeScan(before = listOf(a, gone), scanned = listOf(a, found), now = listOf(a, gone))
        )
    }

    @Test
    fun changesMadeDuringTheScanWin() {
        val a = item("a", 1L, dur = 0L)
        val deleted = item("deleted", 2L)
        val renamed = a.copy(title = "Yeni ad", lastPositionMs = 9_000L)
        val justCreated = item("new", 5L)
        assertEquals(
            listOf(justCreated, renamed.copy(durationSec = 60L)),
            LibraryRepository.mergeScan(
                before = listOf(a, deleted),
                scanned = listOf(a.copy(durationSec = 60L), deleted),
                now = listOf(justCreated, renamed)
            )
        )
    }

    @Test
    fun olderLibraryEntriesWithoutATitleUseTheFileName() {
        val parsed = LibraryRepository.parseItems("""[{"uriString":"content://1","displayName":"Ders-Bir-5x.mp3"}]""")
        assertEquals("Ders Bir", parsed.single().title)
    }

    @Test
    fun aSecondImportRecognisesTheSameRecording() = with(LibraryImporter) {
        val old = item("content://old/1", 7L, title = "Ders")
        assertEquals(true, old.copy(uriString = "content://new/9", title = "Yeni ad").isSameRecording(old))
        assertEquals(false, old.copy(repeats = 9).isSameRecording(old))
        assertEquals(false, old.copy(createdAtMs = 0L).isSameRecording(old.copy(createdAtMs = 0L)))
    }

    @Test
    fun importMediaResolutionValidatesMimeAndExtension() {
        assertEquals(
            LibraryImporter.ResolvedMedia("audio/mpeg", "mp3"),
            LibraryImporter.resolveMediaType("Ders 1.02", "audio/mpeg", null)
        )
        assertEquals(
            LibraryImporter.ResolvedMedia("audio/mp4", "m4a"),
            LibraryImporter.resolveMediaType("Dr. Ali", "audio/mp4; codecs=mp4a", null)
        )
        assertEquals(
            LibraryImporter.ResolvedMedia("video/mp4", "mp4"),
            LibraryImporter.resolveMediaType("clip.mp4", null, null)
        )
        assertEquals(
            LibraryImporter.ResolvedMedia("audio/mp4", "m4a"),
            LibraryImporter.resolveMediaType("voice.m4a", "application/octet-stream", null)
        )
        assertEquals(
            LibraryImporter.ResolvedMedia("audio/webm", "webm"),
            LibraryImporter.resolveMediaType("clip.webm", null, "audio/webm")
        )
        // Untrusted EXTRA_LIBRARY MIME cannot smuggle non-media files or arbitrary extensions
        assertNull(
            LibraryImporter.resolveMediaType("update.apk", "application/vnd.android.package-archive", "audio/mpeg")
        )
        assertNull(
            LibraryImporter.resolveMediaType("page.html", "text/html", "video/mp4")
        )
        assertEquals(
            LibraryImporter.ResolvedMedia("audio/mpeg", "mp3"),
            LibraryImporter.resolveMediaType("update.apk", "audio/mpeg", "audio/mpeg")
        )
        assertEquals(
            LibraryImporter.ResolvedMedia("audio/mpeg", "mp3"),
            LibraryImporter.resolveMediaType("a.b/c", "audio/mpeg", null)
        )
        // Wildcard and malformed MIMEs are never persisted verbatim
        assertEquals(
            LibraryImporter.ResolvedMedia("audio/mpeg", "mp3"),
            LibraryImporter.resolveMediaType("recording", "audio/*", null)
        )
        assertEquals(
            LibraryImporter.ResolvedMedia("video/mp4", "mp4"),
            LibraryImporter.resolveMediaType("clip", "video/*", null)
        )
        assertEquals(
            LibraryImporter.ResolvedMedia("audio/mp4", "m4a"),
            LibraryImporter.resolveMediaType("voice.m4a", "audio/*", null)
        )
        assertNull(LibraryImporter.resolveMediaType("clip", "audio/", null))
        assertNull(LibraryImporter.resolveMediaType("clip", "audio/foo\r\nbar", null))
        assertNull(LibraryImporter.resolveMediaType("clip", null, "audio/bad space"))
        assertNull(LibraryImporter.resolveMediaType("clip", null, "audio/*"))
    }

    @Test
    fun importMediaResolutionWorksUnderTurkishLocale() {
        val prev = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"))
            assertEquals(
                LibraryImporter.ResolvedMedia("video/mp4", "mp4"),
                LibraryImporter.resolveMediaType("CLIP.MP4", "VIDEO/MP4", null)
            )
        } finally {
            Locale.setDefault(prev)
        }
    }
}
