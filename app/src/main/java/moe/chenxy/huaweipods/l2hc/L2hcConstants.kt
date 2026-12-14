package moe.chenxy.huaweipods.l2hc

import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecType

internal object L2hcConstants {
    // ColorOS 17 PLK110 reserves 16=AptX-Adaptive, 18=LHDCv3, 19=LHDCv5; 17 is free.
    const val CODEC_INDEX = 17
    const val CODEC_ID = 0x0000004c37027dffL
    // BluetoothCodecType.CODEC_ID_OPUS -> AudioSystem.AUDIO_FORMAT_OPUS (0x08000000):
    // non-zero (avoids BtHelper fallback to offloaded SBC 0x1f000000) and absent from
    // QCOM primary HAL's offloaded encodedFormats, routing A2DP to the SW bluetooth HAL.
    const val AUDIO_SW_ROUTING_CODEC_ID = 0x0100e0ffL
    const val CODEC_NAME = "L2HC"
    const val CODEC_PRIORITY = BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST

    const val BITRATE_ADAPTIVE = 0
    const val BITRATE_320 = 320
    const val BITRATE_640 = 640
    const val BITRATE_960 = 960

    const val SAMPLE_RATE_48K = 48000
    const val SAMPLE_RATE_96K = 96000

    const val ACTION_QUALITY_SET = "moe.chenxy.huaweipods.action.L2HC_QUALITY_SET"
    const val ACTION_QUALITY_QUERY = "moe.chenxy.huaweipods.action.L2HC_QUALITY_QUERY"
    const val ACTION_QUALITY_STATE = "moe.chenxy.huaweipods.action.L2HC_QUALITY_STATE"
    const val EXTRA_MODE = "mode"
    const val EXTRA_LADDER = "ladder"

    fun extendedCodecType(config: BluetoothCodecConfig?): BluetoothCodecType? = config?.extendedCodecType

    fun codecId(type: BluetoothCodecType?): Long = type?.codecId ?: 0L

    fun matches(config: BluetoothCodecConfig?): Boolean {
        if (config == null) return false
        val extId = codecId(extendedCodecType(config))
        if (extId == CODEC_ID) return true
        return config.codecType == CODEC_INDEX
    }
}
