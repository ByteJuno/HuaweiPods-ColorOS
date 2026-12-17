package moe.chenxy.huaweipods.l2hc

import java.util.concurrent.ConcurrentHashMap

internal const val L2HC_CODEC_PRIORITY_HIGHEST = 1_000_000
internal const val L2HC_AUTO_SELECT_PRIORITY = L2HC_CODEC_PRIORITY_HIGHEST - 1
internal const val L2HC_MAX_CONFIG_PRIORITY = L2HC_CODEC_PRIORITY_HIGHEST
internal const val L2HC_SOURCE_CODEC_TYPE_INVALID = 1_000_000

internal fun l2hcTargetCodecPriority(forAutoSelect: Boolean): Int =
    if (forAutoSelect) L2HC_AUTO_SELECT_PRIORITY else L2HC_MAX_CONFIG_PRIORITY

internal fun shouldLoadL2hcHooks(l2hcEnabled: Boolean): Boolean = l2hcEnabled

/**
 * Tracks per-device manual codec selections made outside our auto-select path (such as
 * switching back to AAC in System Developer Options) so `codecConfigUpdated` stops forcing L2HC
 * back onto the active connection until the user picks L2HC/System Default or reconnects.
 */
internal class L2hcAutoSelectPolicy {
    private val suppressedAddresses = ConcurrentHashMap.newKeySet<String>()

    fun onExternalCodecPreference(
        address: String?,
        codecType: Int,
        hasExtendedCodecType: Boolean,
        isL2hc: Boolean,
    ) {
        val normalized = normalizeAddress(address) ?: return
        when {
            isL2hc -> suppressedAddresses.remove(normalized)
            codecType == L2HC_SOURCE_CODEC_TYPE_INVALID && !hasExtendedCodecType ->
                suppressedAddresses.remove(normalized)
            else -> suppressedAddresses.add(normalized)
        }
    }

    fun isSuppressed(address: String?): Boolean {
        val normalized = normalizeAddress(address) ?: return false
        return normalized in suppressedAddresses
    }

    fun onDisconnected(address: String?) {
        val normalized = normalizeAddress(address) ?: return
        suppressedAddresses.remove(normalized)
    }

    fun clearAll() {
        suppressedAddresses.clear()
    }

    private fun normalizeAddress(address: String?): String? =
        address?.trim()?.takeIf(String::isNotEmpty)?.uppercase()
}
