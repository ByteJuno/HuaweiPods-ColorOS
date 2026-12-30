package moe.chenxy.huaweipods.ui.components

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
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
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.pods.FreeBuds7Setting
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.HuaweiEqualizerController
import moe.chenxy.huaweipods.pods.HuaweiEqualizerState
import moe.chenxy.huaweipods.pods.HuaweiSharedControlClient
import moe.chenxy.huaweipods.pods.HuaweiSharedControlPolicy
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.TextButton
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
    val connectionSettings = HuaweiSharedControlPolicy.supportsConnectionSettings(route)
    var activeCodec by remember { mutableStateOf<String?>(null) }
    var codecSerial by remember { mutableIntStateOf(0) }
    var readingCodec by remember { mutableStateOf(false) }
    var quality by remember { mutableStateOf<Boolean?>(null) }
    var dual by remember { mutableStateOf<Boolean?>(null) }
    var writing by remember { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    var active by remember { mutableStateOf(false) }

    fun readCodec() {
        if (readingCodec) return
        readingCodec = true
        val request = ++codecSerial
        HuaweiSharedControlClient.request(context, device, route, HuaweiSharedControlPolicy.CODEC_READ) { response ->
            if (!active || request != codecSerial) return@request
            readingCodec = false
            activeCodec = response?.decodeToString()?.takeIf(String::isNotBlank)
        }
    }

    fun refresh() {
        val request = ++generation
        readCodec()
        if (!connectionSettings) return
        HuaweiSharedControlClient.request(context, device, route, HuaweiSharedControlPolicy.QUALITY_READ) {
            if (active && request == generation) quality = it?.let(FreeBuds7Setting.HIGH_QUALITY::parse)
        }
        HuaweiSharedControlClient.request(context, device, route, HuaweiSharedControlPolicy.DUAL_READ) {
            if (active && request == generation) dual = it?.let(FreeBuds7Setting.AUTO_SWITCH::parse)
        }
    }

    fun change(operation: String, enabled: Boolean) {
        if (writing || !connectionSettings) return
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

    if (!connectionSettings) {
        activeCodec?.let { codec ->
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
