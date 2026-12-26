package app.ezberle

import org.junit.Assert.assertEquals
import org.junit.Test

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
}
