package moe.chenxy.huaweipods.ui.components

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import moe.chenxy.huaweipods.HuaweiPodsApp
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.l2hc.L2hcConstants
import moe.chenxy.huaweipods.pods.FreeBuds7Setting
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.HuaweiEqualizerController
import moe.chenxy.huaweipods.pods.HuaweiEqualizerState
import moe.chenxy.huaweipods.pods.HuaweiSharedControlClient
import moe.chenxy.huaweipods.pods.HuaweiSharedControlPolicy
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

private data class FreeBuds6iPreset(val id: Int, val labelRes: Int)

private val freeBuds6iPresets = listOf(
    FreeBuds6iPreset(0x01, R.string.freebuds5_sound_effect_default),
    FreeBuds6iPreset(0x02, R.string.freebuds5_sound_effect_bass),
    FreeBuds6iPreset(0x03, R.string.freebuds5_sound_effect_treble),
    FreeBuds6iPreset(0x09, R.string.freebuds5_sound_effect_clear_voice),
)

/** FreeBuds 6i / SE 4 ANC 官方音效与自定义均衡器。 */
@Composable
fun FreeBuds6iControls(
    address: String,
    route: HuaweiDeviceRoute = HuaweiDeviceRoute.HUAWEI_FREEBUDS6I,
) {
    val context = LocalContext.current
    var equalizerState by remember(address, route) { mutableStateOf<HuaweiEqualizerState?>(null) }
    var reading by remember(address, route) { mutableStateOf(true) }
    var refreshGeneration by remember(address, route) { mutableIntStateOf(0) }

    fun refreshState() {
        refreshGeneration++
    }

    LifecycleResumeEffect(address, route, refreshGeneration) {
        var disposed = false
        reading = true
        val device = context.freeBuds6iBluetoothDevice(address)
        if (device != null) {
            HuaweiEqualizerController.requestState(
                context = context,
                device = device,
                route = route,
            ) { state ->
                if (!disposed) {
                    equalizerState = state?.takeIf { it.supported }
                    reading = false
                }
            }
        } else {
            reading = false
        }
        onPauseOrDispose { disposed = true }
    }

    val selectedPreset = freeBuds6iPresets.firstOrNull { it.id == equalizerState?.selectedId }
    val customSummary = when {
        reading -> stringResource(R.string.freebuds7i_state_unknown)
        equalizerState == null -> stringResource(R.string.huawei_equalizer_read_failed)
        equalizerState?.isCustom == true -> equalizerState?.selectedName
            ?: stringResource(R.string.freebuds7i_custom_equalizer)
        selectedPreset == null -> stringResource(R.string.huawei_equalizer_other_preset)
        else -> null
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        FreeBuds7iChoicePreference(
            title = stringResource(R.string.freebuds5_sound_effect),
            selected = selectedPreset,
            values = freeBuds6iPresets,
            label = { stringResource(it.labelRes) },
            summaryOverride = customSummary,
            onSelected = { preset, complete ->
                val device = context.freeBuds6iBluetoothDevice(address)
                if (device == null) {
                    complete(false)
                } else {
                    HuaweiEqualizerController.setBuiltInPreset(
                        context = context,
                        device = device,
                        route = route,
                        presetId = preset.id,
                    ) { success ->
                        if (success) {
                            refreshState()
                        }
                        complete(success)
                    }
                }
            },
        )
        if (!reading && equalizerState == null) {
            TextButton(
                text = stringResource(R.string.huawei_equalizer_retry),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 8.dp),
                onClick = ::refreshState,
            )
        }
        HuaweiEqualizerPreference(
            address = address,
            route = route,
            readback = equalizerState,
            requestOnMount = false,
            onCustomApplied = { refreshState() },
        )
    }
}

@Composable
internal fun PodConnectionControls(address: String, route: HuaweiDeviceRoute) {
    val context = LocalContext.current
    val device = remember(context, address) { context.freeBuds6iBluetoothDevice(address) } ?: return
    key(device, route) {
        PodConnectionControls(device, route)
    }
}

@Composable
private fun PodConnectionControls(device: BluetoothDevice, route: HuaweiDeviceRoute) {
    val context = LocalContext.current
    val is6i = route == HuaweiDeviceRoute.HUAWEI_FREEBUDS6I
    var activeCodec by remember { mutableStateOf<String?>(null) }
    var runtimeCodecMode by remember { mutableIntStateOf(ConfigManager.l2hcRuntimeCodecMode()) }
    var codecSerial by remember { mutableIntStateOf(0) }
    var readingCodec by remember { mutableStateOf(false) }
    var quality by remember { mutableStateOf<Boolean?>(null) }
    var dual by remember { mutableStateOf<Boolean?>(null) }
    var writing by remember { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    var active by remember { mutableStateOf(false) }

    DisposableEffect(context, device.address) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != HuaweiPodsAction.ACTION_L2HC_CODEC_STATE_CHANGED) return
                val sender = runCatching { sentFromPackage }.getOrNull()
                if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(intent.action, sender)) return
                val addr = intent.getStringExtra("address")
                if (!addr.isNullOrBlank() && !addr.equals(device.address, ignoreCase = true)) return
                intent.getStringExtra(HuaweiPodsAction.EXTRA_ACTIVE_CODEC)
                    ?.takeIf(String::isNotBlank)
                    ?.let { activeCodec = it }
                when (intent.getStringExtra(HuaweiPodsAction.EXTRA_CODEC_TARGET)) {
                    L2hcConstants.CODEC_TARGET_AAC -> runtimeCodecMode = L2hcConstants.CODEC_MODE_AAC
                    L2hcConstants.CODEC_TARGET_L2HC -> runtimeCodecMode = L2hcConstants.CODEC_MODE_L2HC
                }
            }
        }
        val filter = IntentFilter(HuaweiPodsAction.ACTION_L2HC_CODEC_STATE_CHANGED)
        runCatching { context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED) }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    fun switchCodecMode(mode: Int) {
        runtimeCodecMode = mode
        val prefs = context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
        ConfigManager.updateL2hcRuntimeCodecMode(prefs, HuaweiPodsApp.xposedService, mode)
        val target = if (mode == L2hcConstants.CODEC_MODE_AAC) {
            L2hcConstants.CODEC_TARGET_AAC
        } else {
            L2hcConstants.CODEC_TARGET_L2HC
        }
        Intent(HuaweiPodsAction.ACTION_L2HC_CODEC_SWITCH_REQUEST).apply {
            putExtra(HuaweiPodsAction.EXTRA_CODEC_TARGET, target)
            putExtra("address", device.address)
            setPackage("com.android.bluetooth")
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            context.sendIdentitySharingBroadcast(this)
        }
        Intent(HuaweiPodsAction.ACTION_CONFIG_CHANGED).apply {
            setPackage("com.android.bluetooth")
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            context.sendIdentitySharingBroadcast(this)
        }
    }

    fun readCodec() {
        if (readingCodec) return
        readingCodec = true
        val request = ++codecSerial
        Intent(HuaweiPodsAction.ACTION_L2HC_CODEC_STATE_QUERY).apply {
            putExtra("address", device.address)
            setPackage("com.android.bluetooth")
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            context.sendIdentitySharingBroadcast(this)
        }
        HuaweiSharedControlClient.request(context, device, route, HuaweiSharedControlPolicy.CODEC_READ) { response ->
            if (!active || request != codecSerial) return@request
            readingCodec = false
            activeCodec = response?.decodeToString()?.takeIf(String::isNotBlank)
            val current = activeCodec.orEmpty()
            if (current.startsWith("AAC", ignoreCase = true)) {
                runtimeCodecMode = L2hcConstants.CODEC_MODE_AAC
            } else if (current.startsWith("L2HC", ignoreCase = true)) {
                runtimeCodecMode = L2hcConstants.CODEC_MODE_L2HC
            }
        }
    }

    fun refresh() {
        val request = ++generation
        readCodec()
        if (!is6i) return
        HuaweiSharedControlClient.request(context, device, route, HuaweiSharedControlPolicy.QUALITY_READ) {
            if (active && request == generation) quality = it?.let(FreeBuds7Setting.HIGH_QUALITY::parse)
        }
        HuaweiSharedControlClient.request(context, device, route, HuaweiSharedControlPolicy.DUAL_READ) {
            if (active && request == generation) dual = it?.let(FreeBuds7Setting.AUTO_SWITCH::parse)
        }
    }

    fun change(operation: String, enabled: Boolean) {
        if (writing || !is6i) return
        val request = ++generation
        codecSerial++
        readingCodec = false
        writing = true
        HuaweiSharedControlClient.request(context, device, route, operation, enabled = enabled) { response ->
            if (!active || request != generation) return@request
            writing = false
            if (response == null) {
                Toast.makeText(context, R.string.connect_failed, Toast.LENGTH_SHORT).show()
            } else if (operation == HuaweiSharedControlPolicy.QUALITY_SET) {
                quality = FreeBuds7Setting.HIGH_QUALITY.parse(response)
            } else {
                dual = FreeBuds7Setting.AUTO_SWITCH.parse(response)
            }
            // 耳机可能同时调整另一项偏好，手机编码由系统单独协商。
            refresh()
        }
    }

    LifecycleResumeEffect(device) {
        active = true
        if (!writing) refresh()
        onPauseOrDispose {
            active = false
            generation++
            codecSerial++
            readingCodec = false
            writing = false
            activeCodec = null
            quality = null
            dual = null
        }
    }

    if (!is6i) {
        val codec = activeCodec
        if (ConfigManager.l2hcEnabled()) {
            val modeValues = listOf(L2hcConstants.CODEC_MODE_L2HC, L2hcConstants.CODEC_MODE_AAC)
            val modeOptions = listOf(
                stringResource(R.string.l2hc_runtime_codec_l2hc),
                stringResource(R.string.l2hc_runtime_codec_aac),
            )
            Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                OverlayDropdownPreference(
                    title = stringResource(R.string.l2hc_runtime_codec_title),
                    summary = if (!codec.isNullOrBlank()) {
                        stringResource(R.string.l2hc_runtime_codec_summary_active, codec)
                    } else {
                        stringResource(R.string.l2hc_runtime_codec_summary)
                    },
                    items = modeOptions,
                    selectedIndex = modeValues.indexOf(runtimeCodecMode).coerceAtLeast(0),
                    onSelectedIndexChange = { idx -> switchCodecMode(modeValues[idx]) },
                )
            }
        } else if (codec != null) {
            Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                BasicComponent(title = stringResource(R.string.freebuds6i_codec), summary = codec)
            }
        }
        return
    }
    val qualityFirst = quality
    if (qualityFirst != null) {
        SwitchPreference(
            title = stringResource(R.string.freebuds6i_quality_first),
            summary = activeCodec?.let { stringResource(R.string.freebuds6i_active_codec, it) },
            checked = qualityFirst,
            enabled = !writing,
            onCheckedChange = { enabled -> change(HuaweiSharedControlPolicy.QUALITY_SET, enabled) },
        )
    } else {
        activeCodec?.let {
            BasicComponent(title = stringResource(R.string.freebuds6i_codec), summary = it)
        }
    }
    dual?.let {
        SwitchPreference(
            title = stringResource(R.string.freebuds7i_dual_device),
            checked = it,
            enabled = !writing,
            onCheckedChange = { enabled -> change(HuaweiSharedControlPolicy.DUAL_SET, enabled) },
        )
    }
}

@SuppressLint("MissingPermission")
private fun Context.freeBuds6iBluetoothDevice(address: String) =
    takeIf { BluetoothAdapter.checkBluetoothAddress(address) }
        ?.getSystemService(BluetoothManager::class.java)
        ?.adapter
        ?.getRemoteDevice(address)
