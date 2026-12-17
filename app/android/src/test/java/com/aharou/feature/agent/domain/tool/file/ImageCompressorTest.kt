package com.aharou.feature.agent.domain.tool.file

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageCompressorTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun highEntropySmallTargetReturnsBoundedJpeg() {
        val source = temporaryFolder.newFile("noise.png")
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val targetBytes = 1024
        try {
            val random = Random(0)
            bitmap.setPixels(IntArray(16 * 16) { random.nextInt() or (0xff shl 24) }, 0, 16, 0, 0, 16, 16)
            source.outputStream().use {
                assertTrue(
                    "native PNG encode failed",
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                )
            }
            val lastQuality = ByteArrayOutputStream()
            assertTrue("native JPEG encode failed", bitmap.compress(Bitmap.CompressFormat.JPEG, 62, lastQuality))
            assertTrue("high-entropy fixture must exercise JPEG encoding", lastQuality.size() > 0)
        } finally {
            bitmap.recycle()
        }
        val sourceBitmap = requireNotNull(BitmapFactory.decodeFile(source.absolutePath))
        try {
            assertEquals(16, sourceBitmap.width)
            assertEquals(16, sourceBitmap.height)
        } finally {
            sourceBitmap.recycle()
        }

        val encoded = ImageCompressor.encodeToJpeg(source, 256, targetBytes)
        val bytes = Base64.decode(encoded.base64Data, Base64.DEFAULT)
        assertEquals(bytes.size.toLong(), encoded.encodedBytes)
        assertTrue("JPEG exceeds target $targetBytes bytes: ${bytes.size}", bytes.size <= targetBytes)
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(decoded.width, encoded.width)
            assertEquals(decoded.height, encoded.height)
            assertTrue(maxOf(decoded.width, decoded.height) <= 256)
        } finally {
            decoded.recycle()
        }
    }

    @Test
    fun malformedInputHasNoBoundsAndThrowsInsteadOfReturningBytes() {
        val source = temporaryFolder.newFile("malformed.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertNull(ImageCompressor.decodeBounds(source))
        try {
            ImageCompressor.encodeToJpeg(source, 1536, 512 * 1024)
            throw AssertionError("malformed image must be rejected")
        } catch (failure: IllegalArgumentException) {
            assertTrue(!failure.message.isNullOrBlank())
        }
    }
}
