package moe.chenxy.huaweipods.pods

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProSettingTest {
    private val route = HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun originalProDistinguishesSidesEvenWithTheSupportedValuesList() {
        val left = hex("5A0016002B1701010002010A030B000102030405060708090A0244")
        val right = hex("5A0016002B1701010A0201FF030B000102030405060708090A05AD")
        assertEquals(0, ProSetting.LEFT.read(left))
        assertEquals(10, ProSetting.RIGHT.read(left))
        assertEquals(255, ProSetting.RIGHT.read(left + right))
        assertEquals(10, ProSetting.LEFT.read(right))
        assertArrayEquals(hex("5A0006002B160101009EEE"), ProSetting.LEFT.write(0))
        assertArrayEquals(hex("5A0006002B160201FFD94E"), ProSetting.RIGHT.write(255))
        assertNull(ProSetting.LEFT.read(left.copyOf(left.size - 1)))
        assertNull(ProSetting.RIGHT.read(right.apply { this[lastIndex] = 0 }))
        assertNull(ProSetting.LEFT.write(14))
    }

    @Test fun cycleIsSharedAndOnlyKnownPairsAreAccepted() {
        assertArrayEquals(hex("5A0007002B1901000200FF0F"), ProSetting.CYCLE.query())
        assertArrayEquals(hex("5A0006002B180101030CD7"), ProSetting.CYCLE.write(3))
        assertEquals(4, ProSetting.CYCLE.read(hex("5A0015002B19010104020104030A0102030405060708090A3295")))
        assertNull(ProSetting.CYCLE.read(hex("5A0009002B19010101020102877A")))
        assertNull(ProSetting.CYCLE.write(5))
        assertNull(ProSetting.resolve(HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO3, ProSetting.CYCLE.operation))
        assertNull(ProSetting.resolve(route, "original_pro_swipe"))
    }

    @Test fun switchesRequireTheMatchingReadbackNotJustAnAck() {
        val ack = hex("5A0009002B107F04000186A0729D")
        val wear = hex("5A0006002B11010100CFC3")
        val dual = hex("5A0006002B2F0101015151")
        assertNull(ProSetting.WEAR.read(ack))
        assertNull(ProSetting.DUAL.read(wear))
        assertArrayEquals(hex("5A0005002B110100772A"), ProSetting.WEAR.query())
        assertArrayEquals(hex("5A0005002B2F0100A98E"), ProSetting.DUAL.query())
        assertEquals(0, ProSetting.WEAR.read(ack + wear + dual))
        assertEquals(1, ProSetting.DUAL.read(dual))
        assertArrayEquals(hex("5A0006002B10010100B977"), ProSetting.WEAR.write(0))
        assertArrayEquals(hex("5A0006002B2E01010127E5"), ProSetting.DUAL.write(1))
        assertNull(ProSetting.DUAL.write(2))
    }

    @Test fun originalProUsesItsOwnAncMappingAndVoiceEnhancement() {
        val anc = NoiseControlMode.NOISE_CANCELLATION
        val ambient = NoiseControlMode.TRANSPARENCY
        assertEquals(listOf(3, 1, 0, 2), route.ancLevelOptions.map { it.protocolValue })
        assertArrayEquals(hex("5A0007002B0401020103D17F"), HuaweiAncPackets.mode(route, anc, 3))
        assertArrayEquals(hex("5A0007002B0401020201A46E"), HuaweiAncPackets.mode(route, ambient, 1))
        assertArrayEquals(hex("5A0007002B0401020202940D"), HuaweiAncPackets.mode(route, ambient, 2))
        assertEquals(0xFF, huaweiAncCommandSubMode(route, anc, 3, HuaweiAncState(NoiseControlMode.OFF)))
        assertEquals(1, huaweiAncCommandSubMode(route, ambient, 1, HuaweiAncState(ambient, 2)))
        assertEquals(HuaweiAncState(ambient, 1), HuaweiRfcommResponseParser.parseAncState(hex("5A0007002B2A010201020642")))
    }
}
