package com.alexvas.rtsp

import com.alexvas.rtsp.parser.RtpHeaderParser
import com.alexvas.utils.VideoCodecUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/** H.265 NAL units must not be handled as H.264 types with the same number. */
class RtspClientH265AccessUnitTest {

    private val vps = nal(0x40, 0x01, 0x0C)
    private val sps = nal(0x42, 0x01, 0x01)
    private val pps = nal(0x44, 0x01, 0xC1)
    private val idr = nal(0x26, 0x01, 0xAF, 0x11)     // IDR_W_RADL (19)
    private val trail = nal(0x02, 0x01, 0xD0, 0x22)   // TRAIL_R (1)
    private val radlN = nal(0x0C, 0x01, 0xD0, 0x33)   // RADL_N (6) = H.264 SEI
    private val radlR = nal(0x0E, 0x01, 0xD0, 0x44)   // RADL_R (7) = H.264 SPS
    private val raslN = nal(0x10, 0x01, 0xD0, 0x55)   // RASL_N (8) = H.264 PPS
    private val raslR = nal(0x12, 0x01, 0xD0, 0x66)   // RASL_R (9) = H.264 AUD
    private val stsaR = nal(0x0A, 0x01, 0xD0, 0x77)   // STSA_R (5) = H.264 IDR

    private fun nal(vararg bytes: Int) = byteArrayOf(0, 0, 0, 1) + bytes.map { it.toByte() }.toByteArray()

    @Test
    fun nalTypeMapping() {
        assertEquals(VideoCodecUtils.NAL_SPS, RtspClient.getAccessUnitNalType(VideoCodecUtils.H265_NAL_SPS, true))
        assertEquals(VideoCodecUtils.NAL_IDR_SLICE, RtspClient.getAccessUnitNalType(VideoCodecUtils.H265_NAL_IDR_N_LP, true))
        assertEquals(VideoCodecUtils.H265_NAL_VPS, RtspClient.getAccessUnitNalType(VideoCodecUtils.H265_NAL_VPS, true))
        for (type in 5..9)
            assertEquals(-1, RtspClient.getAccessUnitNalType(type.toByte(), true).toInt())
        // H.264 unchanged
        assertEquals(VideoCodecUtils.NAL_SPS, RtspClient.getAccessUnitNalType(VideoCodecUtils.NAL_SPS, false))
    }

    /** Every NAL unit in its own RTP packet with marker bit (as single NAL unit access units). */
    private fun receive(sdpInfo: RtspClient.SdpInfo, vararg nals: ByteArray): List<ByteArray> {
        val packets = nals.mapIndexed { i, n -> i to n.copyOfRange(4, n.size) }.iterator()
        var current: ByteArray? = null
        val exit = AtomicBoolean()
        val frames = ArrayList<ByteArray>()
        val reader = object : RtpPacketReader {
            override fun readHeader(): RtpHeaderParser.RtpHeader? {
                if (!packets.hasNext()) { exit.set(true); return null }
                val (i, payload) = packets.next()
                current = payload
                return RtpHeaderParser.RtpHeader().apply {
                    version = 2; marker = 1; payloadType = 96
                    sequenceNumber = i; timeStamp = 1000L * i; ssrc = 1
                    payloadSize = payload.size
                }
            }
            override fun readPayload(data: ByteArray, offset: Int, length: Int) {
                System.arraycopy(current!!, 0, data, offset, length)
            }
        }
        val listener = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(RtspClient.RtspClientListener::class.java)
        ) { _, method, args ->
            if (method.name == "onRtspVideoNalUnitReceived") {
                val data = args[0] as ByteArray
                frames.add(data.copyOfRange(args[1] as Int, (args[1] as Int) + (args[2] as Int)))
            }
            null
        } as RtspClient.RtspClientListener
        RtspClient.readRtpData(reader, sdpInfo, exit, listener, 0, 0) {}
        return frames
    }

    private fun h265Sdp(withParameterSets: Boolean) = RtspClient.SdpInfo().apply {
        videoTrack = RtspClient.VideoTrack().apply {
            videoCodec = RtspClient.VIDEO_CODEC_H265
            payloadType = 96
            if (withParameterSets) {
                this.vps = this@RtspClientH265AccessUnitTest.vps
                this.sps = this@RtspClientH265AccessUnitTest.sps
                this.pps = this@RtspClientH265AccessUnitTest.pps
            }
        }
    }

    @Test
    fun inBandParameterSetsPrependedToIdrVpsFirst() {
        val frames = receive(h265Sdp(false), vps, sps, pps, idr, trail)
        assertEquals(2, frames.size)
        assertArrayEquals(vps + sps + pps + idr, frames[0])
        assertArrayEquals(trail, frames[1])
    }

    /** Axis: parameter sets only in SDP. */
    @Test
    fun sdpParameterSetsPrependedToFirstIdr() {
        val frames = receive(h265Sdp(true), idr, trail, idr)
        assertEquals(3, frames.size)
        assertArrayEquals(vps + sps + pps + idr, frames[0])
        assertArrayEquals(trail, frames[1])
        assertArrayEquals(idr, frames[2])
    }

    /** RADL/RASL/STSA slices were taken for H.264 SEI/SPS/PPS/AUD/IDR and held back or merged. */
    @Test
    fun slicesWithH264ParameterSetNumbersAreSent() {
        val frames = receive(h265Sdp(false), radlN, radlR, raslN, raslR, stsaR)
        assertEquals(listOf(radlN, radlR, raslN, raslR, stsaR).map { it.toList() }, frames.map { it.toList() })
    }
}
