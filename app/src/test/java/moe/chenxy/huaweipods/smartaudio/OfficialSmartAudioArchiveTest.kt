package moe.chenxy.huaweipods.smartaudio

import java.io.File
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfficialSmartAudioArchiveTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `extracts a validated main image without inventing side images`() {
        val archive = zipOf(
            "000027_00/iv_device_logo.png" to validPng,
            "000027_00/readme.txt" to "official".toByteArray(),
        )
        val extracted = OfficialSmartAudioArchive.extract(
            archive,
            temporaryFolder.newFolder("out"),
        )

        assertTrue(extracted.box.isFile)
        assertEquals(validPng.toList(), extracted.box.readBytes().toList())
        assertNull(extracted.left)
        assertNull(extracted.right)
    }

    @Test
    fun `rejects traversal and malformed png files`() {
        assertThrows(IllegalArgumentException::class.java) {
            OfficialSmartAudioArchive.extract(
                zipOf("../iv_device_logo.png" to validPng),
                temporaryFolder.newFolder("traversal"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            OfficialSmartAudioArchive.extract(
                zipOf("iv_device_logo.png" to validPng.copyOfRange(0, validPng.size - 1)),
                temporaryFolder.newFolder("invalid"),
            )
        }
    }

    @Test
    fun `uses side images only as a complete pair`() {
        val oneSide = OfficialSmartAudioArchive.extract(
            zipOf(
                "iv_device_logo.png" to validPng,
                "find_left_icon.png" to validPng,
            ),
            temporaryFolder.newFolder("one-side"),
        )
        assertNull(oneSide.left)
        assertNull(oneSide.right)

        val pair = OfficialSmartAudioArchive.extract(
            zipOf(
                "iv_device_logo.png" to validPng,
                "find_left_icon.png" to validPng,
                "find_right_icon.png" to validPng,
            ),
            temporaryFolder.newFolder("pair"),
        )
        assertTrue(pair.left?.isFile == true)
        assertTrue(pair.right?.isFile == true)
    }

    @Test
    fun `extracts official connected ear images for all original Pro colors`() {
        listOf("00", "01", "02", "0F").forEach { subModelId ->
            val extracted = OfficialSmartAudioArchive.extract(
                zipOf(
                    "00003C_$subModelId/iv_device_logo.png" to validPng,
                    "00003C_$subModelId/ear_connected_left_ear.png" to validPng,
                    "00003C_$subModelId/ear_connected_right_ear.png" to validPng,
                ),
                temporaryFolder.newFolder("original-pro-$subModelId"),
            )
            assertTrue(extracted.box.isFile)
            assertTrue(extracted.left?.isFile == true)
            assertTrue(extracted.right?.isFile == true)
        }
    }

    @Test
    fun `extracts connection animations with both official dark loop names but ignores tutorials`() {
        val video = byteArrayOf(0, 0, 0, 16) + "ftypisom".toByteArray() + ByteArray(4)
        val extracted = OfficialSmartAudioArchive.extract(
            zipOf(
                "iv_device_logo.png" to validPng,
                "ear_detect_overlap.mp4" to video,
                "ear_connected_success_overlap_repeat_dark.mp4" to video,
                "ear_connected_success_overlap.mp4" to video,
                "gesture_wear.mp4" to video,
            ),
            temporaryFolder.newFolder("animations"),
            includeAnimations = true,
        )
        assertEquals(setOf("opening", "loop_dark"), extracted.animations.keys)
        assertEquals(video.toList(), extracted.animations.getValue("opening").readBytes().toList())

        val legacyDark = OfficialSmartAudioArchive.extract(
            zipOf("iv_device_logo.png" to validPng, "ear_connected_success_overlap_dark_repeat.mp4" to video),
            temporaryFolder.newFolder("legacy-dark"),
            includeAnimations = true,
        )
        assertEquals(setOf("loop_dark"), legacyDark.animations.keys)
    }

    @Test
    fun `corrupt optional animation preserves the valid main image`() {
        val extracted = OfficialSmartAudioArchive.extract(
            zipOf("iv_device_logo.png" to validPng, "ear_detect_overlap.mp4" to ByteArray(32)),
            temporaryFolder.newFolder("corrupt-video"),
            includeAnimations = true,
        )
        assertTrue(extracted.box.isFile)
        assertTrue(extracted.animations.isEmpty())
    }

    @Test
    fun `extracts unprefixed Eyewear 2 animation filenames and prefers ear prefixed ones`() {
        val video = byteArrayOf(0, 0, 0, 16) + "ftypisom".toByteArray() + ByteArray(4)
        val eyewear2 = OfficialSmartAudioArchive.extract(
            zipOf(
                "iv_device_logo.png" to validPng,
                "detect_overlap.mp4" to video,
                "detect_overlap_dark.mp4" to video,
                "connected_success_overlap_repeat.mp4" to video,
                "connected_success_overlap_repeat_dark.mp4" to video,
            ),
            temporaryFolder.newFolder("eyewear2"),
            includeAnimations = true,
        )
        assertEquals(setOf("opening", "opening_dark", "loop", "loop_dark"), eyewear2.animations.keys)

        val prefixed = OfficialSmartAudioArchive.extract(
            zipOf(
                "iv_device_logo.png" to validPng,
                "ear_detect_overlap.mp4" to video,
                "detect_overlap.mp4" to ByteArray(32),
            ),
            temporaryFolder.newFolder("prefer-ear"),
            includeAnimations = true,
        )
        assertEquals(setOf("opening"), prefixed.animations.keys)
    }

    @Test
    fun `connected popup selects seamless loop slot and respects dark opaque safety`() {
        val all = setOf("opening", "loop", "opening_dark", "loop_dark")
        assertEquals("loop", OfficialPodAnimationCache.selectConnectedSlot(all, transparent = true, dark = false))
        assertEquals("loop", OfficialPodAnimationCache.selectConnectedSlot(all, transparent = false, dark = false))
        assertEquals("loop_dark", OfficialPodAnimationCache.selectConnectedSlot(all, transparent = true, dark = true))
        assertEquals("loop_dark", OfficialPodAnimationCache.selectConnectedSlot(all, transparent = false, dark = true))

        val lightOnly = setOf("opening", "loop")
        assertEquals("loop", OfficialPodAnimationCache.selectConnectedSlot(lightOnly, transparent = true, dark = true))
        assertNull(OfficialPodAnimationCache.selectConnectedSlot(lightOnly, transparent = false, dark = true))

        val openingOnly = setOf("opening")
        assertEquals("opening", OfficialPodAnimationCache.selectConnectedSlot(openingOnly, transparent = true, dark = false))
        assertEquals("opening", OfficialPodAnimationCache.selectConnectedSlot(openingOnly, transparent = true, dark = true))
        assertNull(OfficialPodAnimationCache.selectConnectedSlot(openingOnly, transparent = false, dark = true))

        assertEquals(
            "opening_dark",
            OfficialPodAnimationCache.selectConnectedSlot(setOf("opening", "opening_dark"), transparent = false, dark = true),
        )
    }

    @Test
    fun `legacy full frame and modern alpha split videos use distinct formats`() {
        assertEquals(false, OfficialPodAnimationPolicy.isTransparent("000027"))
        assertEquals(false, OfficialPodAnimationPolicy.isTransparent("000159"))
        assertEquals(true, OfficialPodAnimationPolicy.isTransparent("000173"))
        assertEquals(true, OfficialPodAnimationPolicy.isTransparent("000153"))
        assertEquals(true, OfficialPodAnimationPolicy.isTransparent("000185"))
        assertEquals(true, OfficialPodAnimationPolicy.isTransparent("000187"))
        assertNull(OfficialPodAnimationPolicy.isTransparent("FFFFFF"))
    }

    private fun zipOf(vararg entries: Pair<String, ByteArray>): File {
        val file = temporaryFolder.newFile("archive-${System.nanoTime()}.zip")
        ZipOutputStream(file.outputStream()).use { output ->
            entries.forEach { (name, bytes) ->
                output.putNextEntry(ZipEntry(name))
                output.write(bytes)
                output.closeEntry()
            }
        }
        return file
    }

    private val validPng = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAAXNSR0IArs4c6QAAAARnQU1BAACxjwv8YQUAAAAJcEhZcwAADsMAAA7DAcdvqGQAAAANSURBVBhXY/jPwPAfAAUAAf+mXJtdAAAAAElFTkSuQmCC",
    )
}
