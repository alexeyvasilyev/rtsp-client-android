package com.alexvas.rtsp.parser

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** H.264 STAP-A (RFC 6184 5.7.1) and H.265 AP (RFC 7798 4.4.2) unpacking. */
class RtpAggregationPacketTest {

    private fun bytes(vararg values: Int) = values.map { it.toByte() }.toByteArray()

    @Test
    fun h264StapA() {
        // STAP-A header (NRI=3, type 24), then AUD (2 bytes) and P slice (3 bytes).
        val packet = bytes(0x78, 0x00, 0x02, 0x09, 0xF0, 0x00, 0x03, 0x41, 0x9A, 0x01)
        assertArrayEquals(
            bytes(0, 0, 0, 1, 0x09, 0xF0, 0, 0, 0, 1, 0x41, 0x9A, 0x01),
            RtpH264Parser().processRtpPacketAndGetNalUnit(packet, packet.size, true))
    }

    /** SPS+PPS in STAP-A, then IDR in FU-A with the same timestamp: one access unit. */
    @Test
    fun h264StapAThenFuA() {
        val a = RtpVideoPacketAssembler(RtpH264Parser())
        fun header(seq: Int, marker: Boolean) = RtpHeaderParser.RtpHeader().apply {
            sequenceNumber = seq
            timeStamp = 1000
            this.marker = if (marker) 1 else 0
            ssrc = 1
        }
        val stap = bytes(0x78, 0x00, 0x02, 0x67, 0x64, 0x00, 0x02, 0x68, 0xEE)
        assertNull(a.process(header(1, false), stap, stap.size))
        val fuStart = bytes(0x7C, 0x85, 0x11)
        assertNull(a.process(header(2, false), fuStart, fuStart.size))
        val fuEnd = bytes(0x7C, 0x45, 0x22)
        assertArrayEquals(
            bytes(0, 0, 0, 1, 0x67, 0x64, 0, 0, 0, 1, 0x68, 0xEE, 0, 0, 0, 1, 0x65, 0x11, 0x22),
            a.process(header(3, true), fuEnd, fuEnd.size))
    }

    @Test
    fun h264StapATruncatedIsDropped() {
        // Second NAL claims 5 bytes, only 2 present.
        val packet = bytes(0x78, 0x00, 0x01, 0x09, 0x00, 0x05, 0x41, 0x9A)
        assertNull(RtpH264Parser().processRtpPacketAndGetNalUnit(packet, packet.size, true))
    }

    @Test
    fun h265Ap() {
        // AP PayloadHdr (type 48 = 0x60 0x01), then VPS (type 32) and SPS (type 33).
        val packet = bytes(0x60, 0x01, 0x00, 0x03, 0x40, 0x01, 0x0C, 0x00, 0x03, 0x42, 0x01, 0x01)
        assertArrayEquals(
            bytes(0, 0, 0, 1, 0x40, 0x01, 0x0C, 0, 0, 0, 1, 0x42, 0x01, 0x01),
            RtpH265Parser().processRtpPacketAndGetNalUnit(packet, packet.size, true))
    }
}
