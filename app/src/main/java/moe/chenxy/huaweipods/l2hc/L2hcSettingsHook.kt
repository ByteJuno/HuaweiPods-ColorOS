package moe.chenxy.huaweipods.l2hc

import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecType
import java.lang.reflect.Field
import java.lang.reflect.Method
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.hook.HookContext
import moe.chenxy.huaweipods.hook.Log

internal const val L2HC_LIST_VALUE: String = L2hcConstants.CODEC_INDEX.toString()

internal fun appendUniqueString(values: Array<*>?, item: String): Array<String>? {
    values ?: return null
    val out = values.mapNotNull { it?.toString() }.toMutableList()
    if (item !in out) out.add(item)
    return out.toTypedArray()
}

internal fun appendUniqueCharSequence(values: Array<*>?, item: CharSequence): Array<CharSequence>? {
    values ?: return null
    val out = values.filterIsInstance<CharSequence>().toMutableList()
    if (out.none { item.contentEquals(it) }) {
        out.add(item)
    }
    return out.toTypedArray()
}

internal fun findL2hcListIndex(values: Array<*>?): Int {
    values ?: return -1
    val valueIdx = values.indexOfFirst { it?.toString() == L2HC_LIST_VALUE }
    if (valueIdx >= 0) return valueIdx
    return values.indexOfFirst { it?.toString() == L2hcConstants.CODEC_NAME }
}

internal fun isL2hcListValue(value: Any?): Boolean {
    val text = value?.toString() ?: return false
    return text == L2HC_LIST_VALUE || text == L2hcConstants.CODEC_NAME
}

object L2hcSettingsHook : HookContext() {
    private const val TAG = "HuaweiPods-L2HC-Settings"
    private val CONTROLLER_CLASSES = listOf(
        "com.android.settings.development.BluetoothAudioCodecPreferenceController",
        "com.oplus.settings.feature.othersettings.development.BluetoothAudioCodecPreferenceController",
        "com.oplus.settings.feature.othersettings.development.NewBluetoothAudioCodecPreferenceController",
    )
    private const val DEVICE_PREFERENCE = "com.android.settings.bluetooth.BluetoothDevicePreference"

    override fun onHook() {
        if (!shouldLoadL2hcHooks(ConfigManager.l2hcEnabled())) {
            Log.i(TAG, "L2HC disabled in config; skipping Settings codec hooks")
            return
        }
        L2hcCodecTypes.installCreateFromType(module)
        L2hcCodecTypes.installCodecName(module)
        installCodecControllers()
        installDeviceLabel()
    }

    private fun installCodecControllers() {
        val resolvedControllers = CONTROLLER_CLASSES.mapNotNull { className ->
            runCatching { findClass(className) }.getOrNull()
        }
        val hookedDisplayMethods = mutableSetOf<Method>()
        resolvedControllers.forEach { cls ->
            hookCodecController(cls, resolvedControllers, hookedDisplayMethods)
        }
    }

    private fun hookCodecController(
        controllerClass: Class<*>,
        resolvedControllers: List<Class<*>>,
        hookedDisplayMethods: MutableSet<Method>,
    ) {
        val baseClass = findFieldDeclaringClass(controllerClass, "mBluetoothA2dpConfigStore")
            ?: controllerClass.superclass
        val hookedMethods = mutableListOf<String>()

        runCatching {
            val listValues = findDeclaredMethod(controllerClass, "getListValues") ?: return@runCatching
            hookAfter(listValues) {
                result = appendUniqueString(result as? Array<*>, L2HC_LIST_VALUE)
            }
            hookedMethods += "getListValues"
        }
        runCatching {
            val listSummaries = findDeclaredMethod(controllerClass, "getListSummaries") ?: return@runCatching
            hookAfter(listSummaries) {
                result = appendUniqueString(result as? Array<*>, L2hcConstants.CODEC_NAME)
            }
            hookedMethods += "getListSummaries"
        }
        runCatching {
            val display = baseClass?.let { findDeclaredMethodByName(it, "displayPreference") }
                ?: return@runCatching
            if (!hookedDisplayMethods.add(display)) return@runCatching
            val preferenceField = findField(controllerClass, "mPreference")
            hookAfter(display) {
                val thisObj = instance ?: return@hookAfter
                if (resolvedControllers.none { it.isInstance(thisObj) }) return@hookAfter
                val pref = preferenceField?.get(thisObj) ?: return@hookAfter
                val prefClass = pref.javaClass
                val entries = runCatching {
                    prefClass.getMethod("getEntries").invoke(pref) as? Array<*>
                }.getOrNull()
                val values = runCatching {
                    prefClass.getMethod("getEntryValues").invoke(pref) as? Array<*>
                }.getOrNull()
                if (entries != null) {
                    runCatching {
                        prefClass.getMethod("setEntries", Array<CharSequence>::class.java)
                            .invoke(pref, appendUniqueCharSequence(entries, L2hcConstants.CODEC_NAME))
                    }
                }
                if (values != null) {
                    runCatching {
                        prefClass.getMethod("setEntryValues", Array<CharSequence>::class.java)
                            .invoke(pref, appendUniqueCharSequence(values, L2HC_LIST_VALUE))
                    }
                }
            }
            hookedMethods += "displayPreference"
        }

        val listValuesField = findField(controllerClass, "mListValues")
        listOf("getCurrentIndexByConfig", "getCurrentA2dpSettingIndex").forEach { methodName ->
            runCatching {
                val currentIndex = findDeclaredMethod(
                    controllerClass,
                    methodName,
                    BluetoothCodecConfig::class.java,
                ) ?: return@runCatching
                hookAfter(currentIndex) {
                    val config = args.getOrNull(0) as? BluetoothCodecConfig
                    if (!L2hcConstants.matches(config)) return@hookAfter
                    val idx = findCurrentL2hcIndex(listValuesField, instance)
                    if (idx >= 0) result = idx
                }
                hookedMethods += methodName
            }
        }
        runCatching {
            val currentIndexByCodec = findDeclaredMethod(
                controllerClass,
                "getCurrentIndexByCodec",
                Int::class.javaPrimitiveType!!,
            ) ?: return@runCatching
            hookAfter(currentIndexByCodec) {
                val codecType = (args.getOrNull(0) as? Number)?.toInt()
                if (codecType != L2hcConstants.CODEC_INDEX) return@hookAfter
                val idx = findCurrentL2hcIndex(listValuesField, instance)
                if (idx >= 0) result = idx
            }
            hookedMethods += "getCurrentIndexByCodec"
        }

        runCatching {
            val writeMethod = findDeclaredMethod(
                controllerClass,
                "writeConfigurationValues",
                Any::class.java,
            ) ?: return@runCatching
            val storeField = findField(controllerClass, "mBluetoothA2dpConfigStore")
            hookBefore(writeMethod) {
                if (!isL2hcListValue(args.getOrNull(0))) return@hookBefore
                val thisObj = instance ?: return@hookBefore
                val store = storeField?.get(thisObj) ?: return@hookBefore
                applyL2hcCodecType(store)
                store.javaClass.getMethod("setCodecPriority", Int::class.javaPrimitiveType)
                    .invoke(store, L2hcConstants.CODEC_PRIORITY)
                applySelectableAudioDefaults(thisObj, controllerClass, baseClass, store)
                result = null
            }
            hookedMethods += "writeConfigurationValues"
        }
        Log.i(TAG, "hooked codec controller=${controllerClass.name} methods=${hookedMethods.joinToString(",")}")
    }

    private fun findCurrentL2hcIndex(listValuesField: Field?, instance: Any?): Int {
        val obj = instance ?: return -1
        val values = runCatching { listValuesField?.get(obj) as? Array<*> }.getOrNull()
        return findL2hcListIndex(values)
    }

    private fun applyL2hcCodecType(store: Any) {
        val storeClass = store.javaClass
        val appliedCodecType = runCatching {
            val setCodecTypeObj = storeClass.getMethod("setCodecType", BluetoothCodecType::class.java)
            val createFromType = BluetoothCodecType::class.java.getDeclaredMethod(
                "createFromType",
                Int::class.javaPrimitiveType!!,
            ).apply { isAccessible = true }
            val codecType = createFromType.invoke(null, L2hcConstants.CODEC_INDEX)
            setCodecTypeObj.invoke(store, codecType)
            true
        }.getOrDefault(false)
        if (!appliedCodecType) {
            storeClass.getMethod("setCodecType", Int::class.javaPrimitiveType)
                .invoke(store, L2hcConstants.CODEC_INDEX)
        }
    }

    private fun applySelectableAudioDefaults(
        controller: Any,
        controllerClass: Class<*>,
        baseClass: Class<*>?,
        store: Any,
    ) {
        runCatching {
            val getSelectable = findDeclaredMethod(
                controllerClass,
                "getSelectableByCodecType",
                Int::class.javaPrimitiveType!!,
            ) ?: return@runCatching
            val selectable = getSelectable.invoke(controller, L2hcConstants.CODEC_INDEX)
                as? BluetoothCodecConfig ?: return@runCatching
            val helperOwner = baseClass ?: controllerClass
            val storeClass = store.javaClass
            listOf(
                "getHighestSampleRate" to "setSampleRate",
                "getHighestBitsPerSample" to "setBitsPerSample",
                "getHighestChannelMode" to "setChannelMode",
            ).forEach { (getterName, setterName) ->
                val getter = findDeclaredMethod(
                    helperOwner,
                    getterName,
                    BluetoothCodecConfig::class.java,
                ) ?: return@forEach
                val value = (getter.invoke(null, selectable) as? Number)?.toInt() ?: return@forEach
                storeClass.getMethod(setterName, Int::class.javaPrimitiveType).invoke(store, value)
            }
        }
    }

    private fun installDeviceLabel() {
        runCatching {
            val cls = findClass(DEVICE_PREFERENCE)
            findDeclaredMethod(cls, "getRecognizableCodecType", BluetoothCodecConfig::class.java)?.let { m ->
                hookBefore(m) {
                    val cfg = args.getOrNull(0) as? BluetoothCodecConfig
                    if (L2hcConstants.matches(cfg)) result = L2hcConstants.CODEC_INDEX
                }
            }
            findDeclaredMethod(cls, "getCodecName", java.lang.Integer.TYPE)?.let { m ->
                hookBefore(m) {
                    val idx = (args.getOrNull(0) as? Number)?.toInt()
                    if (idx == L2hcConstants.CODEC_INDEX) result = L2hcConstants.CODEC_NAME
                }
            }
        }.onFailure {
            Log.d(TAG, "BluetoothDevicePreference label hook skipped: ${it.message}")
        }
    }

    private fun findDeclaredMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method? {
        var c: Class<*>? = cls
        while (c != null) {
            runCatching {
                return c.getDeclaredMethod(name, *params).apply { isAccessible = true }
            }
            c = c.superclass
        }
        return null
    }

    private fun findDeclaredMethodByName(cls: Class<*>, name: String): Method? {
        var c: Class<*>? = cls
        while (c != null) {
            c.declaredMethods.firstOrNull { it.name == name }?.let {
                it.isAccessible = true
                return it
            }
            c = c.superclass
        }
        return null
    }

    private fun findField(cls: Class<*>, name: String): Field? {
        var c: Class<*>? = cls
        while (c != null) {
            runCatching {
                return c.getDeclaredField(name).apply { isAccessible = true }
            }
            c = c.superclass
        }
        return null
    }

    private fun findFieldDeclaringClass(cls: Class<*>, name: String): Class<*>? {
        var c: Class<*>? = cls
        while (c != null) {
            if (runCatching { c.getDeclaredField(name) }.isSuccess) return c
            c = c.superclass
        }
        return null
    }
}
