package moe.chenxy.huaweipods.l2hc

import java.util.Locale
import moe.chenxy.huaweipods.pods.FreeClip2SpatialScene
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute

/**
 * HVS 1.5 房间/声场模式到 25 组 NV 配置索引的映射（移植自 CodecInjectorL2HC）。
 *
 * `roomIndex = userRoomMode + scene * wearingModeIndex`（默认 scene=5, productCount=5）：
 * - 0..4   HVS_INEAR_*       (FIDELITY/BOOK/MOVIE/MUSIC/LOWPOWER)
 * - 5..9   HVS_HALF_INEAR_*  (FreeClip / FreeClip 2 默认)
 * - 10..14 HVS_HEADPHONE_*
 * - 15..19 HVS_GLASSES_*
 * - 20..24 HVS_OTHERS_*
 */
object HvsRoomMapper {
    const val WEAR_IN_EAR = 0
    const val WEAR_HALF_IN_EAR = 1
    const val WEAR_HEADSET = 2
    const val WEAR_GLASSES = 3
    const val WEAR_OTHERS = 4
    const val DEFAULT_WEAR = WEAR_HALF_IN_EAR

    const val ROOM_FIDELITY = 0
    const val ROOM_BOOK = 1
    const val ROOM_MOVIE = 2
    const val ROOM_MUSIC = 3
    const val ROOM_LOWPOWER = 4

    const val DEFAULT_SCENE_COUNT = 5
    const val DEFAULT_PRODUCT_COUNT = 5
    const val MAX_ROOM_INDEX = 24

    fun clampWearingMode(value: Int): Int =
        if (value !in WEAR_IN_EAR..WEAR_OTHERS) DEFAULT_WEAR else value

    fun normalizeUserRoom(room: Int): Int =
        if (room !in ROOM_FIDELITY..ROOM_LOWPOWER) ROOM_FIDELITY else room

    fun wearingModeForProductName(name: String?): Int {
        val lower = name?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (lower.isEmpty()) return -1
        return when {
            lower.contains("freeclip") -> WEAR_HALF_IN_EAR
            lower.contains("freebuds 6i") -> WEAR_IN_EAR
            lower.contains("freebuds 6") -> WEAR_HALF_IN_EAR
            lower.contains("freebuds 5") -> WEAR_HALF_IN_EAR
            lower.contains("lipstick 2") -> WEAR_HALF_IN_EAR
            lower.contains("freebuds 7") -> WEAR_IN_EAR
            lower.contains("freebuds pro") -> WEAR_IN_EAR
            lower.contains("freebuds neo") -> WEAR_IN_EAR
            lower.contains("eyewear 2") -> WEAR_IN_EAR
            lower.contains("freelace pro 2") -> WEAR_HEADSET
            lower == "sax" || lower.contains("huawei sax") -> WEAR_IN_EAR
            else -> -1
        }
    }

    fun wearingModeForRoute(route: HuaweiDeviceRoute, deviceName: String? = null): Int {
        val fromName = wearingModeForProductName(deviceName)
        if (fromName >= 0) return fromName
        return when (route) {
            HuaweiDeviceRoute.HUAWEI_FREECLIP,
            HuaweiDeviceRoute.HUAWEI_FREECLIP2,
            -> WEAR_HALF_IN_EAR
            else -> DEFAULT_WEAR
        }
    }

    fun sceneToUserRoom(scene: FreeClip2SpatialScene): Int = when (scene) {
        FreeClip2SpatialScene.DEFAULT -> ROOM_FIDELITY
        FreeClip2SpatialScene.AUDIO_THEATER -> ROOM_BOOK
        FreeClip2SpatialScene.CINEMA -> ROOM_MOVIE
        FreeClip2SpatialScene.CONCERT_HALL -> ROOM_MUSIC
    }

    fun userRoomToScene(userRoom: Int): FreeClip2SpatialScene = when (normalizeUserRoom(userRoom)) {
        ROOM_BOOK -> FreeClip2SpatialScene.AUDIO_THEATER
        ROOM_MOVIE -> FreeClip2SpatialScene.CINEMA
        ROOM_MUSIC -> FreeClip2SpatialScene.CONCERT_HALL
        else -> FreeClip2SpatialScene.DEFAULT
    }

    fun mapRoomIndex(
        userRoom: Int,
        wearingMode: Int,
        sceneCount: Int = DEFAULT_SCENE_COUNT,
        productCount: Int = DEFAULT_PRODUCT_COUNT,
    ): Int {
        val roomMode = normalizeUserRoom(userRoom)
        val wear = clampWearingMode(wearingMode)
        val safeScene = if (sceneCount > 0) sceneCount else DEFAULT_SCENE_COUNT
        val safeProductCount = if (productCount > 0) productCount else DEFAULT_PRODUCT_COUNT
        val index = if (wear >= safeProductCount) roomMode else roomMode + safeScene * wear
        return if (index in 0..MAX_ROOM_INDEX) index else roomMode
    }
}
