package com.aharou.feature.agent.domain.tool.file

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageOriginalMimeTest {
    @Test
    fun acceptsOnlyProviderSupportedOriginalImageMimes() {
        assertTrue(ImageCompressor.supportsOriginalMime("image/jpeg"))
        assertTrue(ImageCompressor.supportsOriginalMime("image/png"))
        assertTrue(ImageCompressor.supportsOriginalMime("image/webp"))
        assertTrue(ImageCompressor.supportsOriginalMime("image/gif"))
        assertFalse(ImageCompressor.supportsOriginalMime("image/bmp"))
    }

    @Test
    fun capsOriginalImageByteCountAtFourMiB() {
        assertFalse(ImageCompressor.originalSizeWithinLimit(0))
        assertTrue(ImageCompressor.originalSizeWithinLimit(1))
        assertTrue(ImageCompressor.originalSizeWithinLimit(4L * 1024 * 1024))
        assertFalse(ImageCompressor.originalSizeWithinLimit(4L * 1024 * 1024 + 1))
    }
}
