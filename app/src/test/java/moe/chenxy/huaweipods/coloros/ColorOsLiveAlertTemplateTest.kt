package moe.chenxy.huaweipods.coloros

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorOsLiveAlertTemplateTest {
    @Test
    fun `template attaches only on api 37 and above with icon and chip text`() {
        assertFalse(shouldAttachColorOsCustomLiveAlertTemplate(36, hasDeviceIcon = true, chipText = "65%"))
        assertTrue(shouldAttachColorOsCustomLiveAlertTemplate(37, hasDeviceIcon = true, chipText = "65%"))
        assertTrue(shouldAttachColorOsCustomLiveAlertTemplate(38, hasDeviceIcon = true, chipText = "100%"))
        assertFalse(shouldAttachColorOsCustomLiveAlertTemplate(37, hasDeviceIcon = false, chipText = "65%"))
        assertFalse(shouldAttachColorOsCustomLiveAlertTemplate(37, hasDeviceIcon = true, chipText = null))
        assertFalse(shouldAttachColorOsCustomLiveAlertTemplate(37, hasDeviceIcon = true, chipText = "   "))
    }

    @Test
    fun `capsule json uses device icon extra and chip text`() {
        val root = Json.parseToJsonElement(buildColorOsLiveAlertCapsuleJson("65%")).jsonObject
        val capsule = root.getValue("capsuleData").jsonObject
        assertEquals("t_sym", capsule["type"]?.jsonPrimitive?.content)
        val icon = capsule.getValue("firstIcon").jsonObject.getValue("Icon").jsonObject
        assertEquals("icon/huaweipods_livealert_device_icon", icon["icon"]?.jsonPrimitive?.content)
        assertEquals("SMALL", icon["size"]?.jsonPrimitive?.content)
        assertEquals("CIRCLE", icon["shape"]?.jsonPrimitive?.content)
        val lastTitle = capsule.getValue("lastTitle").jsonObject
        assertEquals("65%", lastTitle["text"]?.jsonPrimitive?.content)
    }

    @Test
    fun `card json omits subData and builds single label row without subText`() {
        val root = Json.parseToJsonElement(
            buildColorOsLiveAlertCardJson(
                title = "FreeClip",
                contentText = "L 65%  R 98%  耳机盒 63%",
                subText = null,
                actionLabels = emptyList(),
            ),
        ).jsonObject

        assertNull(root["subData"])
        assertNull(root["extensionData"])

        val primary = root.getValue("primaryData").jsonObject
        assertEquals("t_standard", primary["type"]?.jsonPrimitive?.content)
        val primaryIcon = primary.getValue("icon").jsonObject.getValue("Icon").jsonObject
        assertEquals("icon/huaweipods_livealert_device_icon", primaryIcon["icon"]?.jsonPrimitive?.content)
        assertEquals("SQUARE", primaryIcon["shape"]?.jsonPrimitive?.content)
        assertEquals("FreeClip", primary.getValue("title").jsonObject["text"]?.jsonPrimitive?.content)

        val labels = primary.getValue("labels").jsonArray
        assertEquals(1, labels.size)
        assertEquals(
            "L 65%  R 98%  耳机盒 63%",
            labels[0].jsonArray[0].jsonObject["text"]?.jsonPrimitive?.content,
        )

        val critical = root.getValue("criticalData").jsonObject
        assertEquals("t_sym_action", critical["type"]?.jsonPrimitive?.content)
        assertEquals(
            "icon/huaweipods_livealert_device_icon",
            critical.getValue("firstIcon").jsonObject.getValue("Icon").jsonObject["icon"]?.jsonPrimitive?.content,
        )
        assertEquals("SMALL", critical.getValue("firstIcon").jsonObject.getValue("Icon").jsonObject["size"]?.jsonPrimitive?.content)
        assertEquals("FreeClip", critical.getValue("firstTitle").jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals("L 65%  R 98%  耳机盒 63%", critical.getValue("firstContent").jsonObject["text"]?.jsonPrimitive?.content)
    }

    @Test
    fun `card json includes subText row and action buttons with pi extras`() {
        val root = Json.parseToJsonElement(
            buildColorOsLiveAlertCardJson(
                title = "FreeBuds \"Pro\"",
                contentText = "L 80%  R 80%",
                subText = "降噪 · 低时延已开启",
                actionLabels = listOf("切换通透", "关闭低时延"),
            ),
        ).jsonObject

        assertNull(root["subData"])

        val primary = root.getValue("primaryData").jsonObject
        assertEquals("FreeBuds \"Pro\"", primary.getValue("title").jsonObject["text"]?.jsonPrimitive?.content)
        val labels = primary.getValue("labels").jsonArray
        assertEquals(2, labels.size)
        assertEquals("L 80%  R 80%", labels[0].jsonArray[0].jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals("降噪 · 低时延已开启", labels[1].jsonArray[0].jsonObject["text"]?.jsonPrimitive?.content)

        val ext = root.getValue("extensionData").jsonObject
        assertEquals("t_actions", ext["type"]?.jsonPrimitive?.content)
        assertEquals("eqd", ext["arr"]?.jsonPrimitive?.content)
        val btns = ext.getValue("btns").jsonArray
        assertEquals(2, btns.size)

        val btn0 = btns[0].jsonObject
        assertEquals("TEXT_LABEL", btn0["type"]?.jsonPrimitive?.content)
        assertEquals("BUTTON", btn0["style"]?.jsonPrimitive?.content)
        assertEquals("切换通透", btn0["text"]?.jsonPrimitive?.content)
        assertEquals("切换通透", btn0["desc"]?.jsonPrimitive?.content)
        assertEquals("pi/huaweipods_livealert_action_0", btn0["intent"]?.jsonPrimitive?.content)

        val btn1 = btns[1].jsonObject
        assertEquals("关闭低时延", btn1["text"]?.jsonPrimitive?.content)
        assertEquals("pi/huaweipods_livealert_action_1", btn1["intent"]?.jsonPrimitive?.content)
    }

    @Test
    fun `card json treats blank subText as absent`() {
        val root = Json.parseToJsonElement(
            buildColorOsLiveAlertCardJson(
                title = "FreeClip",
                contentText = "L 65%",
                subText = "   ",
                actionLabels = emptyList(),
            ),
        ).jsonObject

        val labels = root.getValue("primaryData").jsonObject.getValue("labels").jsonArray
        assertEquals(1, labels.size)
    }
}
