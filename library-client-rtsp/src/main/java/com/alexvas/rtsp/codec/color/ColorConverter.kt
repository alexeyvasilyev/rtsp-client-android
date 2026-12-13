package com.alexvas.rtsp.codec.color

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.media.Image
import androidx.camera.core.FlashState
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProcessingUtil
import androidx.camera.core.ImageProxy
import androidx.camera.core.ImmutableImageInfo
import androidx.camera.core.impl.TagBundle
import java.nio.ByteBuffer

/**
 * Convert Image YUV 4:2:0 888 to Bitmap ARGB 8888.
 */
class ColorConverterImageAndroidX: ColorConverterImage() {

    @SuppressLint("RestrictedApi")
    override fun getBitmapFromImage(image: Image): Bitmap {
        // YUV 4:2:0 888 -> ARGB 8888
        return ImageProcessingUtil.convertYUVToBitmap(AndroidImageProxy(image))
    }

    override fun release() {
    }

}

internal class AndroidImageProxy(private val image: Image) : ImageProxy {

    private val planes: Array<AndroidPlaneProxy> = if (image.planes != null) {
        Array(image.planes.size) { i -> AndroidPlaneProxy(image.planes[i]) }
    } else {
        emptyArray()
    }
    @SuppressLint("RestrictedApi")
    private val imageInfo: ImageInfo = ImmutableImageInfo.create(
        TagBundle.emptyBundle(),
        image.timestamp,
        0,
        Matrix(),
        FlashState.UNAVAILABLE
    )

    override fun close() {
        image.close()
    }

    override val cropRect: Rect
        get() = image.cropRect

    override fun setCropRect(rect: Rect?) {
        image.cropRect = rect
    }

    override val format: Int
        get() = image.format

    override val height: Int
        get() = image.height

    override val width: Int
        get() = image.width

    override fun getPlanes(): Array<ImageProxy.PlaneProxy> {
        @Suppress("UNCHECKED_CAST")
        return planes as Array<ImageProxy.PlaneProxy>
    }

    /** An [ImageProxy.PlaneProxy] which wraps around an [Image.Plane].  */
    private class AndroidPlaneProxy(private val mPlane: Image.Plane) : ImageProxy.PlaneProxy {
        override val rowStride: Int
            get() = mPlane.rowStride

        override val pixelStride: Int
            get() = mPlane.pixelStride

        override val buffer: ByteBuffer
            get() = mPlane.buffer
    }

    override fun getImageInfo(): ImageInfo {
        return imageInfo
    }

    @SuppressLint("UnsafeOptInUsageError")
    override fun getImage(): Image {
        return image
    }
}
