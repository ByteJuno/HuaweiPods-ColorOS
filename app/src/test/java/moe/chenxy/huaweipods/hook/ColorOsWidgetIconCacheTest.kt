package moe.chenxy.huaweipods.hook

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import moe.chenxy.huaweipods.config.EarphonePref
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorOsWidgetIconCacheTest {
    private val addr = "AA:BB:CC:DD:EE:01"
    private val otherAddr = "11:22:33:44:55:66"

    @Test
    fun `fileName and parseFileName roundtrip without query string`() {
        val rev = ColorOsWidgetIconSpec.revisionTag("b123-release", EarphonePref(addr, "FreeClip", imageRevision = 3L))
        val name = ColorOsWidgetIconSpec.fileName(addr, HuaweiDeviceRoute.HUAWEI_FREECLIP, rev)
        assertFalse(name.contains('?'))
        assertFalse(name.contains('='))
        assertTrue(name.startsWith("huaweipods_card_aabbccddee01_huawei_freeclip_"))
        assertTrue(name.endsWith(".png"))

        val parsed = ColorOsWidgetIconSpec.parseFileName(name)
        assertNotNull(parsed)
        assertEquals(addr, parsed!!.address)
        assertEquals(HuaweiDeviceRoute.HUAWEI_FREECLIP, parsed.route)
        assertEquals(rev, parsed.revisionHex)
        assertTrue(ColorOsWidgetIconSpec.isSeededFileName(name))
    }

    @Test
    fun `parseFileName rejects path traversal unsupported route and malformed names`() {
        listOf(
            null,
            "",
            "box",
            "../huaweipods_card_aabbccddee01_huawei_freeclip_01234567.png",
            "huaweipods_card_aabbccddee01_unsupported_01234567.png",
            "huaweipods_card_aabbccddee01_huawei_freeclip_01234567.png?v=1",
            "watch_icon_f1_r5.webp",
        ).forEach { candidate ->
            assertNull(candidate.toString(), ColorOsWidgetIconSpec.parseFileName(candidate))
        }
    }

    @Test
    fun `revisionTag changes when imageRevision or paths change`() {
        val base = EarphonePref(addr, "FreeClip", boxImagePath = "/a/1.png", imageRevision = 1L)
        val r1 = ColorOsWidgetIconSpec.revisionTag("b1", base)
        val r2 = ColorOsWidgetIconSpec.revisionTag("b1", base.copy(imageRevision = 2L))
        val r3 = ColorOsWidgetIconSpec.revisionTag("b2", base)
        assertNotEquals(r1, r2)
        assertNotEquals(r1, r3)
    }

    @Test
    fun `extractCandidateHostAuthority rejects fileprovider and module authority`() {
        val moduleAuth = "io.github.artifical0.huaweipods.coloros.podimages"
        assertEquals(
            "com.oplus.mydevices.quickappcards",
            ColorOsWidgetIconSpec.extractCandidateHostAuthority(
                "content://com.oplus.mydevices.quickappcards/abc.png",
                moduleAuth,
            ),
        )
        assertNull(
            ColorOsWidgetIconSpec.extractCandidateHostAuthority(
                "content://com.oplus.mydevices.fileprovider/device_image/abc.png",
                moduleAuth,
            ),
        )
        assertNull(
            ColorOsWidgetIconSpec.extractCandidateHostAuthority(
                "content://$moduleAuth/device/HUAWEI_FREECLIP/$addr",
                moduleAuth,
            ),
        )
        assertNull(ColorOsWidgetIconSpec.extractCandidateHostAuthority("https://example.com/a.png", moduleAuth))
    }

    @Test
    fun `isModuleIconUri recognizes module provider and seeded host file names`() {
        val moduleAuth = "io.github.artifical0.huaweipods.coloros.podimages"
        val rev = ColorOsWidgetIconSpec.revisionTag("b1", null)
        val fileName = ColorOsWidgetIconSpec.fileName(addr, HuaweiDeviceRoute.HUAWEI_FREEBUDS5, rev)
        assertTrue(ColorOsWidgetIconSpec.isModuleIconUri("content://$moduleAuth/device/HUAWEI_FREEBUDS5/$addr/$fileName", moduleAuth))
        assertTrue(ColorOsWidgetIconSpec.isModuleIconUri("content://com.oplus.mydevices.quickappcards/$fileName", moduleAuth))
        assertFalse(ColorOsWidgetIconSpec.isModuleIconUri("content://com.oplus.mydevices.quickappcards/host_other.png", moduleAuth))
        assertFalse(ColorOsWidgetIconSpec.isModuleIconUri(null, moduleAuth))
    }

    @Test
    fun `detectImageMimeType identifies webp png jpeg and falls back to png`() {
        val webp = "RIFF1234WEBP".toByteArray(Charsets.US_ASCII)
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 0)
        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val unknown = byteArrayOf(1, 2, 3, 4)

        assertEquals("image/webp", ColorOsWidgetIconSpec.detectImageMimeType(webp, webp.size))
        assertEquals("image/png", ColorOsWidgetIconSpec.detectImageMimeType(png, png.size))
        assertEquals("image/jpeg", ColorOsWidgetIconSpec.detectImageMimeType(jpg, jpg.size))
        assertEquals("image/png", ColorOsWidgetIconSpec.detectImageMimeType(unknown, unknown.size))
    }

    @Test
    fun `ensureSeeded writes atomically cleans old revisions for same mac only and supports fallback upgrade`() {
        val cacheDir = Files.createTempDirectory("widget-icon-cache-test").toFile()
        try {
            val cache = ColorOsWidgetIconCache()
            val dir = File(cacheDir, ColorOsWidgetIconSpec.HOST_IMAGE_DIR).apply { mkdirs() }
            val oldSameMac = File(dir, ColorOsWidgetIconSpec.fileName(addr, HuaweiDeviceRoute.HUAWEI_FREECLIP, "00000001"))
                .apply { writeBytes(byteArrayOf(1)) }
            val otherMac = File(dir, ColorOsWidgetIconSpec.fileName(otherAddr, HuaweiDeviceRoute.HUAWEI_FREECLIP, "00000001"))
                .apply { writeBytes(byteArrayOf(2)) }
            val hostOwn = File(dir, "native_host_image.png").apply { writeBytes(byteArrayOf(3)) }

            val fileName = ColorOsWidgetIconSpec.fileName(addr, HuaweiDeviceRoute.HUAWEI_FREECLIP, "00000002")
            // 1. Primary fails -> uses fallback, and schedules retry window after 30s because hasCustomOrCloudImage=true
            var primaryCalls = 0
            val seededFallback = cache.ensureSeeded(
                cacheDir = cacheDir,
                address = addr,
                route = HuaweiDeviceRoute.HUAWEI_FREECLIP,
                fileName = fileName,
                hasCustomOrCloudImage = true,
                openPrimary = {
                    primaryCalls++
                    null
                },
                openFallback = { ByteArrayInputStream(byteArrayOf(10, 20, 30)) },
                nowMs = 1_000L,
            )
            assertNotNull(seededFallback)
            assertTrue(seededFallback!!.isFile)
            assertEquals(listOf(10.toByte(), 20.toByte(), 30.toByte()), seededFallback.readBytes().toList())
            assertFalse(File(dir, "$fileName.tmp").exists())
            assertFalse("same mac old revision must be cleaned", oldSameMac.exists())
            assertTrue("other mac must stay untouched", otherMac.exists())
            assertTrue("host own file must stay untouched", hostOwn.exists())

            // 2. Within 30s retry window -> does not call primary again
            cache.ensureSeeded(
                cacheDir = cacheDir,
                address = addr,
                route = HuaweiDeviceRoute.HUAWEI_FREECLIP,
                fileName = fileName,
                hasCustomOrCloudImage = true,
                openPrimary = {
                    primaryCalls++
                    ByteArrayInputStream(byteArrayOf(99, 98))
                },
                openFallback = { null },
                nowMs = 10_000L,
            )
            assertEquals(1, primaryCalls)

            // 3. After 30s -> upgrades file from primary stream
            val upgraded = cache.ensureSeeded(
                cacheDir = cacheDir,
                address = addr,
                route = HuaweiDeviceRoute.HUAWEI_FREECLIP,
                fileName = fileName,
                hasCustomOrCloudImage = true,
                openPrimary = {
                    primaryCalls++
                    ByteArrayInputStream(byteArrayOf(99, 98, 97, 96))
                },
                openFallback = { null },
                nowMs = 32_000L,
            )
            assertEquals(2, primaryCalls)
            assertEquals(listOf(99.toByte(), 98.toByte(), 97.toByte(), 96.toByte()), upgraded!!.readBytes().toList())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `ensureSeeded applies 5s failure backoff when both primary and fallback fail and clear resets it`() {
        val cacheDir = Files.createTempDirectory("widget-icon-backoff-test").toFile()
        try {
            val cache = ColorOsWidgetIconCache()
            val fileName = ColorOsWidgetIconSpec.fileName(addr, HuaweiDeviceRoute.HUAWEI_FREECLIP, "00000003")
            var attempts = 0

            assertNull(
                cache.ensureSeeded(
                    cacheDir = cacheDir,
                    address = addr,
                    route = HuaweiDeviceRoute.HUAWEI_FREECLIP,
                    fileName = fileName,
                    hasCustomOrCloudImage = false,
                    openPrimary = {
                        attempts++
                        null
                    },
                    openFallback = { null },
                    nowMs = 1_000L,
                ),
            )
            assertEquals(1, attempts)

            // Within 5s backoff -> skipped
            assertNull(
                cache.ensureSeeded(
                    cacheDir = cacheDir,
                    address = addr,
                    route = HuaweiDeviceRoute.HUAWEI_FREECLIP,
                    fileName = fileName,
                    hasCustomOrCloudImage = false,
                    openPrimary = {
                        attempts++
                        ByteArrayInputStream(byteArrayOf(1, 2))
                    },
                    openFallback = { null },
                    nowMs = 3_000L,
                ),
            )
            assertEquals(1, attempts)

            // clear() resets backoff immediately
            cache.clear()
            val recovered = cache.ensureSeeded(
                cacheDir = cacheDir,
                address = addr,
                route = HuaweiDeviceRoute.HUAWEI_FREECLIP,
                fileName = fileName,
                hasCustomOrCloudImage = false,
                openPrimary = {
                    attempts++
                    ByteArrayInputStream(byteArrayOf(1, 2))
                },
                openFallback = { null },
                nowMs = 3_500L,
            )
            assertEquals(2, attempts)
            assertNotNull(recovered)
        } finally {
            cacheDir.deleteRecursively()
        }
    }
}
