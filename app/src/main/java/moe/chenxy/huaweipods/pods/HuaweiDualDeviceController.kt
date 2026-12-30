package moe.chenxy.huaweipods.pods

import java.nio.charset.StandardCharsets
import java.util.Locale

data class HuaweiDualDeviceEntry(
    val deviceId: String,
    val name: String,
    val connected: Boolean,
    val isLocalDevice: Boolean = false,
    val isLocked: Boolean = false,
)

data class HuaweiConnectionLockState(
    val deviceId: String?,
    val locked: Boolean,
)

data class HuaweiDualDeviceSnapshot(
    val devices: List<HuaweiDualDeviceEntry>,
    val lockState: HuaweiConnectionLockState?,
)

/**
 * Shared Huawei dual-device list (`2B31`) and connection-lock (`2B33` / `2B36`) codec.
 *
 * All frame parsers enforce strict CRC16-XMODEM validation and complete TLV boundaries.
 */
object HuaweiDualDeviceController {
    private const val HEADER_SIZE = 5
    private const val CHECKSUM_SIZE = 2
    private const val SERVICE_AUDIO = 0x2B
    private const val CMD_DUAL_DEVICE_LIST = 0x31
    private const val CMD_CONNECTION_LOCK_SET = 0x33
    private const val CMD_CONNECTION_LOCK_STATE = 0x36
    private const val ACTION_LOCK = 0x08
    private const val ACTION_UNLOCK = 0x09
    private const val FIELD_LOCK_STATE = 0x09
    private const val ZERO_MAC = "00:00:00:00:00:00"
    private const val DUMMY_ANDROID_MAC = "02:00:00:00:00:00"

    private val MAC_REGEX = Regex("^[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}$")
    private val DUAL_DEVICE_LIST_QUERY = hex("5A0008002B3101000D0100AEEE")
    private val CONNECTION_LOCK_STATE_QUERY = hex("5A0005002B360900FDD5")

    fun supportsConnectionLock(route: HuaweiDeviceRoute): Boolean =
        route == HuaweiDeviceRoute.HUAWEI_FREECLIP2

    fun dualDeviceListQueryPacket(): ByteArray = DUAL_DEVICE_LIST_QUERY.copyOf()

    fun connectionLockStateQueryPacket(): ByteArray = CONNECTION_LOCK_STATE_QUERY.copyOf()

    internal fun validLockTarget(id: String): Boolean =
        normalizeUsableLocalMac(id)?.let { it != "FF:FF:FF:FF:FF:FF" } == true

    internal fun canChangeLock(id: String, lock: Boolean, snapshot: HuaweiDualDeviceSnapshot): Boolean {
        val state = snapshot.lockState ?: return false
        if (!validLockTarget(id) || snapshot.devices.none { it.connected && it.deviceId.equals(id, true) }) {
            return false
        }
        return if (lock) !state.locked else state.locked && state.deviceId.equals(id, true)
    }

    internal fun confirmsLock(id: String, lock: Boolean, state: HuaweiConnectionLockState): Boolean =
        state.locked == lock && ((!lock && state.deviceId == null) || state.deviceId.equals(id, true))

    /**
     * Builds the 16-byte `2B33` lock/unlock packet:
     * `5A 00 0B 00 2B 33 <0x08 lock | 0x09 unlock> 06 <6-byte deviceId> <2-byte CRC16-XMODEM>`.
     */
    fun buildConnectionLockPacket(deviceId: String, lock: Boolean): ByteArray? {
        val normalized = normalizeMac(deviceId) ?: return null
        if (lock && normalized == ZERO_MAC) return null
        val idBytes = normalized.split(':').map { part ->
            part.toIntOrNull(16)?.toByte() ?: return null
        }.toByteArray()
        val action = if (lock) ACTION_LOCK else ACTION_UNLOCK
        val withoutCrc = byteArrayOf(
            0x5A,
            0x00,
            0x0B,
            0x00,
            SERVICE_AUDIO.toByte(),
            CMD_CONNECTION_LOCK_SET.toByte(),
            action.toByte(),
            0x06,
        ) + idBytes
        val crc = crc16Xmodem(withoutCrc)
        return withoutCrc + byteArrayOf((crc shr 8).toByte(), crc.toByte())
    }

    fun parseDualDevices(stream: ByteArray): List<HuaweiDualDeviceEntry> {
        val devices = linkedMapOf<String, HuaweiDualDeviceEntry>()
        verifiedFrames(stream).forEach { frame ->
            if (frame.u8(4) != SERVICE_AUDIO || frame.u8(5) != CMD_DUAL_DEVICE_LIST) return@forEach
            val fields = parseFieldsStrict(frame, start = 6, endExclusive = frame.size - CHECKSUM_SIZE)
                ?: return@forEach
            val idBytes = fields[0x04]?.takeIf { it.size == 6 } ?: return@forEach
            val deviceId = idBytes.toMacString()
            val name = fields[0x09]
                ?.toString(StandardCharsets.UTF_8)
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: deviceId
            devices[deviceId] = HuaweiDualDeviceEntry(
                deviceId = deviceId,
                name = name,
                connected = fields[0x05]?.singleOrNull()?.u8() == 0x01,
            )
        }
        return devices.values.toList()
    }

    /**
     * Parses CRC-validated `2B36` lock state responses or unsolicited pushes.
     * Expected TLV `0x09`:
     * - 7 bytes: `<6-byte deviceId> <0x01 locked | 0x00 unlocked>`
     * - 1 byte: `0x00` meaning no active lock
     */
    fun parseConnectionLockState(stream: ByteArray): HuaweiConnectionLockState? {
        var latest: HuaweiConnectionLockState? = null
        verifiedFrames(stream).forEach { frame ->
            if (frame.u8(4) != SERVICE_AUDIO || frame.u8(5) != CMD_CONNECTION_LOCK_STATE) return@forEach
            val fields = parseFieldsStrict(frame, start = 6, endExclusive = frame.size - CHECKSUM_SIZE)
                ?: return@forEach
            val raw = fields[FIELD_LOCK_STATE] ?: return@forEach
            when (raw.size) {
                7 -> {
                    val id = raw.copyOfRange(0, 6).toMacString()
                    val flag = raw[6].u8()
                    latest = when (flag) {
                        0x01 -> HuaweiConnectionLockState(
                            deviceId = id.takeUnless { it == ZERO_MAC },
                            locked = id != ZERO_MAC,
                        )
                        0x00 -> HuaweiConnectionLockState(
                            deviceId = id.takeUnless { it == ZERO_MAC },
                            locked = false,
                        )
                        else -> return@forEach
                    }
                }
                1 -> {
                    if (raw[0].u8() == 0x00) {
                        latest = HuaweiConnectionLockState(deviceId = null, locked = false)
                    }
                }
            }
        }
        return latest
    }

    fun isLocalBluetoothAddress(deviceId: String, localBluetoothAddress: String?): Boolean {
        val normalizedId = normalizeMac(deviceId) ?: return false
        val normalizedLocal = normalizeUsableLocalMac(localBluetoothAddress) ?: return false
        return normalizedId == normalizedLocal || normalizedId == reverseMacBytes(normalizedLocal)
    }

    fun isLockedToOtherDevice(
        lockState: HuaweiConnectionLockState?,
        localBluetoothAddress: String?,
        devices: List<HuaweiDualDeviceEntry> = emptyList(),
        localDeviceName: String? = null,
    ): Boolean {
        if (lockState == null || !lockState.locked) return false
        val lockedId = normalizeMac(lockState.deviceId) ?: return false
        if (lockedId == ZERO_MAC) return false

        val usableLocalMac = normalizeUsableLocalMac(localBluetoothAddress)
        if (usableLocalMac != null) {
            return !isLocalBluetoothAddress(lockedId, usableLocalMac)
        }

        val cleanLocalName = localDeviceName?.trim()?.takeIf(String::isNotEmpty) ?: return false
        val targetEntry = devices.firstOrNull { normalizeMac(it.deviceId) == lockedId } ?: return false
        val targetName = targetEntry.name.trim()
        if (targetName.isEmpty()) return false
        return !targetName.equals(cleanLocalName, ignoreCase = true)
    }

    fun annotateDevices(
        devices: List<HuaweiDualDeviceEntry>,
        lockState: HuaweiConnectionLockState?,
        localBluetoothAddress: String?,
        localDeviceName: String? = null,
    ): List<HuaweiDualDeviceEntry> {
        val lockedId = lockState?.takeIf { it.locked }?.deviceId?.let(::normalizeMac)
            ?.takeUnless { it == ZERO_MAC }
        val usableLocalMac = normalizeUsableLocalMac(localBluetoothAddress)
        val cleanLocalName = localDeviceName?.trim()?.takeIf(String::isNotEmpty)
        val uniqueLocalNameMatch = usableLocalMac == null &&
            cleanLocalName != null &&
            devices.count { it.name.trim().equals(cleanLocalName, ignoreCase = true) } == 1
        return devices.map { entry ->
            val normalizedId = normalizeMac(entry.deviceId)
            val isLocal = when {
                normalizedId != null && usableLocalMac != null ->
                    isLocalBluetoothAddress(normalizedId, usableLocalMac)
                uniqueLocalNameMatch ->
                    entry.name.trim().equals(cleanLocalName, ignoreCase = true)
                else -> false
            }
            val isLocked = lockedId != null && normalizedId == lockedId
            entry.copy(
                deviceId = normalizedId ?: entry.deviceId,
                isLocalDevice = isLocal,
                isLocked = isLocked,
            )
        }
    }

    internal fun normalizeMac(value: String?): String? {
        val trimmed = value?.trim() ?: return null
        if (!MAC_REGEX.matches(trimmed)) return null
        return trimmed.uppercase(Locale.ROOT)
    }

    private fun normalizeUsableLocalMac(value: String?): String? =
        normalizeMac(value)?.takeUnless { it == ZERO_MAC || it == DUMMY_ANDROID_MAC }

    private fun reverseMacBytes(mac: String): String =
        mac.split(':').asReversed().joinToString(":")

    private fun verifiedFrames(stream: ByteArray): Sequence<ByteArray> = sequence {
        var offset = 0
        while (offset + HEADER_SIZE <= stream.size) {
            if (stream.u8(offset) != 0x5A || stream.u8(offset + 1) != 0x00) {
                offset++
                continue
            }
            val payloadLength = stream.u8(offset + 2) or (stream.u8(offset + 3) shl 8)
            val frameSize = HEADER_SIZE + payloadLength
            if (frameSize < HEADER_SIZE + CHECKSUM_SIZE || offset + frameSize > stream.size) {
                offset++
                continue
            }
            val frame = stream.copyOfRange(offset, offset + frameSize)
            if (frame.hasValidCrc16Xmodem()) {
                yield(frame)
                offset += frameSize
            } else {
                offset++
            }
        }
    }

    private fun parseFieldsStrict(
        frame: ByteArray,
        start: Int,
        endExclusive: Int,
    ): Map<Int, ByteArray>? {
        val fields = linkedMapOf<Int, ByteArray>()
        var offset = start
        while (offset < endExclusive) {
            if (offset + 2 > endExclusive) return null
            val type = frame.u8(offset)
            val length = frame.u8(offset + 1)
            val valueStart = offset + 2
            val valueEnd = valueStart + length
            if (valueEnd > endExclusive) return null
            fields[type] = frame.copyOfRange(valueStart, valueEnd)
            offset = valueEnd
        }
        return if (offset == endExclusive) fields else null
    }

    private fun ByteArray.hasValidCrc16Xmodem(): Boolean {
        if (size < HEADER_SIZE + CHECKSUM_SIZE) return false
        val expected = crc16Xmodem(copyOf(size - CHECKSUM_SIZE))
        return u8(size - 2) == (expected shr 8) && u8(size - 1) == (expected and 0xFF)
    }

    private fun crc16Xmodem(bytes: ByteArray): Int {
        var crc = 0
        bytes.forEach { byte ->
            crc = crc xor (byte.u8() shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) (crc shl 1) xor 0x1021 else crc shl 1
                crc = crc and 0xFFFF
            }
        }
        return crc
    }

    private fun ByteArray.toMacString(): String =
        joinToString(":") { byte -> "%02X".format(Locale.ROOT, byte.u8()) }

    private fun Byte.u8(): Int = toInt() and 0xFF

    private fun ByteArray.u8(index: Int): Int = this[index].u8()

    private fun hex(value: String): ByteArray = value.chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()
}
