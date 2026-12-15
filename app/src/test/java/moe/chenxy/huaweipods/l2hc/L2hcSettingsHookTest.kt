package moe.chenxy.huaweipods.l2hc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class L2hcSettingsHookTest {
    @Test
    fun `l2hc list value is numeric 17 for ColorOS onHDAudioEnabled parsing`() {
        assertEquals("17", L2HC_LIST_VALUE)
        assertEquals(17, Integer.valueOf(L2HC_LIST_VALUE))
    }

    @Test
    fun `appendUniqueString appends numeric value to ColorOS new list values and is idempotent`() {
        val valuesNew = arrayOf("1000000", "0", "1", "2", "3", "4", "9", "5", "6")
        val updated = appendUniqueString(valuesNew, L2HC_LIST_VALUE)
        assertArrayEquals(
            arrayOf("1000000", "0", "1", "2", "3", "4", "9", "5", "6", "17"),
            updated,
        )
        assertEquals(10, updated?.size)

        val secondPass = appendUniqueString(updated, L2HC_LIST_VALUE)
        assertArrayEquals(updated, secondPass)
        assertNull(appendUniqueString(null, L2HC_LIST_VALUE))
    }

    @Test
    fun `appendUniqueCharSequence appends L2HC entries and numeric entryValues idempotently`() {
        val entries: Array<CharSequence> = arrayOf("Default", "SBC", "AAC", "LDAC", "LHDC")
        val entryValues: Array<CharSequence> = arrayOf("1000000", "0", "1", "4", "9")

        val updatedEntries = appendUniqueCharSequence(entries, L2hcConstants.CODEC_NAME)
        val updatedEntryValues = appendUniqueCharSequence(entryValues, L2HC_LIST_VALUE)

        assertArrayEquals(
            arrayOf<CharSequence>("Default", "SBC", "AAC", "LDAC", "LHDC", "L2HC"),
            updatedEntries,
        )
        assertArrayEquals(
            arrayOf<CharSequence>("1000000", "0", "1", "4", "9", "17"),
            updatedEntryValues,
        )
        assertArrayEquals(updatedEntries, appendUniqueCharSequence(updatedEntries, L2hcConstants.CODEC_NAME))
        assertArrayEquals(updatedEntryValues, appendUniqueCharSequence(updatedEntryValues, L2HC_LIST_VALUE))
        assertNull(appendUniqueCharSequence(null, L2HC_LIST_VALUE))
    }

    @Test
    fun `findL2hcListIndex resolves numeric 17 on new and legacy lists and supports L2HC fallback`() {
        val valuesNew = arrayOf("1000000", "0", "1", "2", "3", "4", "9", "5", "6", "17")
        val valuesLegacy = arrayOf("1000000", "0", "1", "2", "3", "4", "5", "6", "17")
        val fallbackAosp = arrayOf("1000000", "0", "1", "2", "3", "4", "L2HC")
        val withoutL2hc = arrayOf("1000000", "0", "1", "2", "3", "4", "9", "5", "6")

        assertEquals(9, findL2hcListIndex(valuesNew))
        assertEquals(8, findL2hcListIndex(valuesLegacy))
        assertEquals(6, findL2hcListIndex(fallbackAosp))
        assertEquals(-1, findL2hcListIndex(withoutL2hc))
        assertEquals(-1, findL2hcListIndex(null))
    }

    @Test
    fun `isL2hcListValue matches numeric 17 and L2HC name and rejects others`() {
        assertTrue(isL2hcListValue("17"))
        assertTrue(isL2hcListValue(17))
        assertTrue(isL2hcListValue("L2HC"))

        assertFalse(isL2hcListValue("6"))
        assertFalse(isL2hcListValue("1000000"))
        assertFalse(isL2hcListValue(""))
        assertFalse(isL2hcListValue(null))
    }
}
