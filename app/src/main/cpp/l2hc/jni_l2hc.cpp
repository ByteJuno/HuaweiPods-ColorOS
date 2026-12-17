// 作者：LostMyMind (Adapted for HuaweiPods)
#include <jni.h>
#include <stdio.h>

#include "l2c_echo_hook.h"
#include "l2hc_codec_state.h"
#include "l2hc_interface.h"
#include "l2hc_vendor.h"
#include "port_api.h"

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativePrepareVendor(JNIEnv*, jclass) {
    const bool ok = l2hc::vendor_open();
    port::info("l2hc_vendor_prepared", ok ? 1 : 0, 0);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSetEnabled(JNIEnv*, jclass, jboolean enabled) {
    const bool on = enabled == JNI_TRUE;
    port::set_module_enabled(on);
    l2hc::echo::set_enabled(on);
    port::info("l2hc_module_enabled", on ? 1 : 0, 0);
    if (on) {
        port::try_install();
    }
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSetQualityMode(JNIEnv*, jclass, jint mode) {
    l2hc::set_quality_mode(static_cast<uint32_t>(mode));
    port::info("l2hc_quality_mode", mode, 0);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSetTargetBitrateKbps(JNIEnv*, jclass, jint kbps) {
    l2hc::set_target_bitrate_kbps(kbps > 0 ? static_cast<uint32_t>(kbps) : 0);
    port::info("l2hc_target_kbps", kbps, 0);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSetEchoEnabled(JNIEnv*, jclass, jboolean enabled) {
    l2hc::echo::set_enabled(enabled == JNI_TRUE);
    port::info("l2hc_echo_enabled", enabled == JNI_TRUE, 0);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSetRateHz(JNIEnv*, jclass, jint hz) {
    const uint32_t rate = hz > 0 ? static_cast<uint32_t>(hz) : 0;
    l2hc::set_rate_preference(rate);
    const uint32_t normalized = l2hc::preferred_rate();
    port::note_preferred_rate(normalized ? normalized : 48000);
    port::info("l2hc_rate_hz_pref", static_cast<int>(normalized), 0);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeLastRateRequest(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::last_rate_request_value());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jintArray JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeBitrateLadder(JNIEnv* env, jclass) {
    uint16_t kbps[8] = {0};
    const size_t n = l2hc::bitrate_ladder_snapshot(kbps, 8);
    jintArray out = env->NewIntArray(static_cast<jsize>(n));
    if (!out) return nullptr;
    jint values[8];
    for (size_t i = 0; i < n; ++i) values[i] = static_cast<jint>(kbps[i]);
    env->SetIntArrayRegion(out, 0, static_cast<jsize>(n), values);
    return out;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jintArray JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeDisplayEntries(JNIEnv* env, jclass) {
    uint32_t pairs[16];
    const size_t n = l2hc::display_entries_snapshot(pairs, 16);
    jintArray out = env->NewIntArray(static_cast<jsize>(n * 2));
    if (!out) return nullptr;
    env->SetIntArrayRegion(out, 0, static_cast<jsize>(n * 2),
                           reinterpret_cast<const jint*>(pairs));
    return out;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeActiveBitrateKbps(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::active_bitrate_kbps());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeMsSinceLastFrame(JNIEnv*, jclass) {
    const uint32_t ms = l2hc::ms_since_last_frame();
    return static_cast<jint>(ms > 0x7fffffffu ? 0x7fffffff : ms);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeIsInstalled(JNIEnv*, jclass) {
    return port::is_stack_installed() ? JNI_TRUE : JNI_FALSE;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jstring JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeGetStats(JNIEnv* env, jclass) {
    char buf[160];
    snprintf(buf, sizeof(buf), "installed=%d syms=%d bound=%d echo=%d bitrate=%u",
             port::is_stack_installed() ? 1 : 0,
             port::resolved_symbol_count(),
             port::is_encoder_bound() ? 1 : 0,
             l2hc::echo::is_enabled() ? 1 : 0,
             l2hc::active_bitrate_kbps());
    return env->NewStringUTF(buf);
}
