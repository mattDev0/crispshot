package dev.mattdev0.crispshot.media

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mattdev0.crispshot.policy.ScalePlan
import java.io.File
import java.io.FileOutputStream
import java.nio.IntBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs [Upscaler] with Android's real decoders and encoders. A colour-space mix-up (pixels converted
 * to sRGB but still tagged with the source's profile) only shows up here, not in the JVM tests.
 * The files stay in the app's cache directory so they can be inspected with `run-as`.
 */
@RunWith(AndroidJUnit4::class)
class UpscalerDeviceTest {
    private val dir = File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "upscaler-device-test",
    ).apply { mkdirs() }

    private val plan = ScalePlan(targetWidth = W * 2, targetHeight = H * 2, filter = false, factor = 2)

    @Test
    fun displayP3Png_keepsItsProfileAndExactValues() {
        val src = File(dir, "p3-src.png")
        val bitmap = rawBitmap(ColorSpace.get(ColorSpace.Named.DISPLAY_P3))
        FileOutputStream(src).use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        // Android writes a colour profile for a non-sRGB bitmap, as the screenshot app would.
        assertTrue(ScaledPngWriter.carriesColourSpace(ScaledPngWriter.extractAncillaryChunks(src)))

        val out = File(dir, "p3-out.png")
        Upscaler().upscaleToFile(src, out, plan, "image/png")

        val srcDecoded = decodeUnpremultiplied(src)
        val outDecoded = decodeUnpremultiplied(out)
        assertEquals(ColorSpace.get(ColorSpace.Named.DISPLAY_P3), srcDecoded.colorSpace)
        assertEquals(srcDecoded.colorSpace, outDecoded.colorSpace)
        assertEnlarged2x(rawPixels(srcDecoded), rawPixels(outDecoded))
    }

    @Test
    fun srgbPng_keepsExactValues() {
        val src = File(dir, "srgb-src.png")
        val bitmap = rawBitmap(ColorSpace.get(ColorSpace.Named.SRGB))
        FileOutputStream(src).use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }

        val out = File(dir, "srgb-out.png")
        Upscaler().upscaleToFile(src, out, plan, "image/png")

        val outDecoded = decodeUnpremultiplied(out)
        assertTrue(outDecoded.colorSpace!!.isSrgb)
        assertEnlarged2x(rawPixels(decodeUnpremultiplied(src)), rawPixels(outDecoded))
    }

    @Test
    fun translucentPng_keepsExactUnpremultipliedValues() {
        // Written with ScaledPngWriter at 1x so the file holds exactly these values, including
        // low alpha, where premultiplying and back again would round the colour away.
        val pixels = IntArray(W * H) { i ->
            val x = i % W
            val y = i / W
            val alpha = listOf(0, 1, 3, 17, 128, 254, 255)[(x + y) % 7]
            (alpha shl 24) or ((x * 4 and 0xFF) shl 16) or ((y * 5 and 0xFF) shl 8) or ((x + y) * 3 and 0xFF)
        }
        val src = File(dir, "alpha-src.png")
        FileOutputStream(src).use { out ->
            ScaledPngWriter.writeScaled(
                out = out,
                source = IntArrayPixelSource(W, H, hasAlpha = true, pixels = pixels),
                factor = 1,
                ancillaryChunks = listOf(PngChunk("sRGB", byteArrayOf(0))),
            )
        }

        val out = File(dir, "alpha-out.png")
        Upscaler().upscaleToFile(src, out, plan, "image/png")

        assertEnlarged2x(rawPixels(decodeUnpremultiplied(src)), rawPixels(decodeUnpremultiplied(out)))
    }

    @Test
    fun displayP3Jpeg_sharedAsPng_isConvertedToUntaggedSrgb() {
        // The share target sends any image through the PNG path. A JPEG has no PNG colour chunks to
        // copy, so the output must hold sRGB values and carry no profile.
        val src = File(dir, "p3-src.jpg")
        val bitmap = rawBitmap(ColorSpace.get(ColorSpace.Named.DISPLAY_P3))
        FileOutputStream(src).use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it)) }

        val out = File(dir, "p3-jpeg-out.png")
        Upscaler().upscaleToFile(src, out, plan, "image/png")

        assertFalse(ScaledPngWriter.carriesColourSpace(ScaledPngWriter.extractAncillaryChunks(out)))
        val srcDecoded = decodeUnpremultiplied(src)
        assertEquals(ColorSpace.get(ColorSpace.Named.DISPLAY_P3), srcDecoded.colorSpace)
        val outDecoded = decodeUnpremultiplied(out)
        assertTrue(outDecoded.colorSpace!!.isSrgb)
        assertEnlarged2x(srgbPixels(srcDecoded), srgbPixels(outDecoded))
    }

    /** An opaque bitmap in [space] holding a colourful gradient, stored without conversion. */
    private fun rawBitmap(space: ColorSpace): Bitmap {
        val raw = IntArray(W * H) { i ->
            val x = i % W
            val y = i / W
            // Memory order R, G, B, A, read as a little-endian int.
            (0xFF shl 24) or (((x + y) * 3 and 0xFF) shl 16) or ((y * 5 and 0xFF) shl 8) or (x * 4 and 0xFF)
        }
        return Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888, false, space).apply {
            copyPixelsFromBuffer(IntBuffer.wrap(raw))
        }
    }

    private fun decodeUnpremultiplied(file: File): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isUnpremultipliedRequired = true
        }

    /** The stored values, in the bitmap's own colour space. */
    private fun rawPixels(bitmap: Bitmap): IntArray {
        assertEquals(bitmap.width * 4, bitmap.rowBytes)
        return IntArray(bitmap.width * bitmap.height).also { bitmap.copyPixelsToBuffer(IntBuffer.wrap(it)) }
    }

    /** The values converted to sRGB. */
    private fun srgbPixels(bitmap: Bitmap): IntArray =
        IntArray(bitmap.width * bitmap.height).also {
            bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        }

    private fun assertEnlarged2x(src: IntArray, out: IntArray) {
        val outW = W * 2
        assertEquals(outW * H * 2, out.size)
        for (y in 0 until H * 2) {
            for (x in 0 until outW) {
                val expected = src[(y / 2) * W + x / 2]
                val actual = out[y * outW + x]
                if (expected != actual) {
                    fail("pixel ($x,$y): expected ${hex(expected)}, got ${hex(actual)}")
                }
            }
        }
    }

    private fun hex(v: Int) = "0x%08X".format(v)

    private companion object {
        const val W = 64
        const val H = 48
    }
}
