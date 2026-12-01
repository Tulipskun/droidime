package com.tulipskun.droidime

import org.junit.Assert.assertEquals
import org.junit.Test

/** Finding the pictures in the byte stream `screenrecord` writes. */
class AnnexBReaderTest {

    private fun unit(vararg bytes: Int) = byteArrayOf(0, 0, 0, 1) + ByteArray(bytes.size) { bytes[it].toByte() }

    /** The start code that lets the reader know the previous unit has ended. */
    private val next = byteArrayOf(0, 0, 0, 1)

    /** Parameter sets, then a key frame: each is named by its own first byte. */
    @Test
    fun every_unit_is_found_and_named() {
        val reader = AnnexBReader()
        val seen = mutableListOf<Int?>()
        val stream = unit(0x67, 0x42, 0x00) + unit(0x68, 0xCE) + unit(0x65, 0x88, 0x84) + next

        reader.feed(stream, stream.size) { seen.add(reader.kindOf(it)) }

        assertEquals(
            listOf(VideoPackets.KIND_SPS, VideoPackets.KIND_PPS, VideoPackets.KIND_KEY),
            seen,
        )
    }

    /**
     * A unit is handed over when the next one begins, so a unit that is still
     * being written is held back — half a picture is not a picture.
     */
    @Test
    fun a_unit_split_across_reads_arrives_once_and_whole() {
        val reader = AnnexBReader()
        val units = mutableListOf<ByteArray>()
        val first = unit(0x67, 0x42, 0x00)
        val second = unit(0x65, 1, 2, 3, 4)

        reader.feed(first, first.size) { units.add(it) }
        assertEquals("nothing is complete yet", 0, units.size)

        val head = second.copyOfRange(0, 4)
        reader.feed(head, head.size) { units.add(it) }
        assertEquals("the first unit is whole once the second begins", 1, units.size)

        val rest = second.copyOfRange(4, second.size)
        reader.feed(rest, rest.size) { units.add(it) }
        assertEquals("the key frame is still open", 1, units.size)

        reader.feed(next, next.size) { units.add(it) }
        assertEquals(2, units.size)
        assertEquals(VideoPackets.KIND_SPS, reader.kindOf(units[0]))
        assertEquals(VideoPackets.KIND_KEY, reader.kindOf(units[1]))
    }

    /** Noise before the first start code is not a unit. */
    @Test
    fun leading_noise_is_ignored() {
        val reader = AnnexBReader()
        val units = mutableListOf<ByteArray>()
        val noise = ByteArray(2000) { 0x55 }
        reader.feed(noise, noise.size) { units.add(it) }
        assertEquals(0, units.size)

        val stream = unit(0x41, 9) + next
        reader.feed(stream, stream.size) { units.add(it) }
        assertEquals(1, units.size)
        assertEquals(VideoPackets.KIND_DELTA, reader.kindOf(units.last()))
    }

    /** An access-unit delimiter carries nothing; a decoder must not be handed it. */
    @Test
    fun a_delimiter_is_not_a_picture() {
        val reader = AnnexBReader()
        assertEquals(null, reader.kindOf(byteArrayOf(0x09)))
        assertEquals(null, reader.kindOf(byteArrayOf(0x06, 1, 2)))
        assertEquals(VideoPackets.KIND_DELTA, reader.kindOf(byteArrayOf(0x41)))
    }
}
