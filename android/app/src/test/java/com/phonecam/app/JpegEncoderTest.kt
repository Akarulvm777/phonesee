package com.phonecam.app

import android.graphics.Rect
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import androidx.camera.core.impl.TagBundle
import androidx.camera.core.impl.utils.ExifData
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.ByteBuffer

/** Feeds the encoder YUV frames laid out the way real phones deliver them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class JpegEncoderTest {

    private class Plane(private val buf: ByteBuffer, private val row: Int, private val pix: Int) : ImageProxy.PlaneProxy {
        override fun getRowStride() = row
        override fun getPixelStride() = pix
        override fun getBuffer(): ByteBuffer = buf.duplicate().also { it.rewind() }
    }

    private class Frame(private val w: Int, private val h: Int, private val planes: Array<ImageProxy.PlaneProxy>) : ImageProxy {
        override fun close() {}
        override fun getCropRect() = Rect(0, 0, w, h)
        override fun setCropRect(rect: Rect?) {}
        override fun getFormat() = android.graphics.ImageFormat.YUV_420_888
        override fun getHeight() = h
        override fun getWidth() = w
        override fun getPlanes() = planes
        override fun getImageInfo(): ImageInfo = object : ImageInfo {
            override fun getTagBundle(): TagBundle = TagBundle.emptyBundle()
            override fun getTimestamp() = 0L
            override fun getRotationDegrees() = 0
            override fun getSensorToBufferTransformMatrix() = android.graphics.Matrix()
            override fun populateExifData(exifBuilder: ExifData.Builder) {}
        }
        override fun getImage(): android.media.Image? = null
    }

    /** Y = 16*(x%8), U = 100+r, V = 200-r so every byte position is checkable. */
    private fun frame(w: Int, h: Int, yRow: Int, uvRow: Int, semiPlanar: Boolean): Frame {
        val y = ByteBuffer.allocateDirect(yRow * (h - 1) + w)
        for (r in 0 until h) for (c in 0 until w) y.put(r * yRow + c, (16 * (c % 8)).toByte())
        val ch = h / 2; val cw = w / 2
        return if (semiPlanar) {
            // one interleaved VUVU buffer; U plane = same memory shifted by one (like most phones)
            val size = uvRow * (ch - 1) + w
            val vu = ByteBuffer.allocateDirect(size + 1)
            for (r in 0 until ch) for (c in 0 until cw) {
                vu.put(r * uvRow + 2 * c, (200 - r).toByte()); vu.put(r * uvRow + 2 * c + 1, (100 + r).toByte())
            }
            val v = vu.duplicate().also { it.position(0); it.limit(size - 1) }.slice()
            val u = vu.duplicate().also { it.position(1); it.limit(size) }.slice()
            Frame(w, h, arrayOf(Plane(y, yRow, 1), Plane(u, uvRow, 2), Plane(v, uvRow, 2)))
        } else {
            val u = ByteBuffer.allocateDirect(uvRow * (ch - 1) + cw)
            val v = ByteBuffer.allocateDirect(uvRow * (ch - 1) + cw)
            for (r in 0 until ch) for (c in 0 until cw) { u.put(r * uvRow + c, (100 + r).toByte()); v.put(r * uvRow + c, (200 - r).toByte()) }
            Frame(w, h, arrayOf(Plane(y, yRow, 1), Plane(u, uvRow, 1), Plane(v, uvRow, 1)))
        }
    }

    private fun expected(w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h * 3 / 2); var p = 0
        for (r in 0 until h) for (c in 0 until w) out[p++] = (16 * (c % 8)).toByte()
        for (r in 0 until h / 2) for (c in 0 until w / 2) { out[p++] = (200 - r).toByte(); out[p++] = (100 + r).toByte() }
        return out
    }

    private fun check(w: Int, h: Int, yRow: Int, uvRow: Int, semi: Boolean) {
        val enc = JpegEncoder()
        val dst = ByteArray(w * h * 3 / 2)
        enc.toNv21(frame(w, h, yRow, uvRow, semi), w, h, dst)
        assertArrayEquals("w=$w h=$h yRow=$yRow uvRow=$uvRow semi=$semi", expected(w, h), dst)
        // Robolectric's YuvImage returns no bytes, so only check encode() runs; the platform JPEG
        // encoder itself is exercised on real phones.
        enc.encode(frame(w, h, yRow, uvRow, semi), 85)
    }

    @Test fun semiPlanarTight() = check(64, 48, 64, 64, true)
    @Test fun semiPlanarPaddedRows() = check(1280, 720, 1344, 1344, true)     // typical stride padding
    @Test fun semiPlanar1080p() = check(1920, 1080, 1920, 1920, true)
    @Test fun planarTight() = check(64, 48, 64, 32, false)
    @Test fun planarPadded() = check(640, 480, 704, 352, false)
}
