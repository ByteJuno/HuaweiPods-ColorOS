package moe.chenxy.huaweipods.l2hc

import moe.chenxy.huaweipods.hook.Log

internal object L2hcNative {
    private const val TAG = "HuaweiPods-L2HC"
    private const val LIBRARY_NAME = "huaweipods_l2hc"

    @Volatile
    private var loaded = false

    @Volatile
    private var loadAttempted = false

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        if (loadAttempted) return false
        synchronized(this) {
            if (loaded) return true
            if (loadAttempted) return false
            loadAttempted = true
            return runCatching {
                System.loadLibrary(LIBRARY_NAME)
                loaded = true
                Log.i(TAG, "loaded native library lib$LIBRARY_NAME.so")
                true
            }.getOrElse { error ->
                Log.e(TAG, "failed to load native library lib$LIBRARY_NAME.so", error)
                false
            }
        }
    }

    fun prepareVendor(): Boolean {
        if (!ensureLoaded()) return false
        return runCatching { nativePrepareVendor() }.getOrDefault(false)
    }

    fun setEnabled(enabled: Boolean) {
        if (!ensureLoaded()) return
        runCatching { nativeSetEnabled(enabled) }
    }

    fun setQualityMode(mode: Int) {
        if (!ensureLoaded()) return
        runCatching { nativeSetQualityMode(mode) }
    }

    fun setTargetBitrateKbps(kbps: Int) {
        if (!ensureLoaded()) return
        runCatching { nativeSetTargetBitrateKbps(kbps) }
    }

    fun setEchoEnabled(enabled: Boolean) {
        if (!ensureLoaded()) return
        runCatching { nativeSetEchoEnabled(enabled) }
    }

    fun setRateHz(hz: Int) {
        if (!ensureLoaded()) return
        runCatching { nativeSetRateHz(hz) }
    }

    fun lastRateRequest(): Int {
        if (!ensureLoaded()) return 0
        return runCatching { nativeLastRateRequest() }.getOrDefault(0)
    }

    fun displayEntries(): IntArray {
        if (!ensureLoaded()) return IntArray(0)
        return runCatching { nativeDisplayEntries() ?: IntArray(0) }.getOrDefault(IntArray(0))
    }

    fun msSinceLastFrame(): Int {
        if (!ensureLoaded()) return Int.MAX_VALUE
        return runCatching { nativeMsSinceLastFrame() }.getOrDefault(Int.MAX_VALUE)
    }

    fun isInstalled(): Boolean {
        if (!loaded) return false
        return runCatching { nativeIsInstalled() }.getOrDefault(false)
    }

    fun stats(): String {
        if (!loaded) return "not_loaded"
        return runCatching { nativeGetStats().orEmpty() }.getOrDefault("error")
    }

    @JvmStatic private external fun nativePrepareVendor(): Boolean
    @JvmStatic private external fun nativeSetEnabled(enabled: Boolean)
    @JvmStatic private external fun nativeSetQualityMode(mode: Int)
    @JvmStatic private external fun nativeSetTargetBitrateKbps(kbps: Int)
    @JvmStatic private external fun nativeSetEchoEnabled(enabled: Boolean)
    @JvmStatic private external fun nativeSetRateHz(hz: Int)
    @JvmStatic private external fun nativeLastRateRequest(): Int
    @JvmStatic private external fun nativeBitrateLadder(): IntArray?
    @JvmStatic private external fun nativeDisplayEntries(): IntArray?
    @JvmStatic private external fun nativeActiveBitrateKbps(): Int
    @JvmStatic private external fun nativeMsSinceLastFrame(): Int
    @JvmStatic private external fun nativeIsInstalled(): Boolean
    @JvmStatic private external fun nativeGetStats(): String?
}
