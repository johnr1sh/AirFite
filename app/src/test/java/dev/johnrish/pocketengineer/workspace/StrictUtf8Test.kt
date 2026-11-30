package dev.johnrish.pocketengineer.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class StrictUtf8Test {
    @Test
    fun decodesAsciiAndMultibyteTextWithoutChangingContent() {
        val source = "AirFite — kumusta, 世界 🌊"
        assertEquals(source, StrictUtf8.decode(source.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun decodesAnEmptyFile() {
        assertEquals("", StrictUtf8.decode(byteArrayOf()))
    }

    @Test
    fun rejectsMalformedContinuationBytes() {
        assertThrows(IllegalArgumentException::class.java) {
            StrictUtf8.decode(byteArrayOf(0xC3.toByte(), 0x28))
        }
    }

    @Test
    fun rejectsOverlongEncodingsAndEncodedSurrogates() {
        assertThrows(IllegalArgumentException::class.java) {
            StrictUtf8.decode(byteArrayOf(0xC0.toByte(), 0xAF.toByte()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            StrictUtf8.decode(byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()))
        }
    }

    @Test
    fun rejectsIncompleteMultibyteSequencesAtEndOfFile() {
        assertThrows(IllegalArgumentException::class.java) {
            StrictUtf8.decode(byteArrayOf(0xE2.toByte(), 0x82.toByte()))
        }
    }
}
