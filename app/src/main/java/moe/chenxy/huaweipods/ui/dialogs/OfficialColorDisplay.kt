package moe.chenxy.huaweipods.ui.dialogs

import moe.chenxy.huaweipods.smartaudio.OfficialSmartAudioResourceOption

/** 初代 FreeBuds Pro 的官方资源子型号与上市配色名。 */
internal enum class OfficialColorDisplay(
    val modelId: String,
    val subModelId: String,
) {
    ORIGINAL_PRO_FROST_SILVER("00003C", "00"),
    ORIGINAL_PRO_CERAMIC_WHITE("00003C", "01"),
    ORIGINAL_PRO_CARBON_BLACK("00003C", "02"),
    ORIGINAL_PRO_INK_RHYME_WHITE("00003C", "0F"),
}

internal fun officialColorDisplay(option: OfficialSmartAudioResourceOption): OfficialColorDisplay? =
    OfficialColorDisplay.entries.firstOrNull {
        it.modelId == option.modelId && it.subModelId == option.subModelId
    }
