package com.alexvas.rtsp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * SDP parsing (DESCRIBE response body). Runs on the JVM with the android.text/android.util
 * replacements from the test source set.
 */
class RtspClientSdpTest {

    private fun parse(vararg lines: String): RtspClient.SdpInfo {
        val sdp = lines.joinToString("\r\n", postfix = "\r\n")
        return RtspClient.getSdpInfoFromDescribeParams(RtspClient.getDescribeParams(sdp))
    }

    /** Expected NAL unit: 00 00 00 01 + decoded base64. */
    private fun nal(base64: String): ByteArray = byteArrayOf(0, 0, 0, 1) + Base64.getDecoder().decode(base64)

    /** ArloStreamingEngine 3.00: no ';' between sprop-parameter-sets and packetization-mode. */
    @Test
    fun arloH264MissingSemicolon() {
        val info = parse(
            "v=0",
            "o=- 1796713591417640 IN IP4 0.0.0.0",
            "c=IN IP4 95.68.109.141",
            "a=tool: ArloStreamingEngine-3.00.0406--2026-11-04-d70268ef-release/2.35.x-release",
            "a=range:npt=0-",
            "m=video 0 RTP/AVP 96",
            "a=control:trackid=1",
            "a=rtpmap:96 H264/90000",
            "a=fmtp:96 sprop-parameter-sets=$H264_SPS,$H264_PPS packetization-mode=1; profile-level-id=640028;",
            "a=ssrc:1552775749",
            "m=audio 0 RTP/AVP 98",
            "a=control:trackid=2",
            "a=rtpmap:98 MPEG4-GENERIC/16000/1",
            "a=fmtp:98 profile-level-id=1; mode=AAC-hbr; config=1408; SizeLength=13; IndexLength=3; IndexDeltaLength=3",
            "a=ssrc:1552775750")

        val video = assertNotNull(info.videoTrack)
        assertEquals(RtspClient.VIDEO_CODEC_H264, video.videoCodec)
        assertEquals(96, video.payloadType)
        assertEquals("trackid=1", video.request)
        assertArrayEquals(nal(H264_SPS), video.sps)
        assertArrayEquals(nal(H264_PPS), video.pps)
        assertNull(video.vps)

        val audio = assertNotNull(info.audioTrack)
        assertEquals(RtspClient.AUDIO_CODEC_AAC, audio.audioCodec)
        assertEquals(98, audio.payloadType)
        assertEquals("trackid=2", audio.request)
        assertEquals(16000, audio.sampleRateHz)
        assertEquals(1, audio.channels)
        assertEquals("AAC-hbr", audio.mode)
        assertArrayEquals(byteArrayOf(0x14, 0x08), audio.config)
    }

    @Test
    fun arloH265() {
        val vps = "QAEMAf//AWAAAAMAgAAAAwAAAwCWvAk="
        val sps = "QgEBAWAAAAMAgAAAAwAAAwCWoAEgIAURY2+5MJm4CAgIIAAAAwAgAAADAwE="
        val pps = "RAHAcoaNATZA"
        val info = parse(
            "v=0",
            "m=video 0 RTP/AVP 99",
            "a=control:trackid=1",
            "a=rtpmap:99 H265/90000",
            "a=fmtp:99 packetization-mode=1; sprop-pps=$pps; sprop-sps=$sps; sprop-vps=$vps;")

        val video = assertNotNull(info.videoTrack)
        assertEquals(RtspClient.VIDEO_CODEC_H265, video.videoCodec)
        assertArrayEquals(nal(vps), video.vps)
        assertArrayEquals(nal(sps), video.sps)
        assertArrayEquals(nal(pps), video.pps)
        assertNull(info.audioTrack)
    }

    @Test
    fun h264SpropFirstNoSpaces() {
        val info = parse(
            "v=0",
            "m=video 0 RTP/AVP 99",
            "a=rtpmap:99 H264/90000",
            "a=fmtp:99 sprop-parameter-sets=Z0LgKdoBQBbpuAgIMBA=,aM4ySA==;packetization-mode=1;profile-level-id=42e029")

        val video = assertNotNull(info.videoTrack)
        assertArrayEquals(nal("Z0LgKdoBQBbpuAgIMBA="), video.sps)
        assertArrayEquals(nal("aM4ySA=="), video.pps)
    }

    @Test
    fun h264SpropLastWithTrailingSemicolon() {
        val info = parse(
            "v=0",
            "s=IP Webcam",
            "m=video 0 RTP/AVP 96",
            "a=rtpmap:96 H264/90000",
            "a=control:h264",
            "a=fmtp:96 packetization-mode=1;profile-level-id=42C028;sprop-parameter-sets=Z0LAKIyNQDwBEvLAPCIRqA==,aM48gA==;")

        assertEquals("IP Webcam", info.sessionName)
        val video = assertNotNull(info.videoTrack)
        assertEquals("h264", video.request)
        assertArrayEquals(nal("Z0LAKIyNQDwBEvLAPCIRqA=="), video.sps)
        assertArrayEquals(nal("aM48gA=="), video.pps)
    }

    /** A broken parameter set must not drop the tracks (was "Failed to get any media track"). */
    @Test
    fun invalidSpropKeepsTracks() {
        val info = parse(
            "v=0",
            "m=video 0 RTP/AVP 96",
            "a=control:trackid=1",
            "a=rtpmap:96 H264/90000",
            "a=fmtp:96 sprop-parameter-sets=Z2QAKK*xSoB4,aO48sA==; packetization-mode=1",
            "m=audio 0 RTP/AVP 98",
            "a=control:trackid=2",
            "a=rtpmap:98 MPEG4-GENERIC/16000/1",
            "a=fmtp:98 mode=AAC-hbr;config=1408")

        val video = assertNotNull(info.videoTrack)
        assertEquals("trackid=1", video.request)
        assertNull(video.sps)
        val audio = assertNotNull(info.audioTrack)
        assertArrayEquals(byteArrayOf(0x14, 0x08), audio.config)
    }

    @Test
    fun staticPayloadTypeG711() {
        val info = parse(
            "v=0",
            "m=audio 0 RTP/AVP 0",
            "a=control:trackID=2")

        assertNull(info.videoTrack)
        val audio = assertNotNull(info.audioTrack)
        assertEquals(RtspClient.AUDIO_CODEC_G711_ULAW, audio.audioCodec)
        assertEquals(8000, audio.sampleRateHz)
        assertEquals(1, audio.channels)
    }

    /** AXIS ONVIF "profile_1_jpeg" stream. */
    @Test
    fun jpegRtpmap() {
        val info = parse(
            "v=0",
            "m=video 0 RTP/AVP 26",
            "a=rtpmap:26 JPEG/90000",
            "a=control:stream=0")

        val video = assertNotNull(info.videoTrack)
        assertEquals(RtspClient.VIDEO_CODEC_JPEG, video.videoCodec)
        assertEquals(26, video.payloadType)
        assertNull(video.sps)
    }

    @Test
    fun staticPayloadTypeJpeg() {
        val info = parse(
            "v=0",
            "m=video 0 RTP/AVP 26",
            "a=control:trackID=1")

        assertEquals(RtspClient.VIDEO_CODEC_JPEG, assertNotNull(info.videoTrack).videoCodec)
    }

    /** Access unit starting with AUD from STAP-A must be sent as a frame, not kept as prefix. */
    @Test
    fun hasNextNalUnit() {
        fun bytes(vararg values: Int) = values.map { it.toByte() }.toByteArray()
        assertFalse(RtspClient.hasNextNalUnit(bytes(0, 0, 0, 1, 0x09, 0xF0)))
        assertTrue(RtspClient.hasNextNalUnit(bytes(0, 0, 0, 1, 0x09, 0xF0, 0, 0, 0, 1, 0x41, 0x9A)))
    }

    private fun <T> assertNotNull(value: T?): T {
        org.junit.Assert.assertNotNull(value)
        return value!!
    }

    private companion object {
        const val H264_SPS = "Z2QAKKxSoB4AhybgICAoAAAfQAADqYBYRCNQ"
        const val H264_PPS = "aO48sA=="
    }
}
