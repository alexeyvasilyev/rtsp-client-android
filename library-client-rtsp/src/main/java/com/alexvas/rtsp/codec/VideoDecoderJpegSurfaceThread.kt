package com.alexvas.rtsp.codec

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.Surface

/**
 * Motion JPEG (RFC 2435) has no MediaCodec decoder. Each frame (complete JFIF image from
 * RtpJpegParser) is decoded to a Bitmap and drawn onto the surface canvas, scaled to fill it
 * (like the compositor scales a MediaCodec-decoded buffer to the view size).
 */
class VideoDecoderJpegSurfaceThread(
    private val surface: Surface,
    rotation: Int, // 0, 90, 180, 270
    videoFrameQueue: VideoFrameQueue,
    videoDecoderListener: VideoDecoderListener,
) : VideoDecodeThread(
    MIME_TYPE_MJPEG, 0, 0, rotation, videoFrameQueue, videoDecoderListener, DecoderType.SOFTWARE
) {

    private val options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inMutable = true // required for inBitmap reuse
    }
    /** Each frame is decoded into the same bitmap to avoid allocating it per frame. */
    private var reusableBitmap: Bitmap? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private val dstRect = Rect()

    override fun run() {
        if (DEBUG) Log.d(TAG, "$name started")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            Process.setThreadPriority(Process.THREAD_PRIORITY_VIDEO)

        videoDecoderListener.onVideoDecoderStarted()
        Log.i(TAG, "JPEG surface video decoder started")
        try {
            while (!exitFlag.get()) {
                val frame = videoFrameQueue.pop() ?: continue
                val bitmap = decode(frame) ?: continue
                if (bitmap.width != videoWidth || bitmap.height != videoHeight) {
                    videoWidth = bitmap.width
                    videoHeight = bitmap.height
                    Log.i(TAG, "JPEG resolution ${videoWidth}x${videoHeight}")
                    when (rotation) {
                        90, 270 -> videoDecoderListener.onVideoDecoderFormatChanged(videoHeight, videoWidth)
                        else -> videoDecoderListener.onVideoDecoderFormatChanged(videoWidth, videoHeight)
                    }
                }
                if (exitFlag.get() || !surface.isValid) continue
                draw(bitmap)
                if (!firstFrameRendered) {
                    firstFrameRendered = true
                    uiHandler.post { videoDecoderListener.onVideoDecoderFirstFrameRendered() }
                }
            }
        } catch (e: Throwable) {
            // Surface can be released while drawing after stopAsync(). Just exit.
            if (!exitFlag.get()) {
                Log.e(TAG, "$name stopped due to '${e.message}'", e)
                videoDecoderListener.onVideoDecoderFailed(e.message)
                return
            }
        } finally {
            videoFrameQueue.clear()
            reusableBitmap = null
        }
        videoDecoderListener.onVideoDecoderStopped()
        if (DEBUG) Log.d(TAG, "$name stopped")
    }

    private fun decode(frame: FrameQueue.VideoFrame): Bitmap? {
        options.inBitmap = reusableBitmap
        val bitmap = try {
            try {
                BitmapFactory.decodeByteArray(frame.data, frame.offset, frame.length, options)
            } catch (_: IllegalArgumentException) {
                // New frame does not fit into the reusable bitmap (resolution changed)
                options.inBitmap = null
                reusableBitmap = null
                BitmapFactory.decodeByteArray(frame.data, frame.offset, frame.length, options)
            }
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            options.inBitmap = null
        }
        if (bitmap == null) {
            Log.w(TAG, "Failed to decode JPEG frame (${frame.length} bytes)")
            return null
        }
        reusableBitmap = bitmap
        return bitmap
    }

    private fun draw(bitmap: Bitmap) {
        val canvas = surface.lockHardwareCanvas()
        try {
            if (rotation == 0) {
                dstRect.set(0, 0, canvas.width, canvas.height)
                canvas.drawBitmap(bitmap, null, dstRect, null)
            } else {
                val rotated = rotation == 90 || rotation == 270
                val w = if (rotated) canvas.height else canvas.width
                val h = if (rotated) canvas.width else canvas.height
                canvas.save()
                canvas.translate(canvas.width / 2f, canvas.height / 2f)
                canvas.rotate(rotation.toFloat())
                dstRect.set(-w / 2, -h / 2, w / 2, h / 2)
                canvas.drawBitmap(bitmap, null, dstRect, null)
                canvas.restore()
            }
        } finally {
            surface.unlockCanvasAndPost(canvas)
        }
    }

    // No MediaCodec is used
    override fun decoderCreated(mediaCodec: MediaCodec, mediaFormat: MediaFormat) {}
    override fun releaseOutputBuffer(mediaCodec: MediaCodec, outIndex: Int, bufferInfo: MediaCodec.BufferInfo, render: Boolean) {}
    override fun decoderDestroyed(mediaCodec: MediaCodec) {}

    companion object {
        /** Not a MediaCodec mime type, used only to select this decoder. */
        const val MIME_TYPE_MJPEG = "video/mjpeg"
    }
}
