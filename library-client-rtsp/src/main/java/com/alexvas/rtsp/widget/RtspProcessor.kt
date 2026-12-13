package com.alexvas.rtsp.widget

import com.alexvas.rtsp.codec.VideoDecoderJpegSurfaceThread
import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.alexvas.rtsp.RtspClient
import com.alexvas.rtsp.RtspClient.SdpInfo
import com.alexvas.rtsp.codec.AudioCodecType
import com.alexvas.rtsp.codec.AudioDecodeThread
import com.alexvas.rtsp.codec.AudioFrameQueue
import com.alexvas.rtsp.codec.FrameQueue
import com.alexvas.rtsp.codec.VideoCodecType
import com.alexvas.rtsp.codec.VideoDecodeThread
import com.alexvas.rtsp.codec.VideoDecodeThread.DecoderType
import com.alexvas.rtsp.codec.VideoDecodeThread.VideoDecoderListener
import com.alexvas.rtsp.codec.VideoFrameQueue
import com.alexvas.utils.NetUtils
import com.alexvas.utils.VideoCodecUtils
import org.jcodec.codecs.h264.io.model.SeqParameterSet
import org.jcodec.codecs.h264.io.model.VUIParameters
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

class RtspProcessor(
    private var onVideoDecoderCreateRequested: ((
        videoMimeType: String,
        videoRotation: Int, // 0, 90, 180, 270
        videoFrameQueue: VideoFrameQueue,
        videoDecoderListener: VideoDecoderListener,
        videoDecoderType: DecoderType,
        videoFrameRateStabilization: Boolean,
    ) -> VideoDecodeThread)
) {

    class Statistics {
        /** Codec names from SDP; null when the corresponding track is absent. */
        var videoCodec: String? = null
        var audioCodec: String? = null
        /** Audio sample rate in Hz; 0 when no audio track is available. */
        var audioSampleRate: Int = 0
        var audioChannels: Int = 0
        var audioDecoderName: String? = null
        var videoDecoderType = DecoderType.HARDWARE
        var videoDecoderName: String? = null
        var videoDecoderLatencyMsec = -1
        var networkLatencyMsec = -1
    }

    private lateinit var uri: Uri
    private var username: String? = null
    private var password: String? = null
    private var userAgent: String? = null
    private var requestVideo = true
    private var requestAudio = true
    private var requestApplication = false
    private var context: Context? = null
    private var transport = RtspClient.Transport.TCP
    private var rtspThread: RtspThread? = null
    private var videoFrameQueue = VideoFrameQueue(60)
    private var audioFrameQueue = AudioFrameQueue(10)
    private var videoDecodeThread: VideoDecodeThread? = null
    private var audioDecodeThread: AudioDecodeThread? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private var videoMimeType: String = "video/avc"
    private var audioMimeType: String = ""
    private var audioSampleRate: Int = 0
    private var audioChannelCount: Int = 0
    private var audioCodecConfig: ByteArray? = null
    private var firstFrameRendered = false
    var statistics = Statistics()
        get() {
            videoDecodeThread?.let { decoder ->
                field.apply {
                    networkLatencyMsec = decoder.getCurrentNetworkLatencyMsec()
                    videoDecoderLatencyMsec = decoder.getCurrentVideoDecoderLatencyMsec()
                    videoDecoderType = decoder.getCurrentVideoDecoderType()
                    videoDecoderName = decoder.getCurrentVideoDecoderName()
                }
            }
            field.audioDecoderName = audioDecodeThread?.audioDecoderName
            return field
        }
        private set

    /** Read and connect timeout for socket in msec. */
    private var socketTimeoutMsec: Int = 5000

    /**
     * Show more debug info on console on runtime.
     */
    var debug = false

    /**
     * Video rotation in degrees. Allowed values: 0, 90, 180, 270.
     * Note that not all hardware video decoders support rotation.
     */
    var videoRotation = 0
        set(value) {
            if (value == 0 || value == 90 || value == 180 || value == 270)
                field = value
        }

    /**
     * Requested video decoder type.
     */
    var videoDecoderType = DecoderType.HARDWARE

    /**
     * Try to modify SPS frame coming from camera with low-latency parameters to decrease video
     * decoding latency.
     * If SPS frame param num_ref_frames is equal to 1 or more, set it to 0. That should decrease
     * decoder latency by 2x times on some hardware decoders.
     */
    var experimentalUpdateSpsFrameWithLowLatencyParams = false

    /**
     * Enables the playback smoothing logic inside the video decoder.
     */
    var videoFrameRateStabilization: Boolean = false
        set(value) {
            field = value
            videoDecodeThread?.setVideoFrameRateStabilization(value)
        }

    /**
     * Audio playback volume gain in range 0.0 (silence) .. 1.0 (max).
     * Applies to the currently playing stream and to any subsequent one.
     */
    var volume: Float = 1.0f
        set(value) {
            field = value.coerceIn(0.0f, 1.0f)
            audioDecodeThread?.volume = field
        }

    /**
     * Status listener for getting RTSP event updates.
     */
    var statusListener: RtspStatusListener? = null

    /**
     * Listener for getting raw data, e.g. for recording.
     */
    var dataListener: RtspDataListener? = null

    private val proxyClientListener = object: RtspClient.RtspClientListener {

        override fun onRtspConnecting() {
            if (DEBUG) Log.v(TAG, "onRtspConnecting()")
            uiHandler.post {
                statusListener?.onRtspStatusConnecting()
            }
        }

        override fun onRtspConnected(sdpInfo: SdpInfo) {
            if (DEBUG) Log.v(TAG, "onRtspConnected()")
            videoMimeType = ""
            audioMimeType = ""
            audioSampleRate = 0
            audioChannelCount = 0
            audioCodecConfig = null
            statistics.apply {
                videoCodec = when (sdpInfo.videoTrack?.videoCodec) {
                    RtspClient.VIDEO_CODEC_H264 -> "H264"
                    RtspClient.VIDEO_CODEC_H265 -> "H265"
                    RtspClient.VIDEO_CODEC_AV1 -> "AV1"
                    RtspClient.VIDEO_CODEC_JPEG -> "JPEG"
                    else -> null
                }
                audioCodec = when (sdpInfo.audioTrack?.audioCodec) {
                    RtspClient.AUDIO_CODEC_AAC -> "AAC"
                    RtspClient.AUDIO_CODEC_OPUS -> "OPUS"
                    RtspClient.AUDIO_CODEC_G711_ULAW -> "G711_ULAW"
                    RtspClient.AUDIO_CODEC_G711_ALAW -> "G711_ALAW"
                    else -> null
                }
                audioSampleRate = sdpInfo.audioTrack?.sampleRateHz ?: 0
                audioChannels = sdpInfo.audioTrack?.channels ?: 0
            }
            if (sdpInfo.videoTrack != null) {
                videoFrameQueue.clear()
                when (sdpInfo.videoTrack?.videoCodec) {
                    RtspClient.VIDEO_CODEC_H264 -> videoMimeType = MediaFormat.MIMETYPE_VIDEO_AVC
                    RtspClient.VIDEO_CODEC_H265 -> videoMimeType = MediaFormat.MIMETYPE_VIDEO_HEVC
                    RtspClient.VIDEO_CODEC_AV1 -> videoMimeType = MediaFormat.MIMETYPE_VIDEO_AV1
                    RtspClient.VIDEO_CODEC_JPEG -> videoMimeType = VideoDecoderJpegSurfaceThread.MIME_TYPE_MJPEG
                }
                val sps: ByteArray? = sdpInfo.videoTrack?.sps
                val pps: ByteArray? = sdpInfo.videoTrack?.pps
                // Initialize decoder
                @SuppressLint("UnsafeOptInUsageError")
                if (sps != null && pps != null) {
                    val vps: ByteArray = sdpInfo.videoTrack?.vps ?: ByteArray(0)
                    // H.265: VPS must precede SPS, otherwise the decoder drops SPS and PPS
                    // referring to unknown VPS (e.g. Axis sends parameter sets only in SDP).
                    val data = ByteArray(vps.size + sps.size + pps.size)
                    var offset = 0
                    vps.copyInto(data, offset, 0, vps.size)
                    offset += vps.size
                    sps.copyInto(data, offset, 0, sps.size)
                    offset += sps.size
                    pps.copyInto(data, offset, 0, pps.size)
                    videoFrameQueue.push(
                        FrameQueue.VideoFrame(
                            if (videoMimeType == MediaFormat.MIMETYPE_VIDEO_HEVC) VideoCodecType.H265 else VideoCodecType.H264,
                            isKeyframe = true,
                            data,
                            0,
                            data.size,
                            0
                        )
                    )
                    try {
                        val spsDescription = if (videoMimeType == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                            val parsed = VideoCodecUtils.getH265SpsNalUnitFromArray(sps, 0, sps.size)
                            parsed?.let {
                                if (it.maxNumReorderPics > 0)
                                    Log.w(TAG, "H.265 SPS max_num_reorder_pics=${it.maxNumReorderPics} may increase decoding latency")
                                "width=${it.width}, height=${it.height}, " +
                                    "profile_idc=${it.profileTierLevel?.generalProfileIdc}, " +
                                    "level_idc=${it.profileTierLevel?.generalLevelIdc}, " +
                                    "max_num_reorder_pics=${it.maxNumReorderPics}"
                            }
                        } else {
                            val parsed = VideoCodecUtils.getSpsNalUnitFromArray(sps, 0, sps.size, false)
                            parsed?.let {
                                if (it.maxNumReorderFrames > 0)
                                    Log.w(TAG, "SPS frame param max_num_reorder_frames=${it.maxNumReorderFrames}" +
                                        " is too high for low latency decoding (expecting 0).")
                                it.spsDataToString()
                            }
                        }
                        if (debug) {
                            Log.d(TAG, "SPS frame: ${sps.toHexString(0, sps.size)}")
                            Log.d(TAG, "\t${spsDescription ?: "SPS parameters unavailable"}")
                            Log.d(TAG, "PPS frame: ${pps.toHexString(0, pps.size)}")
                            if (vps.isNotEmpty())
                                Log.d(TAG, "VPS frame: ${vps.toHexString(0, vps.size)}")
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                } else {
                    if (DEBUG) Log.d(TAG, "RTSP SPS and PPS NAL units missed in SDP")
                }
            }
            if (sdpInfo.audioTrack != null) {
                audioFrameQueue.clear()
                when (sdpInfo.audioTrack?.audioCodec) {
                    RtspClient.AUDIO_CODEC_AAC -> audioMimeType = MediaFormat.MIMETYPE_AUDIO_AAC
                    RtspClient.AUDIO_CODEC_OPUS -> audioMimeType = MediaFormat.MIMETYPE_AUDIO_OPUS
                    RtspClient.AUDIO_CODEC_G711_ULAW -> audioMimeType = MediaFormat.MIMETYPE_AUDIO_G711_MLAW
                    RtspClient.AUDIO_CODEC_G711_ALAW -> audioMimeType = MediaFormat.MIMETYPE_AUDIO_G711_ALAW
                }
                audioSampleRate = sdpInfo.audioTrack?.sampleRateHz!!
                audioChannelCount = sdpInfo.audioTrack?.channels!!
                audioCodecConfig = sdpInfo.audioTrack?.config
            }
            onRtspClientConnected()
            uiHandler.post {
                statusListener?.onRtspStatusConnected()
            }
        }

        private var framesPerGop = 0

        override fun onRtspVideoNalUnitReceived(data: ByteArray, offset: Int, length: Int, timestamp: Long) {
            if (DEBUG) Log.v(TAG, "onRtspVideoNalUnitReceived(data.size=${data.size}, length=$length, timestamp=$timestamp)")
            // Unknown video codec
            if (videoMimeType.isEmpty()) return
            // Motion JPEG: every frame is a complete image
            if (videoMimeType == VideoDecoderJpegSurfaceThread.MIME_TYPE_MJPEG) {
                videoFrameQueue.push(FrameQueue.VideoFrame(VideoCodecType.JPEG, true, data, offset, length,
                    timestamp, capturedTimestampMs = System.currentTimeMillis()))
                dataListener?.onRtspDataVideoNalUnitReceived(data, offset, length, timestamp)
                return
            }

            val isH265 = videoMimeType == MediaFormat.MIMETYPE_VIDEO_HEVC
            val isAv1 = videoMimeType == MediaFormat.MIMETYPE_VIDEO_AV1
            val codecType = when (videoMimeType) {
                MediaFormat.MIMETYPE_VIDEO_AVC -> VideoCodecType.H264
                MediaFormat.MIMETYPE_VIDEO_HEVC -> VideoCodecType.H265
                MediaFormat.MIMETYPE_VIDEO_AV1 -> VideoCodecType.AV1
                else -> VideoCodecType.UNKNOWN
            }
            // Search for NAL_IDR_SLICE (or, for AV1, a Sequence Header OBU) within first 1KB maximum
            val isKeyframe = if (isAv1)
                VideoCodecUtils.isAv1KeyFrame(data, offset, min(length, 1000))
            else
                VideoCodecUtils.isAnyKeyFrame(data, offset, min(length, 1000), isH265)

            var videoFrame = FrameQueue.VideoFrame(
                codecType,
                isKeyframe,
                data,
                offset,
                length,
                timestamp,
                capturedTimestampMs = System.currentTimeMillis()
            )
            if (isKeyframe && experimentalUpdateSpsFrameWithLowLatencyParams) {
                videoFrame = getNewLowLatencyFrameFromKeyFrame(videoFrame)
            }

            if (debug) {
                nalUnitsFound.clear()
                VideoCodecUtils.getNalUnits(videoFrame.data, videoFrame.offset, videoFrame.length, nalUnitsFound, isH265)
                var b = StringBuilder()
                for (nal in nalUnitsFound) {
                    b
                    .append(if (isH265)
                            VideoCodecUtils.getH265NalUnitTypeString(nal.type)
                        else
                            VideoCodecUtils.getH264NalUnitTypeString(nal.type))
                    .append(" (${nal.length}), ")
                }
                if (b.length > 2)
                    b = b.removeRange(b.length - 2, b.length) as StringBuilder
                Log.d(TAG, "NALs: $b")
                @SuppressLint("UnsafeOptInUsageError")
                if (isKeyframe) {
                    val sps = if (isH265) null else VideoCodecUtils.getSpsNalUnitFromArray(
                        videoFrame.data, videoFrame.offset,
                        min(videoFrame.length, VideoCodecUtils.MAX_NAL_SPS_SIZE), false
                    )
                    val h265Sps = if (!isH265) null else VideoCodecUtils.getH265SpsNalUnitFromArray(
                        videoFrame.data, videoFrame.offset,
                        min(videoFrame.length, VideoCodecUtils.MAX_NAL_SPS_SIZE)
                    )
                    Log.d(TAG,
                        "\tKey frame received (${videoFrame.length} bytes, ts=$timestamp," +
                        " ${sps?.width ?: h265Sps?.width}x${sps?.height ?: h265Sps?.height}," +
                        " GoP=$framesPerGop," +
                        " profile=${sps?.profileIdc ?: h265Sps?.profileTierLevel?.generalProfileIdc}," +
                        " level=${sps?.levelIdc ?: h265Sps?.profileTierLevel?.generalLevelIdc})")
                    framesPerGop = 0
                } else {
                    framesPerGop++
                }
            }

            videoFrameQueue.push(videoFrame)
            dataListener?.onRtspDataVideoNalUnitReceived(
                videoFrame.data,
                videoFrame.offset,
                videoFrame.length,
                timestamp)
        }

        override fun onRtspAudioSampleReceived(data: ByteArray, offset: Int, length: Int, timestamp: Long) {
            if (DEBUG) Log.v(TAG, "onRtspAudioSampleReceived(length=$length, timestamp=$timestamp)")
            if (length > 0) {
                audioFrameQueue.push(
                    FrameQueue.AudioFrame(
                        AudioCodecType.AAC_LC,
                        data, offset,
                        length,
                        timestamp
                    )
                )
            }
            dataListener?.onRtspDataAudioSampleReceived(data, offset, length, timestamp)
        }

        override fun onRtspApplicationDataReceived(data: ByteArray, offset: Int, length: Int, timestamp: Long) {
            if (DEBUG) Log.v(TAG, "onRtspApplicationDataReceived(length=$length, timestamp=$timestamp)")
            dataListener?.onRtspDataApplicationDataReceived(data, offset, length, timestamp)
        }

        override fun onRtspDisconnecting() {
            if (DEBUG) Log.v(TAG, "onRtspDisconnecting()")
            uiHandler.post {
                statusListener?.onRtspStatusDisconnecting()
            }
        }

        override fun onRtspDisconnected() {
            if (DEBUG) Log.v(TAG, "onRtspDisconnected()")
            uiHandler.post {
                statusListener?.onRtspStatusDisconnected()
            }
        }

        override fun onRtspFailedUnauthorized() {
            if (DEBUG) Log.v(TAG, "onRtspFailedUnauthorized()")
            uiHandler.post {
                statusListener?.onRtspStatusFailedUnauthorized()
            }
        }

        override fun onRtspFailed(message: String?) {
            if (DEBUG) Log.v(TAG, "onRtspFailed(message='$message')")
            uiHandler.post {
                statusListener?.onRtspStatusFailed(message)
            }
        }
    }

    inner class RtspThread: Thread() {
        private var rtspStopped = AtomicBoolean(false)

        fun stopAsync() {
            if (DEBUG) Log.v(TAG, "stopAsync()")
            rtspStopped.set(true)
            // Wake up sleep() code
            interrupt()
        }

        override fun run() {
            onRtspClientStarted()
            val port = if (uri.port == -1) DEFAULT_RTSP_PORT else uri.port
            var socket: Socket? = null
            try {
                if (DEBUG) Log.d(TAG, "Connecting to ${uri.host.toString()}:$port...")

                socket = if (uri.scheme?.lowercase() == "rtsps")
                    NetUtils.createSslSocketAndConnect(
                        uri.host.toString(),
                        port,
                        socketTimeoutMsec
                    )
                else
                    NetUtils.createSocketAndConnect(
                        uri.host.toString(),
                        port,
                        socketTimeoutMsec
                    )

                // Blocking call until stopped variable is true or connection failed
                val rtspClient = RtspClient.Builder(socket, uri.toString(), rtspStopped, proxyClientListener)
                    .requestVideo(requestVideo)
                    .requestAudio(requestAudio)
                    .requestApplication(requestApplication)
                    .withDebug(debug)
                    .withUserAgent(userAgent)
                    .withCredentials(username, password)
                    .withTransport(transport)
                    .apply { context?.let { withContext(it) } }
                    .build()
                rtspClient.execute()
            } catch (e: Exception) {
                e.printStackTrace()
                uiHandler.post { proxyClientListener.onRtspFailed(e.message) }
            } finally {
                NetUtils.closeSocket(socket)
            }
            onRtspClientStopped()
        }
    }

    private val videoDecoderListener = object: VideoDecoderListener {
        override fun onVideoDecoderStarted() {
            if (DEBUG) Log.v(TAG, "onVideoDecoderStarted()")
        }

        override fun onVideoDecoderStopped() {
            if (DEBUG) Log.v(TAG, "onVideoDecoderStopped()")
        }

        override fun onVideoDecoderFailed(message: String?) {
            if (DEBUG) Log.e(TAG, "onVideoDecoderFailed(message='$message')")
        }

        override fun onVideoDecoderFormatChanged(width: Int, height: Int) {
            if (DEBUG) Log.v(TAG, "onVideoDecoderFormatChanged(width=$width, height=$height)")
            statusListener?.onRtspFrameSizeChanged(width, height)
        }

        override fun onVideoDecoderFirstFrameRendered() {
            if (DEBUG) Log.v(TAG, "onVideoDecoderFirstFrameDecoded()")
            if (!firstFrameRendered) statusListener?.onRtspFirstFrameRendered()
            firstFrameRendered = true
        }
    }


    private fun onRtspClientStarted() {
        if (DEBUG) Log.v(TAG, "onRtspClientStarted()")
//        uiHandler.post { statusListener?.onRtspStatusConnected() }
    }

    private fun onRtspClientConnected() {
        if (DEBUG) Log.v(TAG, "onRtspClientConnected()")
        if (videoMimeType.isNotEmpty()) {
            firstFrameRendered = false
            Log.i(TAG, "Starting video decoder with mime type \"$videoMimeType\"")
            videoDecodeThread = onVideoDecoderCreateRequested.invoke(
                videoMimeType,
                videoRotation,
                videoFrameQueue,
                videoDecoderListener,
                videoDecoderType,
                videoFrameRateStabilization,
            )
            videoDecodeThread!!.apply {
                name = "RTSP video thread [${getUriName()}]"
                start()
            }
        }
        if (audioMimeType.isNotEmpty() /*&& checkAudio!!.isChecked*/) {
            Log.i(TAG, "Starting audio decoder with mime type \"$audioMimeType\"")
            audioDecodeThread = AudioDecodeThread(
                audioMimeType, audioSampleRate, audioChannelCount, audioCodecConfig, audioFrameQueue)
            audioDecodeThread!!.apply {
                name = "RTSP audio thread [${getUriName()}]"
                volume = this@RtspProcessor.volume
                start()
            }
        }
    }

    private fun onRtspClientStopped() {
        if (DEBUG) Log.v(TAG, "onRtspClientStopped()")
        stopDecoders()
        rtspThread = null
//        uiHandler.post { statusListener?.onRtspStatusDisconnected() }
    }

    fun init(
        uri: Uri,
        username: String?,
        password: String?,
        userAgent: String? = null,
        socketTimeout: Int = DEFAULT_SOCKET_TIMEOUT,
        transport: RtspClient.Transport = RtspClient.Transport.TCP,
        context: Context? = null,
    ) {
        if (DEBUG) Log.v(TAG, "init(uri='$uri', username='$username', password='$password', userAgent='$userAgent', socketTimeout=$socketTimeout, transport=$transport)")
        this.uri = uri
        this.username = username
        this.password = password
        this.userAgent = userAgent
        this.socketTimeoutMsec = socketTimeout
        this.transport = transport
        this.context = context?.applicationContext
    }

    fun start(requestVideo: Boolean, requestAudio: Boolean, requestApplication: Boolean = false) {
        if (DEBUG) Log.v(TAG, "start(requestVideo=$requestVideo, requestAudio=$requestAudio, requestApplication=$requestApplication)")
        if (rtspThread != null) rtspThread?.stopAsync()
        this.requestVideo = requestVideo
        this.requestAudio = requestAudio
        this.requestApplication = requestApplication
        statistics = Statistics()
        rtspThread = RtspThread().apply {
            name = "RTSP IO thread [${getUriName()}]"
            start()
        }
    }

    fun stop() {
        if (DEBUG) Log.v(TAG, "stop()")
        rtspThread?.stopAsync()
        rtspThread = null
    }

    fun isStarted(): Boolean {
        return rtspThread != null
    }

    fun stopDecoders() {
        if (DEBUG) Log.v(TAG, "stopDecoders()")
        videoDecodeThread?.stopAsync()
        videoDecodeThread = null
        audioDecodeThread?.stopAsync()
        audioDecodeThread = null
    }

// Cached values
    private val nalUnitsFound = ArrayList<VideoCodecUtils.NalUnit>()
    private val spsBufferReadFrame = ByteBuffer.allocate(VideoCodecUtils.MAX_NAL_SPS_SIZE)
    private val spsBufferWriteFrame = ByteBuffer.allocate(VideoCodecUtils.MAX_NAL_SPS_SIZE)

    /**
     * Try to get a new frame keyframe (SPS+PPS+IDR) with low latency modified SPS frame.
     * If modification failed, original frame will be returned.
     * Inspired by https://webrtc.googlesource.com/src/+/refs/heads/main/common_video/h264/sps_vui_rewriter.cc#400
     */
    private fun getNewLowLatencyFrameFromKeyFrame(frame: FrameQueue.VideoFrame): FrameQueue.VideoFrame {
        try {
            // Support only H264 for now
            if (frame.codecType != VideoCodecType.H264)
                return frame

            nalUnitsFound.clear()
            VideoCodecUtils.getNalUnits(frame.data, frame.offset, frame.length, nalUnitsFound, isH265 = false)

            val oldSpsNalUnit = nalUnitsFound.firstOrNull { it.type == VideoCodecUtils.NAL_SPS }

            // SPS frame not found. Return original frame.
            if (oldSpsNalUnit == null)
                return frame

            spsBufferReadFrame.apply {
                rewind()
                put(frame.data, oldSpsNalUnit.offset + 5,
                    Integer.min(oldSpsNalUnit.length, VideoCodecUtils.MAX_NAL_SPS_SIZE)
                )
                rewind()
            }
            // Read SPS frame
            val spsSet = SeqParameterSet.read(spsBufferReadFrame)

            // adding VUI might decrease latency for some streams, if max_dec_frame_buffering is set properly
            // https://community.intel.com/t5/Media-Intel-oneAPI-Video/h-264-decoder-gives-two-frames-latency-while-decoding-a-stream/td-p/1099694
            // https://github.com/Consti10/LiveVideo10ms/blob/master/VideoCore/src/main/cpp/NALU/H26X.hpp
            fun modifyVui() {
//                spsSet.vuiParams = VUIParameters()
                spsSet.vuiParams.apply {
//                    videoSignalTypePresentFlag = true
//                    videoFormat = 5
//                    colourDescriptionPresentFlag = true
//                    matrixCoefficients = 5
//                    timingInfoPresentFlag = true
//                    numUnitsInTick = 1
//                    timeScale = 120
//                    fixedFrameRateFlag = true
                    bitstreamRestriction = VUIParameters.BitstreamRestriction().apply {
//                        motionVectorsOverPicBoundariesFlag = true
//                        log2MaxMvLengthHorizontal = 16
//                        log2MaxMvLengthVertical = 16
                        maxDecFrameBuffering = 1
                        numReorderFrames = 0
                    }
                }
            }
            modifyVui()

            // Write SPS frame
            spsBufferWriteFrame.rewind()
            spsSet.write(spsBufferWriteFrame)

            val newSpsNalUnitSize = spsBufferWriteFrame.position()

            if (oldSpsNalUnit.length > -1) {
                val newSize = frame.length - oldSpsNalUnit.length + newSpsNalUnitSize
                val newData = ByteArray(newSize + 5)
                var newDataOffset = 0

                for (nalUnit in nalUnitsFound) {
                    when (nalUnit.type) {
                        VideoCodecUtils.NAL_SPS -> {
                            // Write NAL header + SPS frame type
                            val b = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x27)
                            b.copyInto(newData, newDataOffset, 0, b.size)
                            newDataOffset += b.size
                            // Write SPS frame body
                            spsBufferWriteFrame.apply {
                                rewind()
                                get(newData, newDataOffset, newSpsNalUnitSize)
                            }
                            newDataOffset += newSpsNalUnitSize
                        }

                        else -> {
                            frame.data.copyInto(
                                newData,
                                newDataOffset,
                                nalUnit.offset,
                                nalUnit.offset + nalUnit.length
                            )
                            newDataOffset += nalUnit.length
                        }
                    }
                }
                // Create SPS+PPS+IDR frame with newly modified SPS frame data
                return FrameQueue.VideoFrame(
                    frame.codecType,
                    frame.isKeyframe,
                    newData,
                    0,
                    newData.size,
                    frame.timestampMs,
                    frame.capturedTimestampMs
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create low-latency keyframe", e)
        }
        return frame
    }

    private fun getUriName(): String {
        val port = if (uri.port == -1) DEFAULT_RTSP_PORT else uri.port
        return "${uri.host.toString()}:$port"
    }

    companion object {
        private val TAG: String = RtspProcessor::class.java.simpleName
        private const val DEBUG = false

        private const val DEFAULT_RTSP_PORT = 554

        const val DEFAULT_SOCKET_TIMEOUT = 5000
    }

}
