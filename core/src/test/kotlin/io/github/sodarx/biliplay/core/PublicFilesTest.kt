package io.github.sodarx.biliplay.core

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class PublicFilesTest {
    private val track = Track(1, "BV1xx411c7mD", "晴天 / Live", "某UP:主", "", 269, page = 2)

    @Test
    fun publicNameIsReadableAndKeepsTheKey() {
        val name = DownloadNames.publicFile(track, "mp3")
        assertEquals("晴天 Live - 某UP 主 [BV1xx411c7mD_p2].mp3", name)
        assertEquals("BV1xx411c7mD" to 2, DownloadNames.keyOf(name))
    }

    @Test
    fun oldPrivateNamesAreStillRecognised() {
        val old = DownloadNames.privateFile(track, UUID.randomUUID(), "m4a")
        assertEquals("BV1xx411c7mD" to 2, DownloadNames.keyOf(old))
        assertTrue(DownloadNames.isAudio(old))
        assertNull(DownloadNames.keyOf("random song.mp3"))
    }

    @Test
    fun id3HeaderHasSyncsafeSize() {
        val tag = Id3Tag.build("晴天", "周", "BV1xx411c7mD_p2")
        assertEquals("ID3", String(tag, 0, 3))
        val size = (tag[6].toInt() shl 21) or (tag[7].toInt() shl 14) or (tag[8].toInt() shl 7) or tag[9].toInt()
        assertEquals(tag.size - 10, size)
    }
}
