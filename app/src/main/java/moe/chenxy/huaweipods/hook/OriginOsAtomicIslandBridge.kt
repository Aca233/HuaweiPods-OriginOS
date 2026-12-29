package moe.chenxy.huaweipods.hook

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.NoiseControlMode
import moe.chenxy.huaweipods.pods.encodeHuaweiDeviceRouteForBroadcast
import moe.chenxy.huaweipods.pods.isKnown
import moe.chenxy.huaweipods.pods.supportsAnc
import moe.chenxy.huaweipods.pods.supportsSpatialAudio
import moe.chenxy.huaweipods.pods.supportsTransparency
import moe.chenxy.huaweipods.utils.ModuleResourceResolver
import moe.chenxy.huaweipods.utils.PodImageLoader
import moe.chenxy.huaweipods.utils.PodImageLoader.asNotificationIcon
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.BatteryParams
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.PodParams
import moe.chenxy.huaweipods.utils.notificationDisplayName

internal const val ORIGIN_ISLAND_OP_CREATE = 0
internal const val ORIGIN_ISLAND_OP_UPDATE = 1
internal const val ORIGIN_ISLAND_OP_FINISH = 2

internal const val ORIGIN_ISLAND_TEMPLATE_BASE = 4
internal const val ORIGIN_ISLAND_LEFT_TEMPLATE_ICON = 1
internal const val ORIGIN_ISLAND_RIGHT_TEMPLATE_PROGRESS = 2
internal const val ORIGIN_ISLAND_RIGHT_TEMPLATE_TEXT = 4
internal const val ORIGIN_ISLAND_SUBINFO_BUTTON = 2
internal const val ORIGIN_ISLAND_SUBINFO_PROGRESS = 5

/** Exact SuperX `subInfo = 2` button keys verified in `SystemUIPlugin` & `VivoOppManager`. */
internal const val ORIGIN_ISLAND_SUB_TEXT_KEY = "notification.superx.baseInfos.subText"
internal const val ORIGIN_ISLAND_SUB_CAPSULE_BG_COLOR_KEY = "notification.superx.baseInfos.subCapsuleBgColor"
internal const val ORIGIN_ISLAND_SUB_TEXT_COLOR_KEY = "notification.superx.baseInfos.subTextColor"
internal const val ORIGIN_ISLAND_SUB_CLICK_RESP_KEY = "notification.superx.baseInfos.subInfoClickResp"
internal const val ORIGIN_ISLAND_SUB_CAPSULE_BG_COLOR = 0xFF276CFF.toInt()
internal const val ORIGIN_ISLAND_SUB_TEXT_COLOR = 0xFFFFFFFF.toInt()

internal const val ORIGIN_ISLAND_CONNECT_SHOW_TIME_SEC = 3
internal const val ORIGIN_ISLAND_PERMANENT_PRIORITY = 4
internal const val ORIGIN_ISLAND_LOW_BATTERY_THRESHOLD = 15

internal fun encodeOriginOsSpatialExtra(mode: FreeClip2SpatialAudioMode): String = mode.extraValue

internal fun decodeOriginOsSpatialExtra(raw: String?): FreeClip2SpatialAudioMode? =
    FreeClip2SpatialAudioMode.fromExtraValue(raw)

/**
 * Chooses SuperX `operation` (`0` = CREATE, `1` = UPDATE).
 *
 * `VivoSuperXNotificationManager` rejects `op = 1` with 2208/2209 once the user dismisses the
 * island or the record is absent; falling back to `op = 0` clears `mManualDeleteList` cleanly.
 */
internal fun resolveOriginOsPermanentOperation(
    trackedActive: Boolean,
    stillPresentInSystem: Boolean?,
    forceCreate: Boolean = false,
): Int = if (!forceCreate && trackedActive && stillPresentInSystem != false) {
    ORIGIN_ISLAND_OP_UPDATE
} else {
    ORIGIN_ISLAND_OP_CREATE
}

internal enum class OriginOsIslandActionKind {
    CYCLE_ANC,
    CYCLE_SPATIAL,
    NONE,
}

internal data class OriginOsIslandActionSpec(
    val kind: OriginOsIslandActionKind,
    val label: String,
    val nextSpatialMode: FreeClip2SpatialAudioMode? = null,
)

internal data class OriginOsIslandColors(
    val foregroundArgb: Int,
    val backgroundArgb: Int,
)

/** Matches vivo's `VivoBatteryHelper.acorentIslandConnector` green (>15%) / red (<=15%) palette. */
internal fun originOsIslandProgressColors(batteryLevel: Int): OriginOsIslandColors =
    if (batteryLevel > ORIGIN_ISLAND_LOW_BATTERY_THRESHOLD) {
        OriginOsIslandColors(
            foregroundArgb = 0xFF29E680.toInt(),
            backgroundArgb = 0x4C29E680,
        )
    } else {
        OriginOsIslandColors(
            foregroundArgb = 0xFFE44C55.toInt(),
            backgroundArgb = 0x4CE44C55,
        )
    }

internal fun originOsIslandChipText(battery: BatteryParams): String {
    val level = vivoAggregateBatteryLevel(battery)
    return if (level >= 0) "$level%" else ""
}

internal fun originOsIslandBatteryText(battery: BatteryParams, chinese: Boolean): String = buildList {
    fun format(pod: PodParams, name: String) =
        "$name ${pod.battery.coerceIn(0, 100)}%${if (pod.isCharging) "⚡" else ""}"
    battery.left?.takeIf { it.isConnected }?.let { add(format(it, if (chinese) "左" else "L")) }
    battery.right?.takeIf { it.isConnected }?.let { add(format(it, if (chinese) "右" else "R")) }
    battery.case?.takeIf { it.isConnected }?.let { add(format(it, if (chinese) "盒" else "Case")) }
}.joinToString(" · ")

internal fun originOsIslandModeBadge(
    route: HuaweiDeviceRoute,
    ancMode: NoiseControlMode?,
    spatialMode: FreeClip2SpatialAudioMode?,
    chinese: Boolean,
): String? {
    if (route.supportsAnc && ancMode != null && ancMode.isKnown()) {
        return when (ancMode) {
            NoiseControlMode.NOISE_CANCELLATION -> if (chinese) "降噪" else "ANC"
            NoiseControlMode.TRANSPARENCY -> if (chinese) "通透" else "Awareness"
            NoiseControlMode.OFF -> if (chinese) "关闭" else "Off"
            else -> null
        }
    }
    if (route.supportsSpatialAudio && spatialMode != null) {
        return when (spatialMode) {
            FreeClip2SpatialAudioMode.FIXED -> if (chinese) "空间固定" else "Spatial"
            FreeClip2SpatialAudioMode.HEAD_TRACKING -> if (chinese) "头部追踪" else "Head Track"
            FreeClip2SpatialAudioMode.OFF -> if (chinese) "空间关闭" else "Spatial Off"
        }
    }
    return null
}

internal fun originOsIslandPermanentContent(
    battery: BatteryParams,
    route: HuaweiDeviceRoute,
    ancMode: NoiseControlMode?,
    spatialMode: FreeClip2SpatialAudioMode?,
    chinese: Boolean,
): String {
    val parts = mutableListOf<String>()
    originOsIslandBatteryText(battery, chinese).takeIf(String::isNotBlank)?.let(parts::add)
    originOsIslandModeBadge(route, ancMode, spatialMode, chinese)?.let(parts::add)
    return parts.joinToString(" · ").ifBlank { if (chinese) "已连接" else "Connected" }
}

internal fun nextOriginOsSpatialMode(current: FreeClip2SpatialAudioMode?): FreeClip2SpatialAudioMode =
    when (current) {
        null, FreeClip2SpatialAudioMode.OFF -> FreeClip2SpatialAudioMode.FIXED
        FreeClip2SpatialAudioMode.FIXED -> FreeClip2SpatialAudioMode.HEAD_TRACKING
        FreeClip2SpatialAudioMode.HEAD_TRACKING -> FreeClip2SpatialAudioMode.OFF
    }

internal fun resolveOriginOsIslandAction(
    route: HuaweiDeviceRoute,
    ancMode: NoiseControlMode?,
    spatialMode: FreeClip2SpatialAudioMode?,
    chinese: Boolean,
): OriginOsIslandActionSpec {
    if (route.supportsAnc) {
        val nextLabel = when (ancMode) {
            NoiseControlMode.NOISE_CANCELLATION ->
                if (route.supportsTransparency) {
                    if (chinese) "通透" else "Aware"
                } else {
                    if (chinese) "关闭" else "Off"
                }
            NoiseControlMode.TRANSPARENCY -> if (chinese) "关闭" else "Off"
            else -> if (chinese) "降噪" else "ANC"
        }
        return OriginOsIslandActionSpec(
            kind = OriginOsIslandActionKind.CYCLE_ANC,
            label = nextLabel,
        )
    }
    if (route.supportsSpatialAudio) {
        val next = nextOriginOsSpatialMode(spatialMode)
        val label = when (next) {
            FreeClip2SpatialAudioMode.FIXED -> if (chinese) "空间" else "Spatial"
            FreeClip2SpatialAudioMode.HEAD_TRACKING -> if (chinese) "追踪" else "Track"
            FreeClip2SpatialAudioMode.OFF -> if (chinese) "关闭" else "Off"
        }
        return OriginOsIslandActionSpec(
            kind = OriginOsIslandActionKind.CYCLE_SPATIAL,
            label = label,
            nextSpatialMode = next,
        )
    }
    return OriginOsIslandActionSpec(OriginOsIslandActionKind.NONE, "")
}

/**
 * OriginOS 7 原子岛 (Atomic Island / SuperX) publisher running inside `com.android.bluetooth`.
 *
 * `Bluetooth.apk` already holds `com.vivo.notification.ISLAND_NOTI_SUPPORT`, and
 * `VivoSuperXNotificationManager.isValidSuperXNotification` bypasses `mAllowAppSupportSuperXNoti`
 * whenever `notification.superx.islandNotify = true` and `notification.superx.island != null`.
 * Therefore both transient connect banners and permanent interactive capsules work with ZERO
 * `system_server` hooks.
 */
internal object OriginOsAtomicIslandBridge {
    private const val TAG = "HuaweiPods-OriginIsland"
    private const val CONNECT_CHANNEL_ID = "huaweipods_origin_island_connect"
    private const val LIVE_CHANNEL_ID = "huaweipods_origin_island_live"
    private const val CONNECT_TAG_PREFIX = "HuaweiPodsOriginIslandConnect"
    private const val LIVE_TAG_PREFIX = "HuaweiPodsOriginIslandLive"
    private const val CONNECT_NOTIFICATION_ID = -1000213
    private const val LIVE_NOTIFICATION_ID = -1000214

    private val activePermanentAddresses = ConcurrentHashMap.newKeySet<String>()

    private fun isChineseLocale(): Boolean =
        Locale.getDefault().language == Locale.CHINESE.language

    @SuppressLint("MissingPermission")
    fun showConnectionBanner(
        context: Context,
        device: BluetoothDevice,
        battery: BatteryParams,
        route: HuaweiDeviceRoute,
        prefs: SharedPreferences,
        clickPendingIntent: PendingIntent,
    ): Boolean {
        val address = device.address
        if (address.isBlank()) return false
        return runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false
            val chinese = isChineseLocale()
            val deviceName = device.notificationDisplayName()
            val level = vivoAggregateBatteryLevel(battery).coerceIn(0, 100)
            val colors = originOsIslandProgressColors(level)
            val islandIcon = loadIslandIcon(context, prefs, address, route)
            val connectedTitle = if (chinese) "已连接" else "Connected"
            val batteryLine = originOsIslandBatteryText(battery, chinese).ifBlank { deviceName }
            val progressText = "$level%"
            val progressSpan = SpannableString(progressText).apply {
                setSpan(ForegroundColorSpan(colors.foregroundArgb), 0, progressText.length, 33)
            }

            val baseInfos = Bundle().apply {
                putParcelable("notification.superx.baseInfos.icon", islandIcon)
                putCharSequence("notification.superx.baseInfos.title", "$deviceName · $connectedTitle")
                putCharSequence("notification.superx.baseInfos.content", batteryLine)
                putInt("notification.superx.baseInfos.subInfo", ORIGIN_ISLAND_SUBINFO_PROGRESS)
                putInt("notification.superx.baseInfos.subProgress", level)
                putInt("notification.superx.baseInfos.subProgressColor", colors.foregroundArgb)
                putInt("notification.superx.baseInfos.subProgressBgColor", colors.backgroundArgb)
                putCharSequence("notification.superx.baseInfos.progressContent", progressSpan)
            }

            val leftInfo = Bundle().apply {
                putParcelable("island.superx.leftInfo.icon", islandIcon)
            }
            val rightInfo = Bundle().apply {
                putInt("island.superx.rightInfo.progressValue", level)
                putInt("island.superx.rightInfo.progressColor", colors.foregroundArgb)
                putInt("island.superx.rightInfo.progressBgColor", colors.backgroundArgb)
            }
            val island = Bundle().apply {
                putInt("island.superx.leftTemplate", ORIGIN_ISLAND_LEFT_TEMPLATE_ICON)
                putBundle("island.superx.leftInfo", leftInfo)
                putInt("island.superx.rightTemplate", ORIGIN_ISLAND_RIGHT_TEMPLATE_PROGRESS)
                putBundle("island.superx.rightInfo", rightInfo)
                putInt("island.superx.template", ORIGIN_ISLAND_TEMPLATE_BASE)
                putBundle("island.superx.baseInfos", Bundle(baseInfos))
                putInt("island.superx.showTime", ORIGIN_ISLAND_CONNECT_SHOW_TIME_SEC)
            }

            val extras = Bundle().apply {
                putInt("notification.superx.operation", ORIGIN_ISLAND_OP_CREATE)
                putInt("notification.superx.template", ORIGIN_ISLAND_TEMPLATE_BASE)
                putBoolean("notification.superx.islandNotify", true)
                putBoolean("notification.superx.showNotify", false)
                putString("notification.superx.scene", "bluetooth")
                putString("notification.superx.eventInfo", "bluetooth")
                putParcelable("notification.superx.clickResp", clickPendingIntent)
                putBundle("notification.superx.island", island)
                putBundle("notification.superx.baseInfos", baseInfos)
            }

            ensureChannel(
                manager = manager,
                channelId = CONNECT_CHANNEL_ID,
                channelName = if (chinese) "华为耳机连接原子岛" else "HuaweiPods connect island",
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC,
            )

            val notification = Notification.Builder(context, CONNECT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(deviceName)
                .setContentText(batteryLine)
                .setContentIntent(clickPendingIntent)
                .setAutoCancel(true)
                .setExtras(extras)
                .build()

            manager.notify("$CONNECT_TAG_PREFIX$address", CONNECT_NOTIFICATION_ID, notification)
            Log.i(TAG, "OriginOS Atomic Island connect banner posted device=$address level=$level")
            true
        }.onFailure {
            Log.w(TAG, "OriginOS Atomic Island connect banner failed", it)
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun publishPermanentIsland(
        context: Context,
        device: BluetoothDevice,
        battery: BatteryParams,
        ancMode: NoiseControlMode?,
        spatialMode: FreeClip2SpatialAudioMode?,
        route: HuaweiDeviceRoute,
        prefs: SharedPreferences,
        clickPendingIntent: PendingIntent,
        forceCreate: Boolean = false,
    ): Boolean {
        val address = device.address
        if (address.isBlank()) return false
        return runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false
            val chinese = isChineseLocale()
            val deviceName = device.notificationDisplayName()
            val deviceRawName = runCatching { device.name }.getOrNull().orEmpty()
            val islandIcon = loadIslandIcon(context, prefs, address, route)
            val chipText = originOsIslandChipText(battery)
            val contentText = originOsIslandPermanentContent(
                battery = battery,
                route = route,
                ancMode = ancMode,
                spatialMode = spatialMode,
                chinese = chinese,
            )
            val actionSpec = resolveOriginOsIslandAction(route, ancMode, spatialMode, chinese)
            val liveTag = "$LIVE_TAG_PREFIX$address"
            val stillPresent = isLiveIslandPresent(manager, liveTag)
            if (stillPresent == false) {
                activePermanentAddresses.remove(address)
            }
            val operation = resolveOriginOsPermanentOperation(
                trackedActive = address in activePermanentAddresses,
                stillPresentInSystem = stillPresent,
                forceCreate = forceCreate,
            )

            val baseInfos = Bundle().apply {
                putParcelable("notification.superx.baseInfos.icon", islandIcon)
                putCharSequence("notification.superx.baseInfos.title", deviceName)
                putCharSequence("notification.superx.baseInfos.content", contentText)
                when (actionSpec.kind) {
                    OriginOsIslandActionKind.CYCLE_ANC -> {
                        val actionIntent = Intent(HuaweiPodsAction.ACTION_CYCLE_ANC).apply {
                            setPackage("com.android.bluetooth")
                            setIdentifier("OriginIslandAnc$address")
                            putExtra("address", address)
                            putExtra("device_name", deviceRawName)
                            encodeHuaweiDeviceRouteForBroadcast(route)?.let {
                                putExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE, it)
                            }
                            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        }
                        val actionPi = PendingIntent.getBroadcast(
                            context,
                            (address.hashCode() * 31) + 11,
                            actionIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                        putInt("notification.superx.baseInfos.subInfo", ORIGIN_ISLAND_SUBINFO_BUTTON)
                        putString(ORIGIN_ISLAND_SUB_TEXT_KEY, actionSpec.label)
                        putInt(ORIGIN_ISLAND_SUB_CAPSULE_BG_COLOR_KEY, ORIGIN_ISLAND_SUB_CAPSULE_BG_COLOR)
                        putInt(ORIGIN_ISLAND_SUB_TEXT_COLOR_KEY, ORIGIN_ISLAND_SUB_TEXT_COLOR)
                        putParcelable(ORIGIN_ISLAND_SUB_CLICK_RESP_KEY, actionPi)
                    }
                    OriginOsIslandActionKind.CYCLE_SPATIAL -> {
                        val nextMode = actionSpec.nextSpatialMode ?: FreeClip2SpatialAudioMode.FIXED
                        val actionIntent = Intent(HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_SET).apply {
                            setPackage("com.android.bluetooth")
                            setIdentifier("OriginIslandSpatial$address")
                            putExtra("address", address)
                            putExtra("device_name", deviceRawName)
                            putExtra(
                                HuaweiPodsAction.EXTRA_HUAWEI_SPATIAL_MODE,
                                encodeOriginOsSpatialExtra(nextMode),
                            )
                            encodeHuaweiDeviceRouteForBroadcast(route)?.let {
                                putExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE, it)
                            }
                            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        }
                        val actionPi = PendingIntent.getBroadcast(
                            context,
                            (address.hashCode() * 31) + 17,
                            actionIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                        putInt("notification.superx.baseInfos.subInfo", ORIGIN_ISLAND_SUBINFO_BUTTON)
                        putString(ORIGIN_ISLAND_SUB_TEXT_KEY, actionSpec.label)
                        putInt(ORIGIN_ISLAND_SUB_CAPSULE_BG_COLOR_KEY, ORIGIN_ISLAND_SUB_CAPSULE_BG_COLOR)
                        putInt(ORIGIN_ISLAND_SUB_TEXT_COLOR_KEY, ORIGIN_ISLAND_SUB_TEXT_COLOR)
                        putParcelable(ORIGIN_ISLAND_SUB_CLICK_RESP_KEY, actionPi)
                    }
                    OriginOsIslandActionKind.NONE -> {
                        val level = vivoAggregateBatteryLevel(battery)
                        if (level >= 0) {
                            val colors = originOsIslandProgressColors(level)
                            val progressText = "$level%"
                            val span = SpannableString(progressText).apply {
                                setSpan(ForegroundColorSpan(colors.foregroundArgb), 0, progressText.length, 33)
                            }
                            putInt("notification.superx.baseInfos.subInfo", ORIGIN_ISLAND_SUBINFO_PROGRESS)
                            putInt("notification.superx.baseInfos.subProgress", level)
                            putInt("notification.superx.baseInfos.subProgressColor", colors.foregroundArgb)
                            putInt("notification.superx.baseInfos.subProgressBgColor", colors.backgroundArgb)
                            putCharSequence("notification.superx.baseInfos.progressContent", span)
                        }
                    }
                }
            }

            val leftInfo = Bundle().apply {
                putParcelable("island.superx.leftInfo.icon", islandIcon)
            }
            val rightInfo = Bundle().apply {
                putCharSequence("island.superx.rightInfo.content", chipText)
            }
            val island = Bundle().apply {
                putBoolean("island.superx.permanent", true)
                putInt("island.superx.priority", ORIGIN_ISLAND_PERMANENT_PRIORITY)
                putInt("island.superx.leftTemplate", ORIGIN_ISLAND_LEFT_TEMPLATE_ICON)
                putBundle("island.superx.leftInfo", leftInfo)
                putInt("island.superx.rightTemplate", ORIGIN_ISLAND_RIGHT_TEMPLATE_TEXT)
                putBundle("island.superx.rightInfo", rightInfo)
                putInt("island.superx.template", ORIGIN_ISLAND_TEMPLATE_BASE)
                putBundle("island.superx.baseInfos", Bundle(baseInfos))
            }

            val extras = Bundle().apply {
                putInt("notification.superx.operation", operation)
                putInt("notification.superx.template", ORIGIN_ISLAND_TEMPLATE_BASE)
                putBoolean("notification.superx.islandNotify", true)
                putBoolean("notification.superx.showNotify", false)
                putString("notification.superx.scene", "bluetooth")
                putString("notification.superx.eventInfo", "bluetooth")
                putParcelable("notification.superx.clickResp", clickPendingIntent)
                putBundle("notification.superx.island", island)
                putBundle("notification.superx.baseInfos", baseInfos)
            }

            val lockscreenVisibility = if (ConfigManager.lockscreenNotificationEnabled()) {
                Notification.VISIBILITY_PUBLIC
            } else {
                Notification.VISIBILITY_SECRET
            }
            ensureChannel(
                manager = manager,
                channelId = LIVE_CHANNEL_ID,
                channelName = if (chinese) "华为耳机原子岛" else "HuaweiPods Atomic Island",
                lockscreenVisibility = lockscreenVisibility,
            )

            val notification = Notification.Builder(context, LIVE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(deviceName)
                .setContentText(contentText)
                .setContentIntent(clickPendingIntent)
                .setOngoing(true)
                .setVisibility(lockscreenVisibility)
                .setExtras(extras)
                .build()

            manager.notify("$LIVE_TAG_PREFIX$address", LIVE_NOTIFICATION_ID, notification)
            activePermanentAddresses.add(address)
            Log.d(
                TAG,
                "OriginOS Atomic Island permanent op=$operation device=$address chip=$chipText action=${actionSpec.kind}",
            )
            true
        }.onFailure {
            Log.w(TAG, "OriginOS Atomic Island permanent publish failed", it)
        }.getOrDefault(false)
    }

    fun cancelForAddress(context: Context, address: String) {
        if (address.isBlank()) return
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (activePermanentAddresses.remove(address)) {
                sendFinishHint(context, manager, "$LIVE_TAG_PREFIX$address", LIVE_NOTIFICATION_ID)
            }
            manager.cancel("$LIVE_TAG_PREFIX$address", LIVE_NOTIFICATION_ID)
            manager.cancel("$CONNECT_TAG_PREFIX$address", CONNECT_NOTIFICATION_ID)
        }.onFailure {
            Log.w(TAG, "OriginOS Atomic Island cancel failed address=$address", it)
        }
    }

    fun cancelAll(context: Context) {
        activePermanentAddresses.toList().forEach { address ->
            cancelForAddress(context, address)
        }
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.activeNotifications
                .filter {
                    (it.id == LIVE_NOTIFICATION_ID && it.tag?.startsWith(LIVE_TAG_PREFIX) == true) ||
                        (it.id == CONNECT_NOTIFICATION_ID && it.tag?.startsWith(CONNECT_TAG_PREFIX) == true)
                }
                .forEach { manager.cancel(it.tag, it.id) }
        }.onFailure {
            Log.w(TAG, "OriginOS Atomic Island scan/cancel failed", it)
        }
    }

    fun clearSessionState() {
        activePermanentAddresses.clear()
    }

    private fun isLiveIslandPresent(manager: NotificationManager, tag: String): Boolean? = runCatching {
        manager.activeNotifications.any { it.id == LIVE_NOTIFICATION_ID && it.tag == tag }
    }.getOrNull()

    private fun sendFinishHint(
        context: Context,
        manager: NotificationManager,
        tag: String,
        id: Int,
    ) {
        runCatching {
            val icon = Icon.createWithResource(context, android.R.drawable.stat_sys_data_bluetooth)
            val island = Bundle().apply {
                putInt("island.superx.leftTemplate", ORIGIN_ISLAND_LEFT_TEMPLATE_ICON)
                putBundle("island.superx.leftInfo", Bundle().apply {
                    putParcelable("island.superx.leftInfo.icon", icon)
                })
                putInt("island.superx.rightTemplate", ORIGIN_ISLAND_RIGHT_TEMPLATE_TEXT)
                putBundle("island.superx.rightInfo", Bundle().apply {
                    putCharSequence("island.superx.rightInfo.content", "")
                })
            }
            val extras = Bundle().apply {
                putInt("notification.superx.operation", ORIGIN_ISLAND_OP_FINISH)
                putInt("notification.superx.template", ORIGIN_ISLAND_TEMPLATE_BASE)
                putBoolean("notification.superx.islandNotify", true)
                putBoolean("notification.superx.showNotify", false)
                putString("notification.superx.scene", "bluetooth")
                putBundle("notification.superx.island", island)
            }
            val notification = Notification.Builder(context, LIVE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setExtras(extras)
                .build()
            manager.notify(tag, id, notification)
        }
    }

    private fun ensureChannel(
        manager: NotificationManager,
        channelId: String,
        channelName: String,
        lockscreenVisibility: Int,
    ) {
        val channel = NotificationChannel(
            channelId,
            channelName,
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            this.lockscreenVisibility = lockscreenVisibility
        }
        manager.createNotificationChannel(channel)
    }

    private fun loadIslandIcon(
        context: Context,
        prefs: SharedPreferences,
        address: String,
        route: HuaweiDeviceRoute,
    ): Icon {
        val moduleResources = ModuleResourceResolver.resources(context)
        val bitmap = PodImageLoader.loadNotificationBoxBitmap(
            context = context,
            prefs = prefs,
            address = address,
            verifiedRoute = route,
        ) ?: moduleResources?.let { resources ->
            BitmapFactory.decodeResource(resources, R.drawable.img_box)?.asNotificationIcon()
        }
        return if (bitmap != null) {
            Icon.createWithBitmap(bitmap)
        } else {
            Icon.createWithResource(context, android.R.drawable.stat_sys_data_bluetooth)
        }
    }
}
