package moe.chenxy.huaweipods.hook

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import java.lang.reflect.Method
import java.util.Locale
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import moe.chenxy.huaweipods.platform.RomFamily
import moe.chenxy.huaweipods.platform.RomIntegrationPolicy

/**
 * ColorOS 蓝牙佩戴检测闸门与音频/通信路由控制器（运行于 `com.android.bluetooth`）。
 *
 * 1. Hook `OplusBluetoothWearCheck.setActiveCheck(...)` 与
 *    `OplusActiveDeviceManagerExtImpl.oplusSet{A2dp,Hfp}ActiveDevice(...)`，
 *    当耳机被锁定到其他主机（如 PC）或开启佩戴检测且双耳摘下时，阻止系统重新激活耳机。
 * 2. 提供主动摘除/恢复 A2DP + HFP + `AudioManager` 通信设备的入口，覆盖媒体、通话与录音路由。
 * 3. 在不支持 OPLUS 扩展类的 ROM 上全部静默降级，绝不中断系统蓝牙进程。
 */
object ColorOsBluetoothWearGateHook : HookContext() {
    private const val TAG = "HuaweiPods-ColorOsWearGate"
    private const val OPLUS_BT_FACTORY_CLASS = "com.oplus.bluetooth.common.OplusBTFactory"
    private const val WEAR_CHECK_CLASS =
        "com.oplus.bluetooth.feature.wearcheck.OplusBluetoothWearCheck"
    private const val ADM_EXT_CLASS =
        "com.oplus.bluetooth.btservice.OplusActiveDeviceManagerExtImpl"
    private const val A2DP_SERVICE_CLASS = "com.android.bluetooth.a2dp.A2dpService"
    private const val HEADSET_SERVICE_CLASS = "com.android.bluetooth.hfp.HeadsetService"
    private const val ADAPTER_SERVICE_CLASS = "com.android.bluetooth.btservice.AdapterService"
    private const val FEATURE_CACHE_CLASS = "com.oplus.bluetooth.common.OplusFeatureCache"
    private const val FEATURE_INTERFACE_CLASS = "com.oplus.bluetooth.common.IOplusCommonFeature"
    private const val A2DP_EXT_INTERFACE_CLASS =
        "com.oplus.bluetooth.common.interfaces.IOplusA2dpServiceExt"
    private const val AUDIO_STATE_DISCONNECTED = 10
    private const val ZERO_MAC = "00:00:00:00:00:00"
    private const val DUMMY_ANDROID_MAC = "02:00:00:00:00:00"
    private val MAC_REGEX = Regex("^[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}$")

    private val suppressedAddresses = ConcurrentHashMap.newKeySet<String>()
    private val wearCheckHooked = AtomicBoolean(false)
    private val admExtHooked = AtomicBoolean(false)
    @Volatile
    private var a2dpServiceRef: Any? = null
    @Volatile
    private var headsetServiceRef: Any? = null
    @Volatile
    private var adapterServiceRef: Any? = null

    private val isColorOs: Boolean by lazy {
        RomIntegrationPolicy.detect(Build.MANUFACTURER, Build.BRAND) == RomFamily.COLOR_OS
    }

    override fun onHook() {
        if (!isColorOs) return
        hookServiceConstructors()
        hookOplusBtFactory()
        tryInstallOplusHooks(appClassLoader, logMissing = false)
    }

    override fun onClose() {
        suppressedAddresses.clear()
        wearCheckHooked.set(false)
        admExtHooked.set(false)
        a2dpServiceRef = null
        headsetServiceRef = null
        adapterServiceRef = null
    }

    private fun tryInstallOplusHooks(classLoader: ClassLoader, logMissing: Boolean) {
        if (!wearCheckHooked.get()) {
            hookOplusWearCheck(classLoader, logMissing)
        }
        if (!admExtHooked.get()) {
            hookOplusActiveDeviceManagerExt(classLoader, logMissing)
        }
    }

    private fun hookOplusBtFactory() {
        runCatching {
            val factoryClass = findClass(OPLUS_BT_FACTORY_CLASS)
            val newInstance = runCatching {
                factoryClass.getDeclaredMethod("newInstance", String::class.java, String::class.java)
            }.getOrNull()
            if (newInstance != null) {
                newInstance.isAccessible = true
                hookAfter(newInstance) {
                    if (isClosedForTest()) return@hookAfter
                    val loader = result?.javaClass?.classLoader
                        ?: factoryClass.classLoader
                        ?: appClassLoader
                    tryInstallOplusHooks(loader, logMissing = true)
                }
            }
            val getInstance = runCatching {
                factoryClass.getDeclaredMethod("getInstance")
            }.getOrNull()
            if (getInstance != null) {
                getInstance.isAccessible = true
                hookAfter(getInstance) {
                    if (isClosedForTest() || (wearCheckHooked.get() && admExtHooked.get())) {
                        return@hookAfter
                    }
                    val loader = result?.javaClass?.classLoader
                        ?: factoryClass.classLoader
                        ?: appClassLoader
                    tryInstallOplusHooks(loader, logMissing = false)
                }
            }
            if (newInstance != null || getInstance != null) {
                Log.i(
                    TAG,
                    "Hooked OplusBTFactory newInstance=${newInstance != null} getInstance=${getInstance != null}",
                )
            }
        }.onFailure { error ->
            Log.d(TAG, "OplusBTFactory hook unavailable: ${error.javaClass.simpleName}")
        }
    }

    fun isActivationSuppressed(address: String?): Boolean {
        val normalized = address?.trim()?.uppercase(Locale.ROOT) ?: return false
        return normalized in suppressedAddresses
    }

    fun clearDevice(address: String?) {
        val normalized = address?.trim()?.uppercase(Locale.ROOT) ?: return
        suppressedAddresses.remove(normalized)
    }

    @SuppressLint("MissingPermission")
    fun suppressAudioRoute(
        context: Context,
        device: BluetoothDevice,
        suppressNoisyIntent: Boolean,
    ) {
        if (!isColorOs) return
        val address = runCatching { device.address?.uppercase(Locale.ROOT) }.getOrNull() ?: return
        suppressedAddresses.add(address)
        Log.i(TAG, "Suppressing ColorOS audio route address=$address suppressNoisy=$suppressNoisyIntent")

        val a2dp = resolveA2dpService(context)
        if (a2dp != null && isMatchingActiveDevice(a2dp, address)) {
            removeA2dpActiveDevice(context, a2dp, suppressNoisyIntent)
        }

        val headset = resolveHeadsetService(context)
        if (headset != null && isMatchingActiveDevice(headset, address)) {
            removeHeadsetActiveDevice(headset, device)
        }

        clearCommunicationDeviceIfNeeded(context, address, headset)
    }

    @SuppressLint("MissingPermission")
    fun restoreAudioRoute(context: Context, device: BluetoothDevice) {
        if (!isColorOs) return
        val address = runCatching { device.address?.uppercase(Locale.ROOT) }.getOrNull() ?: return
        val wasSuppressed = suppressedAddresses.remove(address)
        if (wasSuppressed) {
            Log.i(TAG, "Restoring ColorOS audio route address=$address")
        }

        val a2dp = resolveA2dpService(context)
        if (
            a2dp != null &&
            getConnectionState(a2dp, device) == BluetoothProfile.STATE_CONNECTED &&
            getActiveDevice(a2dp) == null
        ) {
            setActiveDevice(a2dp, device, "A2DP")
        }

        val headset = resolveHeadsetService(context)
        if (
            headset != null &&
            getConnectionState(headset, device) == BluetoothProfile.STATE_CONNECTED &&
            getActiveDevice(headset) == null
        ) {
            setActiveDevice(headset, device, "HFP")
        }
    }

    @SuppressLint("MissingPermission")
    fun resolveLocalBluetoothAddress(context: Context): String? {
        val adapterService = resolveAdapterService(context)
        if (adapterService != null) {
            val fromProperties = runCatching {
                val props = adapterService.javaClass.findMethod("getAdapterProperties")
                    .invoke(adapterService) ?: return@runCatching null
                val field = props.javaClass.getDeclaredField("mAddress")
                    .apply { isAccessible = true }
                val bytes = field.get(props) as? ByteArray ?: return@runCatching null
                if (bytes.size != 6) return@runCatching null
                bytes.joinToString(":") { "%02X".format(Locale.ROOT, it.toInt() and 0xFF) }
            }.getOrNull()
            normalizeUsableMac(fromProperties)?.let { return it }
        }
        val fromAdapter = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.address
        }.getOrNull()
        return normalizeUsableMac(fromAdapter)
    }

    private fun hookServiceConstructors() {
        listOf(
            A2DP_SERVICE_CLASS to { ref: Any -> a2dpServiceRef = ref },
            HEADSET_SERVICE_CLASS to { ref: Any -> headsetServiceRef = ref },
            ADAPTER_SERVICE_CLASS to { ref: Any -> adapterServiceRef = ref },
        ).forEach { (className, store) ->
            runCatching {
                val clazz = findClass(className)
                clazz.declaredConstructors.forEach { ctor ->
                    ctor.isAccessible = true
                    hookConstructorAfter(ctor) {
                        val ref = instance ?: return@hookConstructorAfter
                        store(ref)
                        if (!isClosedForTest()) {
                            tryInstallOplusHooks(
                                ref.javaClass.classLoader ?: appClassLoader,
                                logMissing = false,
                            )
                        }
                    }
                }
            }.onFailure {
                Log.w(TAG, "Unable to hook constructor for $className", it)
            }
        }
    }

    private fun hookOplusWearCheck(classLoader: ClassLoader, logMissing: Boolean) {
        runCatching {
            val wearCheckClass = Class.forName(WEAR_CHECK_CLASS, false, classLoader)
            val methods = wearCheckClass.declaredMethods.filter { method ->
                method.name == "setActiveCheck" &&
                    method.returnType == Boolean::class.javaPrimitiveType &&
                    method.parameterTypes.firstOrNull() == BluetoothDevice::class.java
            }
            check(methods.isNotEmpty()) { "OplusBluetoothWearCheck.setActiveCheck not found" }
            if (!wearCheckHooked.compareAndSet(false, true)) return
            methods.forEach { method ->
                method.isAccessible = true
                hookBefore(method) {
                    val device = args.firstOrNull() as? BluetoothDevice ?: return@hookBefore
                    val address = runCatching { device.address }.getOrNull()
                    if (isActivationSuppressed(address)) {
                        Log.d(TAG, "Blocked setActiveCheck for suppressed device=$address")
                        result = false
                    }
                }
            }
            Log.i(TAG, "Hooked OplusBluetoothWearCheck.setActiveCheck count=${methods.size}")
        }.onFailure { error ->
            wearCheckHooked.set(false)
            if (logMissing || error !is ClassNotFoundException) {
                Log.w(TAG, "OplusBluetoothWearCheck hook unavailable", error)
            } else {
                Log.d(TAG, "OplusBluetoothWearCheck not yet loaded in $classLoader; will retry")
            }
        }
    }

    private fun hookOplusActiveDeviceManagerExt(classLoader: ClassLoader, logMissing: Boolean) {
        runCatching {
            val admExtClass = Class.forName(ADM_EXT_CLASS, false, classLoader)
            val targets = listOf("oplusSetA2dpActiveDevice", "oplusSetHfpActiveDevice")
            val methods = targets.mapNotNull { methodName ->
                runCatching {
                    admExtClass.getDeclaredMethod(methodName, BluetoothDevice::class.java)
                }.getOrNull()?.let { methodName to it }
            }
            check(methods.isNotEmpty()) { "OplusActiveDeviceManagerExtImpl target methods not found" }
            if (!admExtHooked.compareAndSet(false, true)) return
            methods.forEach { (methodName, method) ->
                method.isAccessible = true
                hookBefore(method) {
                    val device = args.firstOrNull() as? BluetoothDevice ?: return@hookBefore
                    val address = runCatching { device.address }.getOrNull()
                    if (isActivationSuppressed(address)) {
                        Log.d(TAG, "Blocked $methodName for suppressed device=$address")
                        result = false
                    }
                }
            }
            Log.i(TAG, "Hooked OplusActiveDeviceManagerExtImpl methods=${methods.size}")
        }.onFailure { error ->
            admExtHooked.set(false)
            if (logMissing || error !is ClassNotFoundException) {
                Log.w(TAG, "OplusActiveDeviceManagerExtImpl hook unavailable", error)
            } else {
                Log.d(TAG, "OplusActiveDeviceManagerExtImpl not yet loaded in $classLoader; will retry")
            }
        }
    }

    private fun removeA2dpActiveDevice(
        context: Context,
        a2dp: Any,
        suppressNoisyIntent: Boolean,
    ) {
        val removed = runCatching {
            requestA2dpRemoval(a2dp, suppressNoisyIntent)
        }.onFailure {
            Log.w(TAG, "A2dpService.removeActiveDevice(boolean) unavailable", it)
        }.getOrDefault(false)
        if (removed) return
        Log.w(TAG, "A2DP removal unconfirmed, trying fallback suppressNoisy=$suppressNoisyIntent")

        if (suppressNoisyIntent) {
            val viaOplus = runCatching {
                val classLoader = context.classLoader ?: return@runCatching false
                val a2dpExtType = Class.forName(A2DP_EXT_INTERFACE_CLASS, false, classLoader)
                val featureType = Class.forName(FEATURE_INTERFACE_CLASS, false, classLoader)
                val defaultExt = a2dpExtType.getField("DEFAULT").get(null)
                val extInstance = Class.forName(FEATURE_CACHE_CLASS, false, classLoader)
                    .getMethod("get", featureType)
                    .invoke(null, defaultExt) ?: return@runCatching false
                val wrapper = a2dpExtType.getMethod("getWrapper").invoke(extInstance)
                    ?: return@runCatching false
                val method = wrapper.javaClass.getMethod("removeActiveDevice")
                val result = method.invoke(wrapper)
                method.returnType == Void.TYPE || result == true
            }.getOrDefault(false)
            if (viaOplus) return
        }

        runCatching {
            a2dp.javaClass.findMethod("setActiveDevice", BluetoothDevice::class.java)
                .invoke(a2dp, arrayOf<Any?>(null)[0])
        }.onFailure {
            Log.w(TAG, "A2dpService.setActiveDevice(null) fallback failed", it)
        }
    }

    private fun removeHeadsetActiveDevice(headset: Any, device: BluetoothDevice) {
        runCatching {
            val audioState = headset.javaClass
                .findMethod("getAudioState", BluetoothDevice::class.java)
                .invoke(headset, device) as? Int
            if (audioState != null && audioState != AUDIO_STATE_DISCONNECTED) {
                headset.javaClass
                    .findMethod("disconnectAudio", BluetoothDevice::class.java)
                    .invoke(headset, device)
            }
        }.onFailure {
            Log.w(TAG, "HeadsetService.disconnectAudio failed", it)
        }

        val removed = runCatching {
            val method = headset.javaClass.findMethod("setActiveDevice", BluetoothDevice::class.java)
            method.invoke(headset, *arrayOf<Any?>(null))
            true
        }.onFailure {
            Log.w(TAG, "HeadsetService.setActiveDevice(null) failed", it)
        }.getOrDefault(false)
        if (!removed) {
            runCatching {
                headset.javaClass.findMethod("removeActiveDevice").invoke(headset)
            }.onFailure {
                Log.w(TAG, "HeadsetService.removeActiveDevice fallback failed", it)
            }
        }
    }

    private fun clearCommunicationDeviceIfNeeded(
        context: Context,
        suppressedAddress: String,
        headset: Any?,
    ) {
        runCatching {
            val audioManager = context.getSystemService(AudioManager::class.java) ?: return
            val commDevice = audioManager.communicationDevice ?: return
            val matchesAddress = commDevice.address.equals(suppressedAddress, ignoreCase = true)
            val isBluetoothCommType = commDevice.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                commDevice.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            val noActiveHeadset = headset == null || getActiveDevice(headset) == null
            if (matchesAddress || (isBluetoothCommType && noActiveHeadset)) {
                audioManager.clearCommunicationDevice()
                Log.d(TAG, "Cleared communicationDevice type=${commDevice.type}")
            }
        }.onFailure {
            Log.w(TAG, "clearCommunicationDevice failed", it)
        }
    }

    private fun resolveA2dpService(context: Context): Any? {
        a2dpServiceRef?.let { return it }
        resolveAdapterService(context)?.let { adapter ->
            val fromAdapter = runCatching {
                (adapter.javaClass.findMethod("getA2dpService").invoke(adapter) as? Optional<*>)
                    ?.orElse(null)
            }.getOrNull()
            if (fromAdapter != null) {
                a2dpServiceRef = fromAdapter
                return fromAdapter
            }
        }
        return runCatching {
            Class.forName(A2DP_SERVICE_CLASS, false, context.classLoader)
                .getMethod("getA2dpService")
                .invoke(null)
        }.getOrNull()?.also { a2dpServiceRef = it }
    }

    private fun resolveHeadsetService(context: Context): Any? {
        headsetServiceRef?.let { return it }
        resolveAdapterService(context)?.let { adapter ->
            val fromAdapter = runCatching {
                (adapter.javaClass.findMethod("getHeadsetService").invoke(adapter) as? Optional<*>)
                    ?.orElse(null)
            }.getOrNull()
            if (fromAdapter != null) {
                headsetServiceRef = fromAdapter
                return fromAdapter
            }
        }
        return runCatching {
            Class.forName(HEADSET_SERVICE_CLASS, false, context.classLoader)
                .getMethod("getHeadsetService")
                .invoke(null)
        }.getOrNull()?.also { headsetServiceRef = it }
    }

    private fun resolveAdapterService(context: Context): Any? {
        if (context.javaClass.name == ADAPTER_SERVICE_CLASS) {
            adapterServiceRef = context
            return context
        }
        adapterServiceRef?.let { return it }
        runCatching { context.javaClass.findMethod("getAdapterService").invoke(context) }
            .getOrNull()?.let {
                adapterServiceRef = it
                return it
            }
        val adapterClass = runCatching {
            Class.forName(ADAPTER_SERVICE_CLASS, false, context.classLoader)
        }.getOrNull() ?: return null
        runCatching { adapterClass.getMethod("deprecatedGetAdapterService").invoke(null) }
            .getOrNull()?.let {
                adapterServiceRef = it
                return it
            }
        return runCatching {
            adapterClass.getDeclaredField("sAdapterService")
                .apply { isAccessible = true }
                .get(null)
        }.getOrNull()?.also { adapterServiceRef = it }
    }

    @SuppressLint("MissingPermission")
    private fun isMatchingActiveDevice(service: Any, address: String): Boolean {
        val active = getActiveDevice(service) ?: return false
        return runCatching { active.address.equals(address, ignoreCase = true) }.getOrDefault(false)
    }

    private fun getActiveDevice(service: Any): BluetoothDevice? = runCatching {
        service.javaClass.findMethod("getActiveDevice").invoke(service) as? BluetoothDevice
    }.getOrNull()

    private fun getConnectionState(service: Any, device: BluetoothDevice): Int = runCatching {
        service.javaClass.findMethod("getConnectionState", BluetoothDevice::class.java)
            .invoke(service, device) as? Int
    }.getOrNull() ?: BluetoothProfile.STATE_DISCONNECTED

    private fun setActiveDevice(service: Any, device: BluetoothDevice, label: String) {
        runCatching {
            service.javaClass.findMethod("setActiveDevice", BluetoothDevice::class.java)
                .invoke(service, device)
        }.onFailure {
            Log.w(TAG, "$label setActiveDevice failed", it)
        }
    }

    private fun normalizeUsableMac(value: String?): String? {
        val trimmed = value?.trim() ?: return null
        if (!MAC_REGEX.matches(trimmed)) return null
        val upper = trimmed.uppercase(Locale.ROOT)
        return upper.takeUnless { it == ZERO_MAC || it == DUMMY_ANDROID_MAC }
    }
}

internal fun requestA2dpRemoval(service: Any, suppressNoisyIntent: Boolean): Boolean {
    // A2dpService passes !stopAudio to createA2dpInfo as suppressNoisyIntent.
    val stopAudio = !suppressNoisyIntent
    return service.javaClass.findMethod("removeActiveDevice", Boolean::class.javaPrimitiveType!!)
        .invoke(service, stopAudio) == true
}

private fun Class<*>.findMethod(name: String, vararg parameterTypes: Class<*>): Method {
    var type: Class<*>? = this
    while (type != null) {
        runCatching {
            return type.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
        }
        type = type.superclass
    }
    throw NoSuchMethodException(name)
}
