package moe.chenxy.huaweipods.hook

import java.io.ByteArrayOutputStream
import moe.chenxy.huaweipods.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorOsAccessoryFrameworkHookTest {
    @Suppress("unused", "UNUSED_PARAMETER")
    class FakeDialogActivity {
        fun h(other: FakeDialogActivity) = Unit

        companion object {
            @JvmStatic
            fun g(activity: FakeDialogActivity) = Unit

            @JvmStatic
            fun check(activity: FakeDialogActivity): Boolean = true
        }
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    class AmbiguousDialogActivity {
        companion object {
            @JvmStatic
            fun g(activity: AmbiguousDialogActivity) = Unit

            @JvmStatic
            fun h(activity: AmbiguousDialogActivity) = Unit
        }
    }

    @Test
    fun `finds the renamed static finish method by signature`() {
        assertEquals(
            "g",
            ColorOsAccessoryFrameworkHook.findPopupFinishMethod(FakeDialogActivity::class.java).name,
        )
    }

    @Test(expected = NoSuchMethodException::class)
    fun `refuses to guess between multiple finish candidates`() {
        ColorOsAccessoryFrameworkHook.findPopupFinishMethod(AmbiguousDialogActivity::class.java)
    }

    @Test
    fun `popup marker carries cached image and model fallback drawable`() {
        val marker = ColorOsAccessoryPopupBridge.popupMarkerPackageName(
            "freebuds5_box.png",
            "img_freebuds5_box",
        )

        assertEquals("${BuildConfig.APPLICATION_ID}|freebuds5_box.png|img_freebuds5_box", marker)
        assertTrue(ColorOsAccessoryPopupBridge.isHuaweiPodsMarker(marker))
        assertEquals("freebuds5_box.png", ColorOsAccessoryPopupBridge.popupImageFileNameFromMarker(marker))
        assertEquals("img_freebuds5_box", ColorOsAccessoryPopupBridge.popupFallbackDrawableFromMarker(marker))
    }

    @Test
    fun `popup marker keeps the fallback drawable without a cached image`() {
        val marker = ColorOsAccessoryPopupBridge.popupMarkerPackageName(null, "img_box")

        assertNull(ColorOsAccessoryPopupBridge.popupImageFileNameFromMarker(marker))
        assertEquals("img_box", ColorOsAccessoryPopupBridge.popupFallbackDrawableFromMarker(marker))
    }

    @Test
    fun `popup marker rejects unsafe drawable names and foreign packages`() {
        val marker = ColorOsAccessoryPopupBridge.popupMarkerPackageName("box.png", "../raw/secret")

        assertNull(ColorOsAccessoryPopupBridge.popupFallbackDrawableFromMarker(marker))
        assertFalse(ColorOsAccessoryPopupBridge.isHuaweiPodsMarker("com.oplus.melody|box.png"))
        assertFalse(ColorOsAccessoryPopupBridge.isHuaweiPodsMarker(null))
    }

    @Test
    fun `parses obfuscated BaseViewData protobuf wire bytes for plugin package and title`() {
        val marker = ColorOsAccessoryPopupBridge.popupMarkerPackageName(
            "30_A9_98_CB_C4_54_00014B_13_box.png",
            "img_box",
        )
        val pluginBytes = protoMessage {
            writeString(1, marker)
            writeString(2, "notif_title")
            writeVarintField(5, 1L)
            writeString(4, "HUAWEI FreeClip")
        }
        val baseBytes = protoMessage {
            writeString(1, "ble-tag")
            writeVarintField(2, 13L)
            writeBytesField(4, pluginBytes)
        }

        val card = ColorOsAccessoryFrameworkHook.parsePopupCardFromBaseViewData(baseBytes)

        assertEquals(ColorOsAccessoryFrameworkHook.PopupCard(marker, "HUAWEI FreeClip"), card)
    }

    @Test
    fun `returns null when BaseViewData omits pluginViewData`() {
        val baseBytes = protoMessage {
            writeString(1, "ble-tag")
            writeVarintField(2, 7L)
        }

        assertNull(ColorOsAccessoryFrameworkHook.parsePopupCardFromBaseViewData(baseBytes))
    }

    @Test
    fun `returns null for truncated or corrupt BaseViewData wire bytes`() {
        val truncatedLengthField = byteArrayOf(
            ((4 shl 3) or 2).toByte(),
            10,
            0x0a,
            0x01,
        )
        val truncatedVarint = byteArrayOf(
            ((2 shl 3) or 0).toByte(),
            0x80.toByte(),
        )

        assertNull(ColorOsAccessoryFrameworkHook.parsePopupCardFromBaseViewData(truncatedLengthField))
        assertNull(ColorOsAccessoryFrameworkHook.parsePopupCardFromBaseViewData(truncatedVarint))
    }

    private fun protoMessage(block: ProtoWriter.() -> Unit): ByteArray =
        ProtoWriter().apply(block).toByteArray()

    private class ProtoWriter {
        private val out = ByteArrayOutputStream()

        fun writeVarintField(fieldNumber: Int, value: Long) {
            writeVarint(((fieldNumber shl 3) or 0).toLong())
            writeVarint(value)
        }

        fun writeString(fieldNumber: Int, value: String) {
            writeBytesField(fieldNumber, value.toByteArray(Charsets.UTF_8))
        }

        fun writeBytesField(fieldNumber: Int, payload: ByteArray) {
            writeVarint(((fieldNumber shl 3) or 2).toLong())
            writeVarint(payload.size.toLong())
            out.write(payload)
        }

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun writeVarint(raw: Long) {
            var v = raw
            while ((v and 0x7FL.inv()) != 0L) {
                out.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
            out.write(v.toInt() and 0x7F)
        }
    }
}
