// 作者：LostMyMind (Adapted for HuaweiPods)
#include <dlfcn.h>
#include <jni.h>
#include <stdio.h>

#include "hvs_hid_hook.h"
#include "hvs_stage.h"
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
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSetSelectAllowed(JNIEnv*, jclass,
                                                                  jboolean allowed) {
    const bool on = allowed == JNI_TRUE;
    port::set_l2hc_select_allowed(on);
    port::info("l2hc_select_allowed", on ? 1 : 0, 0);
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
    uint32_t pairs[32];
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
    char buf[256];
    snprintf(buf, sizeof(buf),
             "installed=%d mtk=%d syms=%d bound=%d sel=%d echo=%d bitrate=%u vendor_src=%d hvs=%d/%d(%s) hvs_src=%d hid_root=%d",
             port::is_stack_installed() ? 1 : 0,
             port::is_mtk_stack() ? 1 : 0,
             port::resolved_symbol_count(),
             port::is_encoder_bound() ? 1 : 0,
             port::l2hc_select_allowed() ? 1 : 0,
             l2hc::echo::is_enabled() ? 1 : 0,
             l2hc::active_bitrate_kbps(),
             l2hc::vendor_source(),
             l2hc::hvs::enabled() ? 1 : 0,
             l2hc::hvs::fault(),
             l2hc::hvs::fault_name(),
             l2hc::hvs::source(),
             l2hc::hvs_hid::is_root_installed() ? 1 : 0);
    return env->NewStringUTF(buf);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeIsMtkStack(JNIEnv*, jclass) {
    return port::is_mtk_stack() ? JNI_TRUE : JNI_FALSE;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHvsRestorecon(
        JNIEnv* env, jclass, jstring jpath) {
    if (!env || !jpath) return -1;
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    if (!path) return -1;
    int rc = -1;
    void* selinux = dlopen("libselinux.so", RTLD_NOW | RTLD_LOCAL);
    if (selinux) {
        using RestoreconFn = int (*)(const char*, unsigned int);
        auto fn = reinterpret_cast<RestoreconFn>(dlsym(selinux, "selinux_android_restorecon"));
        if (!fn) fn = reinterpret_cast<RestoreconFn>(dlsym(selinux, "restorecon"));
        if (fn) rc = fn(path, 1u);
        dlclose(selinux);
    }
    env->ReleaseStringUTFChars(jpath, path);
    return static_cast<jint>(rc);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeMsSinceLastAudible(JNIEnv*, jclass) {
    const uint32_t ms = l2hc::ms_since_last_audible();
    return static_cast<jint>(ms > 0x7fffffffu ? 0x7fffffff : ms);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeVendorSource(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::vendor_source());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSetHvsEnabled(JNIEnv*, jclass,
                                                               jboolean enabled) {
    l2hc::hvs::set_enabled(enabled == JNI_TRUE);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSetHvsMode(JNIEnv*, jclass, jint mode) {
    l2hc::hvs::set_mode(mode);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSetHvsRoom(JNIEnv*, jclass, jint room) {
    l2hc::hvs::set_room(room);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSetHvsQuaternion(
        JNIEnv*, jclass, jfloat w, jfloat x, jfloat y, jfloat z) {
    l2hc::hvs::set_quaternion(w, x, y, z);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSetHvsTargetAddr(
        JNIEnv* env, jclass, jbyteArray mac) {
    if (!mac || env->GetArrayLength(mac) != 6) {
        l2hc::hvs_hid::set_target_addr(nullptr);
        return;
    }
    jbyte raw[6];
    env->GetByteArrayRegion(mac, 0, 6, raw);
    l2hc::hvs_hid::set_target_addr(reinterpret_cast<const uint8_t*>(raw));
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHvsActive(JNIEnv*, jclass) {
    return l2hc::hvs::enabled() ? JNI_TRUE : JNI_FALSE;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHvsFault(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::hvs::fault());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jstring JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHvsFaultName(JNIEnv* env, jclass) {
    return env->NewStringUTF(l2hc::hvs::fault_name());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHvsSource(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::hvs::source());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jstring JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHvsStatus(JNIEnv* env, jclass) {
    char buf[160];
    snprintf(buf, sizeof(buf), "enabled=%d mode=%d room=%d fault=%d(%s) source=%d",
             l2hc::hvs::enabled() ? 1 : 0, l2hc::hvs::mode(), l2hc::hvs::room(),
             l2hc::hvs::fault(), l2hc::hvs::fault_name(), l2hc::hvs::source());
    return env->NewStringUTF(buf);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHvsProbeExternal(JNIEnv*, jclass) {
    return l2hc::hvs::probe_external_assets() ? JNI_TRUE : JNI_FALSE;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHvsReload(JNIEnv*, jclass) {
    return l2hc::hvs::reload() ? JNI_TRUE : JNI_FALSE;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHvsRecenter(JNIEnv*, jclass) {
    return l2hc::hvs::recenter() ? JNI_TRUE : JNI_FALSE;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHvsMarkFollowAck(JNIEnv*, jclass) {
    l2hc::hvs::mark_follow_ack();
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeTakeHidImuAbnormal(JNIEnv*, jclass) {
    return l2hc::hvs_hid::take_order_abnormal() ? JNI_TRUE : JNI_FALSE;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeSendHiechoAudioScene(
        JNIEnv* env, jclass, jbyteArray mac, jint scene) {
    if (!mac || env->GetArrayLength(mac) != 6) return JNI_FALSE;
    jbyte raw[6];
    env->GetByteArrayRegion(mac, 0, 6, raw);
    const bool ok = l2hc::echo::send_audio_scene(
            reinterpret_cast<const uint8_t*>(raw), static_cast<uint8_t>(scene));
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jlong JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHidImuFrameCount(JNIEnv*, jclass) {
    return static_cast<jlong>(l2hc::hvs_hid::frame_count());
}
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jlong JNICALL
Java_moe_chenxy_huaweipods_l2hc_L2hcNative_nativeHidImuAgeMs(JNIEnv*, jclass) {
    return static_cast<jlong>(l2hc::hvs_hid::ms_since_last_frame());
}
