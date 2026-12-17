package moe.chenxy.huaweipods.hook

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.l2hc.L2hcCodecTypes
import moe.chenxy.huaweipods.l2hc.shouldLoadL2hcHooks
import moe.chenxy.huaweipods.pods.huaweiDeviceRoute
import moe.chenxy.huaweipods.pods.isSupported
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction

/** ColorOS 17 蓝牙设置的默认三方耳机厂商白名单（`HfpAtVendorManager`）。 */
internal val COLOR_OS_SETTINGS_DEFAULT_3RD_VENDORS = listOf(2688, 1356, 301, 2016, 3686)

/** 与蓝牙设置相同的白名单解析：属性为逗号分隔的十六进制厂商 ID，缺省时使用内置列表。 */
internal fun colorOsSettingsThirdPartyVendors(property: String?): List<Int> {
    val raw = property?.trim().orEmpty()
    if (raw.isEmpty()) return COLOR_OS_SETTINGS_DEFAULT_3RD_VENDORS
    return raw.split(',').mapNotNull { token -> token.trim().takeIf(String::isNotEmpty)?.toIntOrNull(16) }
}

/**
 * ColorOS 蓝牙设置（`com.oplus.wirelesssettings`）集成。
 *
 * 蓝牙设置只对厂商 ID 在三方耳机白名单内的设备显示左右耳电量摘要和“耳机设置”入口，并把入口
 * 交给“我的设备”的三方耳机面板。这里仅在设置进程内让华为耳机通过白名单判断（不改动蓝牙栈的
 * 设备属性），电量摘要直接读取模块已写入系统的耳机电量；“耳机设置”则改为打开 HuaweiPods。
 */
@SuppressLint("MissingPermission")
object ColorOsWirelessSettingsHook : HookContext() {
    private const val TAG = "HuaweiPods-ColorOsWirelessSettings"
    private const val BLUETOOTH_NATIVE = "com.oplus.wirelesssettings.api.BluetoothNative"
    private const val HFP_AT_VENDOR_PROPERTY = "persist.bluetooth.3rd_earbuds_hfp_at_vendor"
    private const val MY_DEVICES_DETAIL_PANEL_ACTION = "com.oplus.mydevices.ACTION_DEVICE_DETAILED_PANEL"

    private val allowedVendors: List<Int> by lazy {
        colorOsSettingsThirdPartyVendors(
            runCatching {
                Class.forName("android.os.SystemProperties")
                    .getMethod("get", String::class.java, String::class.java)
                    .invoke(null, HFP_AT_VENDOR_PROPERTY, "") as? String
            }.getOrNull(),
        )
    }

    private val rewrite = ColorOsBatterySummaryInjector.Rewrite { text, triple ->
        ColorOsSettingsBatteryText.rewrite(text, triple.left, triple.right, triple.case, identityConfirmed = true)
            ?: ColorOsSettingsBatteryText.rewriteSingleValue(text, triple, identityConfirmed = true)
    }

    override fun onHook() {
        if (shouldLoadL2hcHooks(ConfigManager.l2hcEnabled())) {
            L2hcCodecTypes.installCreateFromType(module)
            L2hcCodecTypes.installCodecName(module)
        }
        runCatching { hookColorOsBatteryRows(TAG, rewrite) }
            .onFailure { Log.w(TAG, "Bluetooth settings identity hook unavailable", it) }
        currentApplicationOrNull()?.let { ColorOsBatterySummaryInjector.attach(it, TAG, rewrite) }
        runCatching { hookVendorId() }
            .onSuccess { Log.i(TAG, "Bluetooth settings vendor hook installed") }
            .onFailure { Log.w(TAG, "Bluetooth settings vendor hook unavailable", it) }
        runCatching { hookEarphoneEntryLaunch() }
            .onFailure { Log.w(TAG, "Bluetooth settings entry hook unavailable", it) }
        runCatching { hookBatterySummary() }
            .onSuccess { Log.i(TAG, "Bluetooth settings battery summary hook installed") }
            .onFailure { Log.w(TAG, "Bluetooth settings battery summary unavailable", it) }
        runCatching { hookBatterySummaryResume() }
            .onFailure { Log.w(TAG, "Bluetooth settings resume refresh unavailable", it) }
        runCatching { hookBatterySummarySetText() }
            .onSuccess { Log.i(TAG, "Bluetooth settings summary setText hook installed") }
            .onFailure { Log.w(TAG, "Bluetooth settings summary setText hook unavailable", it) }
    }

    /**
     * 设置列表行的电量摘要由宿主自己拼，只带左右耳（真机：`使用中，电量：左 100%，右 100%`），
     * 但同一份数据喂给连接弹窗时三段都在，说明缺的只是列表行的格式模板。
     *
     * 收模块电量广播 → 遍历窗口 → 用 [ColorOsSettingsBatteryText.rewrite] 补成 `左…，右…，盒…`；
     * 认不出是电量行就一个字符都不动。
     */
    private fun hookBatterySummary() {
        val onCreate = Application::class.java.getDeclaredMethod("onCreate")
        hookAfter(onCreate) {
            val app = instance as? Application ?: return@hookAfter
            ColorOsBatterySummaryInjector.attach(app, TAG, rewrite)
        }
    }

    /**
     * 只等电量广播的话，进页面前没有新广播就一直是宿主的老文本（缺盒子）。
     * 这里在每次 `onResume` 后补三刷，配合 [ColorOsBatterySnapshot] 的跨进程回填，
     * 冷启动页面也能立刻显示三段。
     */
    private fun hookBatterySummaryResume() {
        val onResume = Activity::class.java.getDeclaredMethod("onResume")
        hookAfter(onResume) {
            val activity = instance as? Activity ?: return@hookAfter
            ColorOsBatterySummaryInjector.attach(activity, TAG, rewrite)
        }
    }
    /**
     * 宿主每 15 秒重绑一次列表摘要，扫窗口会和它抢时序（改完立刻被覆盖）。
     * 在它写文本那一刻改写，顺序就固定了：宿主先算，我们改，TextView 收到的是三段。
     */
    private fun hookBatterySummarySetText() {
        val setText = TextView::class.java.getDeclaredMethod("setText", CharSequence::class.java)
        hookBefore(setText) {
            val view = instance as? TextView ?: return@hookBefore
            ColorOsBatterySummaryInjector.replacement(view, args[0] as? CharSequence, rewrite)
                ?.let { proceedWithArgs(it) }
        }
    }
    private fun hookVendorId() {
        val method = findMethod(BLUETOOTH_NATIVE, "getDeviceVendorId", BluetoothDevice::class.java)
        hookAfter(method) {
            val vendor = result as? Int ?: return@hookAfter
            if (vendor in allowedVendors) return@hookAfter
            val device = args.firstOrNull() as? BluetoothDevice ?: return@hookAfter
            if (!isHuaweiDevice(device)) return@hookAfter
            allowedVendors.firstOrNull()?.let { result = it }
        }
    }

    private fun hookEarphoneEntryLaunch() {
        val method = Activity::class.java.getDeclaredMethod(
            "startActivityForResult",
            Intent::class.java,
            Int::class.javaPrimitiveType,
            Bundle::class.java,
        )
        hookBefore(method) {
            val intent = args.getOrNull(0) as? Intent ?: return@hookBefore
            if (intent.action != MY_DEVICES_DETAIL_PANEL_ACTION) return@hookBefore
            val address = intent.getStringExtra("device_mac_info") ?: return@hookBefore
            val device = runCatching { BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address) }
                .getOrNull() ?: return@hookBefore
            if (!isHuaweiDevice(device)) return@hookBefore
            val popupIntent = Intent(HuaweiPodsAction.ACTION_SHOW_PODS_UI).apply {
                setPackage(BuildConfig.APPLICATION_ID)
                addCategory(Intent.CATEGORY_DEFAULT)
                putExtra(BluetoothDevice.EXTRA_DEVICE, device)
                putExtra("bluetoothaddress", device.address)
                putExtra("device_address", device.address)
                putExtra("navigate_page", "earphone_detail")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            Log.i(TAG, "Bluetooth settings earphone entry redirected to HuaweiPods")
            proceedWithArgs(popupIntent, -1, args.getOrNull(2))
        }
    }

    override fun onClose() {
        if (!runOnMainThreadBlocking { ColorOsBatterySummaryInjector.close() }) {
            Log.w(TAG, "Bluetooth settings summaries could not be restored on main thread")
        }
    }

    private fun isHuaweiDevice(device: BluetoothDevice): Boolean =
        runCatching { device.huaweiDeviceRoute().isSupported }.getOrDefault(false)
}
