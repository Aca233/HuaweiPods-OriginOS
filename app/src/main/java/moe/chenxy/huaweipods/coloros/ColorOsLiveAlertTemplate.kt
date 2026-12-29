package moe.chenxy.huaweipods.coloros

import android.app.PendingIntent
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal const val EXTRA_COLOROS_LIVE_ALERT_CAPSULE = "oplus.livealert.capsule"
internal const val EXTRA_COLOROS_LIVE_ALERT_CARD = "oplus.livealert.card"
internal const val EXTRA_COLOROS_LIVE_ALERT_DEVICE_ICON = "huaweipods_livealert_device_icon"
internal const val EXTRA_COLOROS_LIVE_ALERT_ACTION_PREFIX = "huaweipods_livealert_action_"
internal const val COLOROS_CUSTOM_LIVE_ALERT_MIN_SDK = 37

internal data class LiveAlertActionSpec(
    val label: String,
    val pendingIntent: PendingIntent,
)

internal fun shouldAttachColorOsCustomLiveAlertTemplate(
    sdkInt: Int,
    hasDeviceIcon: Boolean,
    chipText: String?,
): Boolean = sdkInt >= COLOROS_CUSTOM_LIVE_ALERT_MIN_SDK &&
    hasDeviceIcon &&
    !chipText.isNullOrBlank()

internal fun buildColorOsLiveAlertCapsuleJson(
    chipText: String,
    iconExtraKey: String = EXTRA_COLOROS_LIVE_ALERT_DEVICE_ICON,
): String = buildJsonObject {
    putJsonObject("capsuleData") {
        put("type", "t_sym")
        putJsonObject("firstIcon") {
            putJsonObject("Icon") {
                put("icon", "icon/$iconExtraKey")
                put("size", "SMALL")
                put("shape", "CIRCLE")
            }
        }
        putJsonObject("lastTitle") {
            put("text", chipText)
        }
    }
}.toString()

internal fun buildColorOsLiveAlertCardJson(
    title: String,
    contentText: String,
    subText: String?,
    actionLabels: List<String>,
    iconExtraKey: String = EXTRA_COLOROS_LIVE_ALERT_DEVICE_ICON,
    actionPiKeyPrefix: String = EXTRA_COLOROS_LIVE_ALERT_ACTION_PREFIX,
): String = buildJsonObject {
    putJsonObject("primaryData") {
        put("type", "t_standard")
        putJsonObject("icon") {
            putJsonObject("Icon") {
                put("icon", "icon/$iconExtraKey")
                put("shape", "SQUARE")
            }
        }
        putJsonObject("title") {
            put("text", title)
        }
        putJsonArray("labels") {
            add(
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("text", contentText)
                        },
                    )
                },
            )
            if (!subText.isNullOrBlank()) {
                add(
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("text", subText)
                            },
                        )
                    },
                )
            }
        }
    }
    putJsonObject("criticalData") {
        put("type", "t_sym_action")
        putJsonObject("firstIcon") {
            putJsonObject("Icon") {
                put("icon", "icon/$iconExtraKey")
                put("size", "SMALL")
            }
        }
        putJsonObject("firstTitle") {
            put("text", title)
        }
        putJsonObject("firstContent") {
            put("text", contentText)
        }
    }
    // Intentionally omit "subData" so ColorOS does not render the duplicated
    // top-right "assist" badge alongside the primary left device image.
    if (actionLabels.isNotEmpty()) {
        putJsonObject("extensionData") {
            put("type", "t_actions")
            put("arr", "eqd")
            putJsonArray("btns") {
                actionLabels.forEachIndexed { index, label ->
                    add(
                        buildJsonObject {
                            put("type", "TEXT_LABEL")
                            put("style", "BUTTON")
                            put("text", label)
                            put("desc", label)
                            put("intent", "pi/$actionPiKeyPrefix$index")
                        },
                    )
                }
            }
        }
    }
}.toString()

internal fun NotificationCompat.Builder.attachColorOsCustomLiveAlertTemplate(
    deviceIcon: Bitmap?,
    chipText: String?,
    title: String,
    contentText: String,
    subText: String?,
    actions: List<LiveAlertActionSpec>,
    sdkInt: Int = Build.VERSION.SDK_INT,
): NotificationCompat.Builder {
    if (!shouldAttachColorOsCustomLiveAlertTemplate(sdkInt, deviceIcon != null, chipText)) {
        return this
    }
    val extras = Bundle().apply {
        putString(
            EXTRA_COLOROS_LIVE_ALERT_CAPSULE,
            buildColorOsLiveAlertCapsuleJson(chipText!!),
        )
        putString(
            EXTRA_COLOROS_LIVE_ALERT_CARD,
            buildColorOsLiveAlertCardJson(
                title = title,
                contentText = contentText,
                subText = subText,
                actionLabels = actions.map(LiveAlertActionSpec::label),
            ),
        )
        putParcelable(
            EXTRA_COLOROS_LIVE_ALERT_DEVICE_ICON,
            Icon.createWithBitmap(deviceIcon!!),
        )
        actions.forEachIndexed { index, action ->
            putParcelable(
                "$EXTRA_COLOROS_LIVE_ALERT_ACTION_PREFIX$index",
                action.pendingIntent,
            )
        }
    }
    return addExtras(extras)
}
