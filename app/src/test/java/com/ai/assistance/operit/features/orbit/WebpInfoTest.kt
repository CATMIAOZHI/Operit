package com.ai.assistance.operit.features.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebpInfoTest {
    private fun chunk(type: String, payload: ByteArray): ByteArray {
        val size = payload.size
        val head = type.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(size.toByte(), (size shr 8).toByte(), (size shr 16).toByte(), (size shr 24).toByte())
        return head + payload + if (size % 2 == 1) byteArrayOf(0) else ByteArray(0)
    }

    private fun u24(value: Int) = byteArrayOf(value.toByte(), (value shr 8).toByte(), (value shr 16).toByte())

    private fun riff(vararg chunks: ByteArray): ByteArray {
        val body = "WEBP".toByteArray(Charsets.US_ASCII) + chunks.fold(ByteArray(0)) { all, c -> all + c }
        val size = body.size
        return "RIFF".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(size.toByte(), (size shr 8).toByte(), (size shr 16).toByte(), (size shr 24).toByte()) + body
    }

    /** An ANMF header: x, y, width-1, height-1, duration, flags; then (here) an odd-sized frame. */
    private fun frame(durationMs: Int) = chunk("ANMF", u24(0) + u24(0) + u24(99) + u24(49) + u24(durationMs) + byteArrayOf(0) + ByteArray(5))

    @Test fun `animated webp reads canvas size and adds up frame durations`() {
        val vp8x = chunk("VP8X", byteArrayOf(0x12, 0, 0, 0) + u24(639) + u24(359))
        val info = WebpInfo.parse(riff(vp8x, chunk("ANIM", ByteArray(6)), frame(4000), frame(7000)))
        assertEquals(WebpInfo(640, 360, 11000), info)
    }

    @Test fun `still lossless webp has its size and no duration`() {
        val bits = (199) or (99 shl 14)
        val vp8l = chunk("VP8L", byteArrayOf(0x2F) + byteArrayOf(bits.toByte(), (bits shr 8).toByte(), (bits shr 16).toByte(), (bits shr 24).toByte()))
        assertEquals(WebpInfo(200, 100, 0), WebpInfo.parse(riff(vp8l)))
    }

    @Test fun `a chunk running past the file is refused`() {
        val broken = riff(chunk("VP8X", ByteArray(10))).copyOf(24)
        assertNull(WebpInfo.parse(broken + byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F)))
        assertNull(WebpInfo.parse("GIF89a".toByteArray() + ByteArray(20)))
    }
}
