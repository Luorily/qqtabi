/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.compress

import io.github.luorily.qqtabi.config.TabiConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PicElementRewriterTest {

    private class FakePicElement(
        var picSubType: Int = 0,
        var picType: Int = 1001,
        var sourcePath: String = "",
        var picWidth: Int = 4000,
        var picHeight: Int = 3000,
        var fileSize: Long = 5_000_000L,
        var thumbFileSize: Int = 200_000,
        var md5HexStr: String = "ABCDEF0123456789ABCDEF0123456789",
        var originImageMd5: String = "ABCDEF0123456789ABCDEF0123456789",
        var fileName: String = "ABCDEF0123456789ABCDEF0123456789.png",
        var original: Boolean = false,
        var thumbPath: MutableMap<Int, String> = mutableMapOf(0 to "/old/thumb.jpg", 720 to "/old/thumb_720.jpg"),
    )

    private class FakeMsgElement(val picElement: FakePicElement?)

    @Test
    fun rewritesStandardPhotoAndSkipsEmoji() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "qqtabi_test_${System.nanoTime()}").apply { mkdirs() }
        val outImg = File(tmpDir, "compressed.jpg").apply { writeBytes(ByteArray(64_000)) }
        try {
            val photo = FakePicElement(picSubType = 0, sourcePath = "/sdcard/DCIM/a.png")
            val emoji = FakePicElement(picSubType = 1, sourcePath = "/sdcard/emoji/b.png")
            val elements = listOf(FakeMsgElement(photo), FakeMsgElement(emoji))

            val summary = PicElementRewriter.rewriteElements(
                elements = elements,
                cacheBaseDir = tmpDir,
                spec = TabiConfig.DEFAULT.compressSpec(),
                compressor = { _, _, _ ->
                    ImageCompressor.Result.Compressed(
                        outputFile = outImg,
                        width = 1280,
                        height = 960,
                        sizeBytes = 64_000L,
                        md5HexLower = "00112233445566778899aabbccddeeff",
                        originalBytes = 5_000_000L,
                    )
                },
            )

            assertEquals(1, summary.rewrittenCount)
            assertEquals(5_000_000L - 64_000L, summary.savedBytes)
            assertEquals(outImg.absolutePath, photo.sourcePath)
            assertEquals(1280, photo.picWidth)
            assertEquals(960, photo.picHeight)
            assertEquals(64_000L, photo.fileSize)
            assertEquals(64_000, photo.thumbFileSize)
            assertEquals(1000, photo.picType)
            assertEquals("00112233445566778899AABBCCDDEEFF", photo.md5HexStr)
            assertEquals("00112233445566778899AABBCCDDEEFF", photo.originImageMd5)
            assertEquals("00112233445566778899AABBCCDDEEFF.jpg", photo.fileName)
            assertTrue(photo.original)
            assertEquals(outImg.absolutePath, photo.thumbPath[0])
            assertEquals(outImg.absolutePath, photo.thumbPath[720])

            // Emoji untouched
            assertEquals("/sdcard/emoji/b.png", emoji.sourcePath)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun keepsZeroThumbSizeAndPreservesOriginMd5WhenNonOriginal() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "qqtabi_test_nonorig_${System.nanoTime()}").apply { mkdirs() }
        val outImg = File(tmpDir, "compressed.jpg").apply { writeBytes(ByteArray(14_406)) }
        try {
            val photo = FakePicElement(
                picSubType = 0,
                picType = 1000,
                sourcePath = "/sdcard/DCIM/a.jpg",
                thumbFileSize = 0,
                md5HexStr = "6a5a976f53278530d28ba0acd3a9d059",
                originImageMd5 = "26ABB1E7F39AC19944E5061C49A757F8",
                original = false,
            )
            val spec = TabiConfig.DEFAULT.copy(bypassQqRecompress = false).compressSpec()
            PicElementRewriter.rewriteElements(
                elements = listOf(FakeMsgElement(photo)),
                cacheBaseDir = tmpDir,
                spec = spec,
                compressor = { _, _, _ ->
                    ImageCompressor.Result.Compressed(
                        outputFile = outImg,
                        width = 582,
                        height = 1280,
                        sizeBytes = 14_406L,
                        md5HexLower = "3bd6b56197723dd0a83a53cc07a43cfd",
                        originalBytes = 24_117L,
                    )
                },
            )
            assertEquals(0, photo.thumbFileSize)
            assertEquals("3bd6b56197723dd0a83a53cc07a43cfd", photo.md5HexStr)
            assertEquals("26ABB1E7F39AC19944E5061C49A757F8", photo.originImageMd5)
            assertEquals(false, photo.original)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun copiesIntoQqOwnedNtDataOriDirWhenSourceIsInsideNtData() {
        val tmpRoot = File(System.getProperty("java.io.tmpdir"), "qqtabi_nt_${System.nanoTime()}")
        val oriDir = File(tmpRoot, "com.tencent.mobileqq/nt_data/Pic/2026-12/Ori").apply { mkdirs() }
        val srcFile = File(oriDir, "oldmd5.png").apply { writeBytes(ByteArray(2048)) }
        val cacheDir = File(tmpRoot, "cache").apply { mkdirs() }
        val compressed = File(cacheDir, "tabi_1.jpg").apply { writeBytes(ByteArray(512)) }
        try {
            val placed = PicElementRewriter.placeCanonicalOutputIfQqOwned(
                srcFile = srcFile,
                compressedFile = compressed,
                md5Lower = "00112233445566778899aabbccddeeff",
            )
            assertEquals(File(oriDir, "00112233445566778899aabbccddeeff.jpg").absolutePath, placed.absolutePath)
            assertTrue(placed.isFile)
            assertEquals(512L, placed.length())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }
}
