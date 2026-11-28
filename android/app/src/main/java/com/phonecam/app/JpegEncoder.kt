package com.phonecam.app

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

/** Converts a CameraX YUV_420_888 frame to JPEG using the platform's native encoder. */
class JpegEncoder {
    private var nv21 = ByteArray(0)
    private val out = ByteArrayOutputStream(1 shl 20)

    fun encode(image: ImageProxy, quality: Int): ByteArray {
        val w = image.width
        val h = image.height
        val size = w * h * 3 / 2
        if (nv21.size != size) nv21 = ByteArray(size)
        toNv21(image, w, h, nv21)
        out.reset()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, out)
        return out.toByteArray()
    }

    internal fun toNv21(image: ImageProxy, w: Int, h: Int, dst: ByteArray) {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        // Luma
        val yBuf = yPlane.buffer
        val yRow = yPlane.rowStride
        var pos = 0
        if (yRow == w) {
            yBuf.position(0)
            yBuf.get(dst, 0, w * h)
            pos = w * h
        } else {
            for (r in 0 until h) {
                yBuf.position(r * yRow)
                yBuf.get(dst, pos, w)
                pos += w
            }
        }

        // Chroma, interleaved as V,U (NV21)
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uvRow = vPlane.rowStride
        val uvPix = vPlane.pixelStride
        val ch = h / 2
        val cw = w / 2
        if (uvPix == 2) {
            // Semi-planar (most phones): the V plane already holds V,U,V,U...
            for (r in 0 until ch) {
                val start = r * uvRow
                vBuf.position(start)
                val n = minOf(w, vBuf.remaining())
                vBuf.get(dst, pos, n)
                if (n < w) dst[pos + w - 1] = uBuf.get(start + w - 2)
                pos += w
            }
        } else {
            for (r in 0 until ch) {
                val rowStart = r * uvRow
                for (c in 0 until cw) {
                    val i = rowStart + c * uvPix
                    dst[pos++] = vBuf.get(i)
                    dst[pos++] = uBuf.get(i)
                }
            }
        }
    }
}
