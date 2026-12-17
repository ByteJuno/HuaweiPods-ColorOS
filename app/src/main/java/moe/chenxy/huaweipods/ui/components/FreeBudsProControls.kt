package moe.chenxy.huaweipods.ui.components

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.HuaweiSharedControlClient
import moe.chenxy.huaweipods.pods.ProSetting
import top.yukonga.miuix.kmp.preference.ArrowPreference

@SuppressLint("MissingPermission")
@Composable
internal fun FreeBudsProControls(address: String) = key(address) {
    val context = LocalContext.current
    val owner = LocalView.current.findViewTreeLifecycleOwner()
    val device = remember(address) {
        if (BluetoothAdapter.checkBluetoothAddress(address)) {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address)
        } else null
    }
    val values = remember { mutableStateMapOf<ProSetting, Int>() }
    var revision by remember { mutableIntStateOf(0) }
    var pending by remember { mutableIntStateOf(0) }
    var active by remember { mutableStateOf(false) }
    val available = active && device != null && pending == 0

    fun request(setting: ProSetting, target: Int? = null, onComplete: ((Boolean) -> Unit)? = null) {
        if (device == null || !active || (target != null && (!available || setting !in values))) {
            onComplete?.invoke(false)
            return
        }
        val token = revision
        pending++
        HuaweiSharedControlClient.request(
            context, device, HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO, setting.operation, proValue = target,
        ) result@{ result ->
            if (!active || token != revision) return@result
            pending--
            val actual = result?.singleOrNull()?.toInt()?.and(255)?.takeIf { it in setting.choices }
            if (actual != null) values[setting] = actual else values.remove(setting)
            onComplete?.invoke(actual != null && actual == target)
        }
    }

    fun refresh() {
        if (!active || pending != 0) return
        revision++
        values.clear()
        ProSetting.entries.forEach { request(it) }
    }
    DisposableEffect(owner) {
        fun resume() {
            if (!active) {
                active = true
                refresh()
            }
        }
        fun pause() {
            active = false
            revision++
            pending = 0
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resume()
            if (event == Lifecycle.Event.ON_PAUSE) pause()
        }
        owner?.lifecycle?.addObserver(observer)
        if (owner == null || owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) resume()
        onDispose {
            owner?.lifecycle?.removeObserver(observer)
            pause()
        }
    }

    val loading = pending > 0 && values.size < ProSetting.entries.size
    val unknown = stringResource(if (loading) R.string.freeclip2_settings_loading else R.string.freeclip2_settings_unknown)
    Column {
        ArrowPreference(
            title = stringResource(R.string.onboarding_refresh),
            summary = if (values.size == ProSetting.entries.size) stringResource(R.string.huawei_gesture_readback_hint) else unknown,
            enabled = available,
            onClick = { refresh() },
        )
        // Drop any open choice dialog when leaving the screen or refreshing a new session.
        key(revision) {
            for (setting in listOf(ProSetting.LEFT, ProSetting.RIGHT, ProSetting.CYCLE)) {
                if (setting == ProSetting.CYCLE && values[ProSetting.LEFT] != 10 && values[ProSetting.RIGHT] != 10) continue
                key(setting) {
                    EnumPreference(
                        title = stringResource(when (setting) {
                            ProSetting.LEFT -> R.string.huawei_gesture_left_long_press
                            ProSetting.RIGHT -> R.string.huawei_gesture_right_long_press
                            else -> R.string.pro_cycle
                        }),
                        selected = values[setting],
                        values = setting.choices,
                        label = { stringResource(proLabel(setting, it)) },
                        available = available && setting in values,
                        onSelected = { value, done -> request(setting, value, done) },
                    )
                }
            }
        }
        for (setting in listOf(ProSetting.WEAR, ProSetting.DUAL)) {
            FeatureToggle(
                titleRes = if (setting == ProSetting.WEAR) R.string.huawei_gesture_wear_detection else R.string.freeclip2_dual_device,
                value = values[setting]?.let { it == 1 },
                summary = if (setting in values) null else unknown,
                available = available,
                onChange = { enabled, done -> request(setting, if (enabled) 1 else 0, done) },
            )
        }
    }
}

private fun proLabel(setting: ProSetting, value: Int): Int = if (setting == ProSetting.CYCLE) {
    when (value) {
        1 -> R.string.pro_cycle_anc_off
        2 -> R.string.pro_cycle_all
        3 -> R.string.pro_cycle_anc_ambient
        else -> R.string.pro_cycle_ambient_off
    }
} else {
    when (value) {
        10 -> R.string.huawei_gesture_action_noise_control
        0 -> R.string.huawei_gesture_action_voice_assistant
        else -> R.string.huawei_gesture_action_none
    }
}
