/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.compress

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageCompressorAlgoTest {

    @Test
    fun computeTargetDimensionsPreservesAspectRatio() {
        assertEquals(1280 to 720, ImageCompressor.computeTargetDimensions(3840, 2160, 1280))
        assertEquals(720 to 1280, ImageCompressor.computeTargetDimensions(1440, 2560, 1280))
        assertEquals(800 to 600, ImageCompressor.computeTargetDimensions(800, 600, 1280))
    }

    @Test
    fun computeInSampleSizeSelectsPowerOfTwo() {
        assertEquals(1, ImageCompressor.computeInSampleSize(1200, 900, 1280))
        assertEquals(2, ImageCompressor.computeInSampleSize(3000, 2000, 1280))
        assertEquals(4, ImageCompressor.computeInSampleSize(6000, 4000, 1280))
    }

    @Test
    fun detectsAnimatedMagicHeaders() {
        val gif89a = "GIF89a0123456789".toByteArray(Charsets.US_ASCII)
        assertTrue(ImageCompressor.isAnimatedBytes(gif89a))

        val animatedWebp = ByteArray(24)
        "RIFF".toByteArray().copyInto(animatedWebp, 0)
        "WEBP".toByteArray().copyInto(animatedWebp, 8)
        "VP8X".toByteArray().copyInto(animatedWebp, 12)
        animatedWebp[20] = 0x02 // animation bit
        assertTrue(ImageCompressor.isAnimatedBytes(animatedWebp))

        val staticWebp = animatedWebp.copyOf().also { it[20] = 0x00 }
        assertFalse(ImageCompressor.isAnimatedBytes(staticWebp))

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0, 1)
        assertFalse(ImageCompressor.isAnimatedBytes(jpeg))
    }

    @Test
    fun md5HexMatchesKnownDigest() {
        assertEquals("5d41402abc4b2a76b9719d911017c592", ImageCompressor.md5HexLower("hello".toByteArray()))
    }
}
