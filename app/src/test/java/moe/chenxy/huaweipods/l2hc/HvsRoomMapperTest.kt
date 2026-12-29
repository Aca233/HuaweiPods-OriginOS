package moe.chenxy.huaweipods.l2hc

import moe.chenxy.huaweipods.pods.FreeClip2SpatialScene
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import org.junit.Assert.assertEquals
import org.junit.Test

class HvsRoomMapperTest {
    @Test
    fun mapsAllScenesAndWearingModes() {
        assertEquals(0, HvsRoomMapper.mapRoomIndex(HvsRoomMapper.ROOM_FIDELITY, HvsRoomMapper.WEAR_IN_EAR))
        assertEquals(5, HvsRoomMapper.mapRoomIndex(HvsRoomMapper.ROOM_FIDELITY, HvsRoomMapper.WEAR_HALF_IN_EAR))
        assertEquals(6, HvsRoomMapper.mapRoomIndex(HvsRoomMapper.ROOM_BOOK, HvsRoomMapper.WEAR_HALF_IN_EAR))
        assertEquals(7, HvsRoomMapper.mapRoomIndex(HvsRoomMapper.ROOM_MOVIE, HvsRoomMapper.WEAR_HALF_IN_EAR))
        assertEquals(8, HvsRoomMapper.mapRoomIndex(HvsRoomMapper.ROOM_MUSIC, HvsRoomMapper.WEAR_HALF_IN_EAR))
        assertEquals(24, HvsRoomMapper.mapRoomIndex(HvsRoomMapper.ROOM_LOWPOWER, HvsRoomMapper.WEAR_OTHERS))
    }

    @Test
    fun convertsFreeClip2SpatialScenesBidirectionally() {
        FreeClip2SpatialScene.entries.forEach { scene ->
            val userRoom = HvsRoomMapper.sceneToUserRoom(scene)
            assertEquals(scene, HvsRoomMapper.userRoomToScene(userRoom))
        }
        assertEquals(HvsRoomMapper.ROOM_FIDELITY, HvsRoomMapper.sceneToUserRoom(FreeClip2SpatialScene.DEFAULT))
        assertEquals(HvsRoomMapper.ROOM_BOOK, HvsRoomMapper.sceneToUserRoom(FreeClip2SpatialScene.AUDIO_THEATER))
        assertEquals(HvsRoomMapper.ROOM_MOVIE, HvsRoomMapper.sceneToUserRoom(FreeClip2SpatialScene.CINEMA))
        assertEquals(HvsRoomMapper.ROOM_MUSIC, HvsRoomMapper.sceneToUserRoom(FreeClip2SpatialScene.CONCERT_HALL))
    }

    @Test
    fun resolvesWearingModeForProductNamesAndRoutes() {
        assertEquals(HvsRoomMapper.WEAR_HALF_IN_EAR, HvsRoomMapper.wearingModeForProductName("HUAWEI FreeClip 2"))
        assertEquals(HvsRoomMapper.WEAR_IN_EAR, HvsRoomMapper.wearingModeForProductName("HUAWEI FreeBuds 6i"))
        assertEquals(HvsRoomMapper.WEAR_HALF_IN_EAR, HvsRoomMapper.wearingModeForProductName("HUAWEI FreeBuds 6"))
        assertEquals(HvsRoomMapper.WEAR_HEADSET, HvsRoomMapper.wearingModeForProductName("HUAWEI FreeLace Pro 2"))
        assertEquals(HvsRoomMapper.WEAR_HALF_IN_EAR, HvsRoomMapper.wearingModeForRoute(HuaweiDeviceRoute.HUAWEI_FREECLIP2))
    }

    @Test
    fun clampsOutOfRangeValuesSafely() {
        assertEquals(HvsRoomMapper.DEFAULT_WEAR, HvsRoomMapper.clampWearingMode(-1))
        assertEquals(HvsRoomMapper.DEFAULT_WEAR, HvsRoomMapper.clampWearingMode(99))
        assertEquals(HvsRoomMapper.ROOM_FIDELITY, HvsRoomMapper.normalizeUserRoom(-5))
        assertEquals(HvsRoomMapper.ROOM_FIDELITY, HvsRoomMapper.normalizeUserRoom(5))
    }
}
