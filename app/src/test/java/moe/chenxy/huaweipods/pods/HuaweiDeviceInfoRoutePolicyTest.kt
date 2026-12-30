package moe.chenxy.huaweipods.pods

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HuaweiDeviceInfoRoutePolicyTest {
    @Test
    fun `FreeClip 2 collector identity shares controls without replacing standard catalog identity`() {
        val route = HuaweiDeviceRoute.HUAWEI_FREECLIP2
        assertEquals(route, HuaweiDeviceInfoRoutePolicy.routeForModelId("000173"))
        assertTrue(HuaweiDeviceInfoRoutePolicy.isCompatible(route, "000173"))
        assertTrue(HuaweiDeviceInfoRoutePolicy.isCompatible(route, "000167"))
        assertEquals("000167", HuaweiDeviceInfoRoutePolicy.modelIdForRoute(route))
        assertFalse(HuaweiDeviceInfoRoutePolicy.isCompatible(HuaweiDeviceRoute.HUAWEI_FREECLIP, "000173"))
        assertFalse(HuaweiDeviceInfoRoutePolicy.isCompatible(HuaweiDeviceRoute.HUAWEI_FREEBUDS6I, "000173"))
        assertFalse(HuaweiDeviceInfoRoutePolicy.isCompatible(route, "000999"))
    }

    @Test
    fun `verified model ids resolve to their authoritative routes`() {
        val expected = mapOf(
            "000141" to HuaweiDeviceRoute.HUAWEI_FREEBUDS5,
            "000145" to HuaweiDeviceRoute.HUAWEI_FREEBUDS5I,
            "000169" to HuaweiDeviceRoute.HUAWEI_FREEBUDS_SE4_ANC,
            "000175" to HuaweiDeviceRoute.HUAWEI_FREEBUDS_NEO,
            "000135" to HuaweiDeviceRoute.HUAWEI_FREEBUDS4E,
            "000153" to HuaweiDeviceRoute.HUAWEI_FREEBUDS6I,
            "00003C" to HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO,
            "000149" to HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO3,
            "00016D" to HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5,
            "000163" to HuaweiDeviceRoute.HUAWEI_FREEBUDS7I,
            "000167" to HuaweiDeviceRoute.HUAWEI_FREECLIP2,
            "00015D" to HuaweiDeviceRoute.HUAWEI_FREEARC,
            "000139" to HuaweiDeviceRoute.HUAWEI_EYEWEAR,
            "00014F" to HuaweiDeviceRoute.HUAWEI_EYEWEAR2,
        )

        expected.forEach { (modelId, route) ->
            assertEquals(route, HuaweiDeviceInfoRoutePolicy.routeForModelId(modelId))
            assertEquals(modelId, HuaweiDeviceInfoRoutePolicy.modelIdForRoute(route))
            assertTrue(HuaweiDeviceInfoRoutePolicy.isCompatible(route, modelId))
        }
        assertNull(HuaweiDeviceInfoRoutePolicy.routeForModelId("000999"))
    }

    @Test
    fun `known route conflicts fail closed while unknown pairs remain unguessed`() {
        assertFalse(
            HuaweiDeviceInfoRoutePolicy.isCompatible(
                HuaweiDeviceRoute.HUAWEI_FREEBUDS6I,
                "000149",
            ),
        )
        assertFalse(
            HuaweiDeviceInfoRoutePolicy.isCompatible(
                HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO4,
                "000149",
            ),
        )
        assertTrue(
            HuaweiDeviceInfoRoutePolicy.isCompatible(
                HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO4,
                "000999",
            ),
        )
        assertTrue(
            HuaweiDeviceInfoRoutePolicy.isCompatible(
                HuaweiDeviceRoute.HUAWEI_FREECLIP,
                "00014B",
            ),
        )
    }

    @Test
    fun `secondary hardware variants share route without replacing primary catalog model id`() {
        val variants = listOf(
            Triple("00013D", "000145", HuaweiDeviceRoute.HUAWEI_FREEBUDS5I),
            Triple("000159", "000135", HuaweiDeviceRoute.HUAWEI_FREEBUDS4E),
            Triple("000161", "000155", HuaweiDeviceRoute.HUAWEI_FREEBUDS6),
            Triple("00016B", "00016D", HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5),
        )
        variants.forEach { (secondary, primary, route) ->
            assertEquals(route, HuaweiDeviceInfoRoutePolicy.routeForModelId(secondary))
            assertTrue(HuaweiDeviceInfoRoutePolicy.isCompatible(route, secondary))
            assertEquals(primary, HuaweiDeviceInfoRoutePolicy.modelIdForRoute(route))
        }
    }
}
