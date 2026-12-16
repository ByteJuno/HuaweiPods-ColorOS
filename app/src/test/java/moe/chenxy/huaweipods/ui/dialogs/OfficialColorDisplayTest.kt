package moe.chenxy.huaweipods.ui.dialogs

import moe.chenxy.huaweipods.smartaudio.OfficialSmartAudioResourceOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfficialColorDisplayTest {
    @Test
    fun `maps original Pro resource submodels to official marketing color names`() {
        val expected = listOf(
            "00" to OfficialColorDisplay.ORIGINAL_PRO_FROST_SILVER,
            "01" to OfficialColorDisplay.ORIGINAL_PRO_CERAMIC_WHITE,
            "02" to OfficialColorDisplay.ORIGINAL_PRO_CARBON_BLACK,
            "0F" to OfficialColorDisplay.ORIGINAL_PRO_INK_RHYME_WHITE,
        )

        expected.forEach { (subModelId, display) ->
            val option = option("00003C", subModelId)
            assertEquals(display, officialColorDisplay(option))
        }
    }

    @Test
    fun `leaves other models and unknown submodels on their official descriptions`() {
        assertNull(officialColorDisplay(option("000149", "00")))
        assertNull(officialColorDisplay(option("00003C", "7F")))
    }

    private fun option(modelId: String, subModelId: String) = OfficialSmartAudioResourceOption(
        modelId = modelId,
        subModelId = subModelId,
        resourceDesc = "official resource",
        resourceIndex = 0,
    )
}
