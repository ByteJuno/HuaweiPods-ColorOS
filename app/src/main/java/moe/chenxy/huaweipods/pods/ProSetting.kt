package moe.chenxy.huaweipods.pods

/** BTFT0003 / 00003C. Only these per-side and global 2B operations round-trip on the original Pro. */
internal enum class ProSetting(
    val operation: String,
    private val command: Int,
    private val field: Int,
    val choices: List<Int>,
) {
    LEFT("original_pro_left", 0x17, 1, listOf(10, 0, 255)),
    RIGHT("original_pro_right", 0x17, 2, listOf(10, 0, 255)),
    CYCLE("original_pro_cycle", 0x19, 1, listOf(2, 1, 3, 4)),
    WEAR("original_pro_wear", 0x11, 1, listOf(0, 1)),
    DUAL("original_pro_dual", 0x2F, 1, listOf(0, 1));

    fun query(): ByteArray = freeBuds7Frame(
        if (this == WEAR || this == DUAL) byteArrayOf(0x2B, command.toByte(), 1, 0)
        else byteArrayOf(0x2B, command.toByte(), 1, 0, 2, 0),
    )

    fun write(value: Int): ByteArray? {
        if (value !in choices) return null
        return freeBuds7Frame(byteArrayOf(0x2B, (command - 1).toByte(), field.toByte(), 1, value.toByte()))
    }

    fun read(stream: ByteArray): Int? {
        val fields = freeBuds7Fields(stream, 0x2B, command) ?: return null
        fun value(key: Int) = fields[key]?.singleOrNull()?.toInt()?.and(255)
        // A write to either side changes both cycle fields. Do not invent two independent settings.
        if (this == CYCLE && value(1) != value(2)) return null
        return value(field)?.takeIf { it in choices }
    }

    companion object {
        fun resolve(route: HuaweiDeviceRoute, operation: String): ProSetting? =
            entries.firstOrNull { route == HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO && it.operation == operation }
    }
}
