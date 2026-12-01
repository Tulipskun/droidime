package com.tulipskun.droidime

import java.io.ByteArrayOutputStream

/**
 * The frame kinds a viewer is told apart, and the framing that carries them.
 *
 * Shared by both capture paths so a viewer sees one stream whichever is running:
 * `[kind][length: 4 bytes big-endian][payload]`.
 */
object VideoPackets {
    const val KIND_SPS = 1
    const val KIND_PPS = 2
    const val KIND_KEY = 3
    const val KIND_DELTA = 4

    /** The encoded picture's size, as two big-endian ints, so a decoder can be built. */
    const val KIND_META = 5

    fun frame(kind: Int, payload: ByteArray): ByteArray =
        ByteArray(5 + payload.size).also {
            it[0] = kind.toByte()
            it[1] = (payload.size ushr 24).toByte()
            it[2] = (payload.size ushr 16).toByte()
            it[3] = (payload.size ushr 8).toByte()
            it[4] = payload.size.toByte()
            System.arraycopy(payload, 0, it, 5, payload.size)
        }

    fun size(width: Int, height: Int): ByteArray = ByteArray(8).also {
        putInt(it, 0, width)
        putInt(it, 4, height)
    }

    private fun putInt(bytes: ByteArray, at: Int, value: Int) {
        bytes[at] = (value ushr 24).toByte()
        bytes[at + 1] = (value ushr 16).toByte()
        bytes[at + 2] = (value ushr 8).toByte()
        bytes[at + 3] = value.toByte()
    }
}

/**
 * Finds the pictures in an H.264 byte stream.
 *
 * `screenrecord` writes Annex-B: NAL units separated by `00 00 01` or
 * `00 00 00 01`, with nothing saying how long any of them is. The NAL's own first
 * byte says what it is — 7 SPS, 8 PPS, 5 a key frame, anything else a delta — so a
 * reader can name what it passes on without understanding the bitstream. A unit
 * still being written is kept back until its end arrives, because a picture cut
 * in half is not a picture.
 */
class AnnexBReader {
    private var pending = ByteArray(0)

    /** Feeds bytes in; every complete NAL unit is handed to [onNal]. */
    fun feed(chunk: ByteArray, length: Int, onNal: (ByteArray) -> Unit) {
        if (length <= 0) return
        val joined = ByteArray(pending.size + length)
        System.arraycopy(pending, 0, joined, 0, pending.size)
        System.arraycopy(chunk, 0, joined, pending.size, length)

        var searchFrom = 0
        var lastStart = -1
        var lastStartCodeLength = 0
        while (true) {
            val start = startCode(joined, searchFrom)
            if (start < 0) break
            if (lastStart >= 0) {
                val unit = joined.copyOfRange(lastStart + lastStartCodeLength, start)
                if (unit.isNotEmpty()) onNal(unit)
            }
            lastStart = start
            lastStartCodeLength = if (start + 3 < joined.size && joined[start + 2].toInt() == 0) 4 else 3
            searchFrom = start + lastStartCodeLength
        }

        pending = if (lastStart >= 0) {
            joined.copyOfRange(lastStart, joined.size)
        } else {
            // Nothing recognisable yet: keep only a tail that could still grow a
            // start code, so a stream of noise cannot fill memory.
            if (joined.size > MAX_TAIL) joined.copyOfRange(joined.size - MAX_TAIL, joined.size) else joined
        }
    }

    /** The picture kind a NAL unit carries, or null when it is not a picture at all. */
    fun kindOf(nal: ByteArray): Int? {
        if (nal.isEmpty()) return null
        return when (nal[0].toInt() and 0x1F) {
            7 -> VideoPackets.KIND_SPS
            8 -> VideoPackets.KIND_PPS
            5 -> VideoPackets.KIND_KEY
            1 -> VideoPackets.KIND_DELTA
            // AUD and filler carry nothing a decoder needs; SEI describes the
            // encoder's settings and would be sent as if it were a picture.
            9, 12, 6 -> null
            else -> VideoPackets.KIND_DELTA
        }
    }

    private fun startCode(bytes: ByteArray, from: Int): Int {
        var index = from
        while (index + 2 < bytes.size) {
            if (bytes[index].toInt() == 0 && bytes[index + 1].toInt() == 0 && bytes[index + 2].toInt() == 1) {
                return index
            }
            index++
        }
        return -1
    }

    private companion object {
        /** Two frames of a phone screen; enough to bridge any read gap. */
        const val MAX_TAIL = 1 shl 20
    }
}

/** Keeps the bytes of a NAL unit in one place while it is being read. */
internal fun ByteArrayOutputStream.takeAll(): ByteArray = toByteArray()
