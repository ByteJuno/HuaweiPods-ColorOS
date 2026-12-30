package moe.chenxy.huaweipods.pods

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HuaweiDualDeviceControllerTest {
    @Test
    fun `lock writes require a connected target and the correct owner`() {
        val policy = HuaweiDualDeviceController
        val id = "11:22:33:44:55:66"
        val target = HuaweiDualDeviceEntry(id, "Phone", connected = true)
        val none = HuaweiConnectionLockState(null, false)
        val own = HuaweiConnectionLockState(id, true)
        val other = HuaweiConnectionLockState("11:22:33:44:55:67", true)
        val ready = HuaweiDualDeviceSnapshot(listOf(target), none)
        assertTrue(policy.canChangeLock(id, true, ready))
        assertFalse(policy.canChangeLock(id, true, ready.copy(lockState = null)))
        assertFalse(policy.canChangeLock(id, true, ready.copy(lockState = other)))
        assertFalse(policy.canChangeLock(id, true, ready.copy(devices = listOf(target.copy(connected = false)))))
        assertFalse(policy.canChangeLock(id, false, ready.copy(lockState = other)))
        assertTrue(policy.canChangeLock(id, false, ready.copy(lockState = own)))
        assertFalse(policy.validLockTarget("00:00:00:00:00:00"))
        assertFalse(policy.validLockTarget("FF:FF:FF:FF:FF:FF"))
        assertFalse(policy.validLockTarget("02:00:00:00:00:00"))
        assertTrue(policy.confirmsLock(id, false, none))
        assertTrue(policy.confirmsLock(id, false, own.copy(locked = false)))
        assertFalse(policy.confirmsLock(id, false, other))
        assertFalse(policy.confirmsLock(id, false, other.copy(locked = false)))
        assertFalse(policy.confirmsLock(id, true, other))
        assertTrue(policy.confirmsLock(id, true, own))
    }

    @Test
    fun `query packets match expected framing and CRC16`() {
        assertArrayEquals(
            hex("5A0008002B3101000D0100AEEE"),
            HuaweiDualDeviceController.dualDeviceListQueryPacket(),
        )
        assertArrayEquals(
            hex("5A0005002B360900FDD5"),
            HuaweiDualDeviceController.connectionLockStateQueryPacket(),
        )
        assertArrayEquals(
            hex("5A0007002B250100020078CA"),
            HuaweiWearDetectionController.liveInEarQueryPacket(HuaweiDeviceRoute.HUAWEI_FREECLIP2),
        )
    }

    @Test
    fun `builds 16-byte 2B33 lock and unlock packets with valid CRC16`() {
        val lockPkt = HuaweiDualDeviceController.buildConnectionLockPacket("aa:bb:cc:dd:ee:ff", lock = true)
        val unlockPkt = HuaweiDualDeviceController.buildConnectionLockPacket("AA:BB:CC:DD:EE:FF", lock = false)
        assertNotNull(lockPkt)
        assertNotNull(unlockPkt)
        assertEquals(16, lockPkt!!.size)
        assertEquals(16, unlockPkt!!.size)
        assertArrayEquals(frameWithCrc("5A000B002B330806AABBCCDDEEFF"), lockPkt)
        assertArrayEquals(frameWithCrc("5A000B002B330906AABBCCDDEEFF"), unlockPkt)

        assertNull(HuaweiDualDeviceController.buildConnectionLockPacket("00:00:00:00:00:00", lock = true))
        assertNotNull(HuaweiDualDeviceController.buildConnectionLockPacket("00:00:00:00:00:00", lock = false))
        assertNull(HuaweiDualDeviceController.buildConnectionLockPacket("invalid", lock = true))
    }

    @Test
    fun `parses 2B31 device list and rejects corrupt CRC`() {
        val stream = hex(
            "5A0029002B310201040301030406AABBCCDDEEFF050101060101070100080101" +
                "090750484F4E452D410A01014729" +
                "5A0029002B310201040301020406112233445566050100060104070100080101" +
                "090750484F4E452D420A01014F90",
        )
        val devices = HuaweiDualDeviceController.parseDualDevices(stream)
        assertEquals(2, devices.size)
        assertEquals("AA:BB:CC:DD:EE:FF", devices[0].deviceId)
        assertEquals("PHONE-A", devices[0].name)
        assertTrue(devices[0].connected)
        assertEquals("11:22:33:44:55:66", devices[1].deviceId)
        assertEquals("PHONE-B", devices[1].name)
        assertFalse(devices[1].connected)

        val corrupted = stream.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertEquals(1, HuaweiDualDeviceController.parseDualDevices(corrupted).size)
    }

    @Test
    fun `parses 2B36 lock state frames and ignores bad CRC or unknown flags`() {
        val locked = frameWithCrc("5A000C002B36090711223344556601")
        val unlocked = frameWithCrc("5A000C002B36090711223344556600")
        val emptyUnlocked = frameWithCrc("5A0006002B36090100")
        val zeroLocked = frameWithCrc("5A000C002B36090700000000000001")
        val badFlag = frameWithCrc("5A000C002B36090711223344556602")
        val badCrc = locked.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 0xFF).toByte() }

        assertEquals(
            HuaweiConnectionLockState("11:22:33:44:55:66", locked = true),
            HuaweiDualDeviceController.parseConnectionLockState(locked),
        )
        assertEquals(
            HuaweiConnectionLockState("11:22:33:44:55:66", locked = false),
            HuaweiDualDeviceController.parseConnectionLockState(unlocked),
        )
        assertEquals(
            HuaweiConnectionLockState(null, locked = false),
            HuaweiDualDeviceController.parseConnectionLockState(emptyUnlocked),
        )
        assertEquals(
            HuaweiConnectionLockState(null, locked = false),
            HuaweiDualDeviceController.parseConnectionLockState(zeroLocked),
        )
        assertNull(HuaweiDualDeviceController.parseConnectionLockState(badFlag))
        assertNull(HuaweiDualDeviceController.parseConnectionLockState(badCrc))
        assertEquals(
            HuaweiConnectionLockState("11:22:33:44:55:66", locked = false),
            HuaweiDualDeviceController.parseConnectionLockState(locked + badFlag + unlocked),
        )
    }

    @Test
    fun `detects local versus remote lock across normal reversed dummy MAC and name fallback`() {
        val phoneMac = "AA:BB:CC:DD:EE:FF"
        val reversedMac = "FF:EE:DD:CC:BB:AA"
        val pcMac = "11:22:33:44:55:66"
        val devices = listOf(
            HuaweiDualDeviceEntry(phoneMac, "OnePlus 13", connected = true),
            HuaweiDualDeviceEntry(pcMac, "Work PC", connected = true),
        )

        assertTrue(HuaweiDualDeviceController.isLocalBluetoothAddress(phoneMac, phoneMac))
        assertTrue(HuaweiDualDeviceController.isLocalBluetoothAddress(reversedMac, phoneMac))
        assertFalse(HuaweiDualDeviceController.isLocalBluetoothAddress(pcMac, phoneMac))
        assertFalse(HuaweiDualDeviceController.isLocalBluetoothAddress("02:00:00:00:00:00", "02:00:00:00:00:00"))

        assertFalse(
            HuaweiDualDeviceController.isLockedToOtherDevice(
                HuaweiConnectionLockState(phoneMac, locked = true),
                phoneMac,
                devices,
            ),
        )
        assertFalse(
            HuaweiDualDeviceController.isLockedToOtherDevice(
                HuaweiConnectionLockState(reversedMac, locked = true),
                phoneMac,
                devices,
            ),
        )
        assertTrue(
            HuaweiDualDeviceController.isLockedToOtherDevice(
                HuaweiConnectionLockState(pcMac, locked = true),
                phoneMac,
                devices,
            ),
        )
        assertFalse(
            HuaweiDualDeviceController.isLockedToOtherDevice(
                HuaweiConnectionLockState(pcMac, locked = false),
                phoneMac,
                devices,
            ),
        )
        // Dummy local MAC falls back to unique device name comparison.
        assertTrue(
            HuaweiDualDeviceController.isLockedToOtherDevice(
                HuaweiConnectionLockState(pcMac, locked = true),
                "02:00:00:00:00:00",
                devices,
                localDeviceName = "OnePlus 13",
            ),
        )
        assertFalse(
            HuaweiDualDeviceController.isLockedToOtherDevice(
                HuaweiConnectionLockState(phoneMac, locked = true),
                "02:00:00:00:00:00",
                devices,
                localDeviceName = "OnePlus 13",
            ),
        )
        // Fail-safe when neither local MAC nor local name can identify the host.
        assertFalse(
            HuaweiDualDeviceController.isLockedToOtherDevice(
                HuaweiConnectionLockState(pcMac, locked = true),
                "02:00:00:00:00:00",
                devices,
                localDeviceName = null,
            ),
        )

        val annotated = HuaweiDualDeviceController.annotateDevices(
            devices,
            HuaweiConnectionLockState(pcMac, locked = true),
            phoneMac,
        )
        assertTrue(annotated[0].isLocalDevice)
        assertFalse(annotated[0].isLocked)
        assertFalse(annotated[1].isLocalDevice)
        assertTrue(annotated[1].isLocked)
    }

    private fun frameWithCrc(withoutCrc: String): ByteArray {
        val payload = hex(withoutCrc)
        var crc = 0
        payload.forEach { byte ->
            crc = crc xor ((byte.toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) (crc shl 1) xor 0x1021 else crc shl 1
                crc = crc and 0xFFFF
            }
        }
        return payload + byteArrayOf((crc shr 8).toByte(), crc.toByte())
    }

    private fun hex(value: String): ByteArray = value.chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()
}
