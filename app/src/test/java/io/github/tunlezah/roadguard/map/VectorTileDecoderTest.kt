package io.github.tunlezah.roadguard.map

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Hostile lengths in a vector tile.
 *
 * Tiles are read out of an archive that came from the network, so every length in them is
 * untrusted. The well-formed cases are covered in [PmtilesReaderTest]; these are the ones that used
 * to slip past the bounds check. Each test has a timeout because the failure being guarded against
 * was not a crash but a cursor walking backwards for ever.
 */
class VectorTileDecoderTest {

    @Test(timeout = 5_000)
    fun `a length that overflows the bounds sum is rejected, not looped on`() {
        // Field 3 (layer), wire type 2, then a nine-byte length of Long.MAX_VALUE - 9, leaving the
        // cursor at 10. The old check added the two, the sum wrapped negative and passed, and
        // toInt() of the length is -10: the cursor stepped back to the tag and read it again, for
        // ever.
        val tile = ByteArrayOutputStream().apply {
            write(0x1A)
            varint(this, Long.MAX_VALUE - 9)
            write(ByteArray(16))
        }.toByteArray()

        assertThrows(IOException::class.java) { VectorTileDecoder.places(tile, 12, 0, 0) }
    }

    @Test(timeout = 5_000)
    fun `a length beyond Int range is rejected`() {
        val tile = ByteArrayOutputStream().apply {
            write(0x1A)
            varint(this, Int.MAX_VALUE.toLong() + 1)
        }.toByteArray()

        assertThrows(IOException::class.java) { VectorTileDecoder.places(tile, 12, 0, 0) }
    }

    @Test(timeout = 5_000)
    fun `a varint long enough to read as negative is rejected`() {
        // Ten bytes setting the top bit: the varint decodes to a negative Long.
        val tile = ByteArrayOutputStream().apply {
            write(0x1A)
            write(byteArrayOf(-1, -1, -1, -1, -1, -1, -1, -1, -1, 0x01))
        }.toByteArray()

        assertThrows(IOException::class.java) { VectorTileDecoder.places(tile, 12, 0, 0) }
    }

    @Test
    fun `a length that exactly fills the tile is still accepted`() {
        // An unknown length-delimited field (15) whose payload runs to the last byte: the boundary
        // must stay inclusive, or a perfectly good tile would be refused.
        val tile = ByteArrayOutputStream().apply {
            write((15 shl 3) or 2)
            varint(this, 4)
            write(byteArrayOf(1, 2, 3, 4))
        }.toByteArray()

        assertThat(VectorTileDecoder.places(tile, 12, 0, 0)).isEmpty()
    }

    @Test
    fun `a length one past the end is rejected`() {
        val tile = ByteArrayOutputStream().apply {
            write((15 shl 3) or 2)
            varint(this, 5)
            write(byteArrayOf(1, 2, 3, 4))
        }.toByteArray()

        assertThrows(IOException::class.java) { VectorTileDecoder.places(tile, 12, 0, 0) }
    }

    private fun varint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            val bits = (v and 0x7F).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(bits)
                return
            }
            out.write(bits or 0x80)
        }
    }
}
