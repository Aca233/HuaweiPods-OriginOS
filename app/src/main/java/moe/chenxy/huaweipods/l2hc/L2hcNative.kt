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

    fun setSelectAllowed(allowed: Boolean) {
        if (!ensureLoaded()) return
        runCatching { nativeSetSelectAllowed(allowed) }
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

    fun msSinceLastAudible(): Int {
        if (!loaded) return Int.MAX_VALUE
        return runCatching { nativeMsSinceLastAudible() }.getOrDefault(Int.MAX_VALUE)
    }

    fun vendorSource(): Int {
        if (!loaded) return 0
        return runCatching { nativeVendorSource() }.getOrDefault(0)
    }

    fun setHvsEnabled(enabled: Boolean) {
        if (!loaded) return
        runCatching { nativeSetHvsEnabled(enabled) }
    }

    fun setHvsMode(mode: Int) {
        if (!loaded) return
        runCatching { nativeSetHvsMode(mode) }
    }

    fun setHvsRoom(room: Int) {
        if (!loaded) return
        runCatching { nativeSetHvsRoom(room) }
    }

    fun setHvsQuaternion(w: Float, x: Float, y: Float, z: Float) {
        if (!loaded) return
        runCatching { nativeSetHvsQuaternion(w, x, y, z) }
    }

    fun setHvsTargetAddr(mac: ByteArray?) {
        if (!loaded) return
        runCatching { nativeSetHvsTargetAddr(mac) }
    }

    fun hvsActive(): Boolean {
        if (!loaded) return false
        return runCatching { nativeHvsActive() }.getOrDefault(false)
    }

    fun hvsFault(): Int {
        if (!loaded) return 0
        return runCatching { nativeHvsFault() }.getOrDefault(0)
    }

    fun hvsFaultName(): String {
        if (!loaded) return "NOT_LOADED"
        return runCatching { nativeHvsFaultName().orEmpty() }.getOrDefault("ERROR")
    }

    fun hvsSource(): Int {
        if (!loaded) return 0
        return runCatching { nativeHvsSource() }.getOrDefault(0)
    }

    fun hvsStatus(): String {
        if (!loaded) return "not_loaded"
        return runCatching { nativeHvsStatus().orEmpty() }.getOrDefault("error")
    }

    fun hvsProbeExternal(): Boolean {
        if (!loaded) return false
        return runCatching { nativeHvsProbeExternal() }.getOrDefault(false)
    }

    fun hvsReload(): Boolean {
        if (!loaded) return false
        return runCatching { nativeHvsReload() }.getOrDefault(false)
    }

    fun hvsRecenter(): Boolean {
        if (!loaded) return false
        return runCatching { nativeHvsRecenter() }.getOrDefault(false)
    }

    fun hvsMarkFollowAck() {
        if (!loaded) return
        runCatching { nativeHvsMarkFollowAck() }
    }

    fun takeHidImuAbnormal(): Boolean {
        if (!loaded) return false
        return runCatching { nativeTakeHidImuAbnormal() }.getOrDefault(false)
    }

    fun sendHiechoAudioScene(mac: ByteArray, scene: Int): Boolean {
        if (!loaded) return false
        return runCatching { nativeSendHiechoAudioScene(mac, scene) }.getOrDefault(false)
    }

    fun isInstalled(): Boolean {
        if (!loaded) return false
        return runCatching { nativeIsInstalled() }.getOrDefault(false)
    }

    fun isMtkStack(): Boolean {
        if (!loaded) return false
        return runCatching { nativeIsMtkStack() }.getOrDefault(false)
    }

    fun hvsRestorecon(path: String): Int {
        if (!loaded) return -1
        return runCatching { nativeHvsRestorecon(path) }.getOrDefault(-1)
    }

    fun stats(): String {
        if (!loaded) return "not_loaded"
        return runCatching { nativeGetStats().orEmpty() }.getOrDefault("error")
    }

    @JvmStatic private external fun nativePrepareVendor(): Boolean
    @JvmStatic private external fun nativeSetEnabled(enabled: Boolean)
    @JvmStatic private external fun nativeSetSelectAllowed(allowed: Boolean)
    @JvmStatic private external fun nativeSetQualityMode(mode: Int)
    @JvmStatic private external fun nativeSetTargetBitrateKbps(kbps: Int)
    @JvmStatic private external fun nativeSetEchoEnabled(enabled: Boolean)
    @JvmStatic private external fun nativeSetRateHz(hz: Int)
    @JvmStatic private external fun nativeLastRateRequest(): Int
    @JvmStatic private external fun nativeBitrateLadder(): IntArray?
    @JvmStatic private external fun nativeDisplayEntries(): IntArray?
    @JvmStatic private external fun nativeActiveBitrateKbps(): Int
    @JvmStatic private external fun nativeMsSinceLastFrame(): Int
    @JvmStatic private external fun nativeMsSinceLastAudible(): Int
    @JvmStatic private external fun nativeVendorSource(): Int
    @JvmStatic private external fun nativeSetHvsEnabled(enabled: Boolean)
    @JvmStatic private external fun nativeSetHvsMode(mode: Int)
    @JvmStatic private external fun nativeSetHvsRoom(room: Int)
    @JvmStatic private external fun nativeSetHvsQuaternion(w: Float, x: Float, y: Float, z: Float)
    @JvmStatic private external fun nativeSetHvsTargetAddr(mac: ByteArray?)
    @JvmStatic private external fun nativeHvsActive(): Boolean
    @JvmStatic private external fun nativeHvsFault(): Int
    @JvmStatic private external fun nativeHvsFaultName(): String?
    @JvmStatic private external fun nativeHvsSource(): Int
    fun hidImuFrameCount(): Long = if (loaded) runCatching { nativeHidImuFrameCount() }.getOrDefault(0L) else 0L
    fun hidImuAgeMs(): Long = if (loaded) runCatching { nativeHidImuAgeMs() }.getOrDefault(-1L) else -1L
    @JvmStatic private external fun nativeHidImuFrameCount(): Long
    @JvmStatic private external fun nativeHidImuAgeMs(): Long
    @JvmStatic private external fun nativeHvsStatus(): String?
    @JvmStatic private external fun nativeHvsProbeExternal(): Boolean
    @JvmStatic private external fun nativeHvsReload(): Boolean
    @JvmStatic private external fun nativeHvsRecenter(): Boolean
    @JvmStatic private external fun nativeHvsMarkFollowAck()
    @JvmStatic private external fun nativeTakeHidImuAbnormal(): Boolean
    @JvmStatic private external fun nativeSendHiechoAudioScene(mac: ByteArray, scene: Int): Boolean
    @JvmStatic private external fun nativeIsInstalled(): Boolean
    @JvmStatic private external fun nativeIsMtkStack(): Boolean
    @JvmStatic private external fun nativeHvsRestorecon(path: String): Int
    @JvmStatic private external fun nativeGetStats(): String?
}
