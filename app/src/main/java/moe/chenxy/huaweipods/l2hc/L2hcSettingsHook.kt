package moe.chenxy.huaweipods.l2hc

import android.bluetooth.BluetoothCodecConfig
import java.lang.reflect.Field
import moe.chenxy.huaweipods.hook.HookContext
import moe.chenxy.huaweipods.hook.Log

object L2hcSettingsHook : HookContext() {
    private const val TAG = "HuaweiPods-L2HC-Settings"
    private val CONTROLLER_CLASSES = listOf(
        "com.android.settings.development.BluetoothAudioCodecPreferenceController",
        "com.oplus.settings.feature.othersettings.development.BluetoothAudioCodecPreferenceController",
        "com.oplus.settings.feature.othersettings.development.NewBluetoothAudioCodecPreferenceController",
    )
    private const val DEVICE_PREFERENCE = "com.android.settings.bluetooth.BluetoothDevicePreference"

    override fun onHook() {
        L2hcCodecTypes.installCreateFromType(module)
        L2hcCodecTypes.installCodecName(module)
        installCodecControllers()
        installDeviceLabel()
    }

    private fun installCodecControllers() {
        CONTROLLER_CLASSES.forEach { className ->
            val cls = runCatching { findClass(className) }.getOrNull() ?: return@forEach
            hookCodecController(cls)
        }
    }

    private fun hookCodecController(controllerClass: Class<*>) {
        val baseClass = findFieldDeclaringClass(controllerClass, "mBluetoothA2dpConfigStore")
            ?: controllerClass.superclass

        runCatching {
            val listValues = findDeclaredMethod(controllerClass, "getListValues") ?: return@runCatching
            hookAfter(listValues) {
                result = appendString(result as? Array<*>)
            }
        }
        runCatching {
            val listSummaries = findDeclaredMethod(controllerClass, "getListSummaries") ?: return@runCatching
            hookAfter(listSummaries) {
                result = appendString(result as? Array<*>)
            }
        }
        runCatching {
            val display = baseClass?.let { findDeclaredMethodByName(it, "displayPreference") }
                ?: return@runCatching
            val preferenceField = findField(controllerClass, "mPreference")
            hookAfter(display) {
                val thisObj = instance ?: return@hookAfter
                if (!controllerClass.isInstance(thisObj)) return@hookAfter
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
                            .invoke(pref, appendCharSequence(entries))
                    }
                }
                if (values != null) {
                    runCatching {
                        prefClass.getMethod("setEntryValues", Array<CharSequence>::class.java)
                            .invoke(pref, appendCharSequence(values))
                    }
                }
            }
        }
        runCatching {
            val currentIndex = findDeclaredMethod(
                controllerClass,
                "getCurrentA2dpSettingIndex",
                BluetoothCodecConfig::class.java,
            ) ?: return@runCatching
            val listValuesField = findField(controllerClass, "mListValues")
            hookAfter(currentIndex) {
                val config = args.getOrNull(0) as? BluetoothCodecConfig
                if (!L2hcConstants.matches(config)) return@hookAfter
                val values = runCatching { listValuesField?.get(instance) as? Array<*> }.getOrNull()
                val idx = values?.indexOfFirst { L2hcConstants.CODEC_NAME == it?.toString() } ?: -1
                if (idx >= 0) result = idx
            }
        }
        runCatching {
            val writeMethod = findDeclaredMethod(
                controllerClass,
                "writeConfigurationValues",
                Any::class.java,
            ) ?: return@runCatching
            val storeField = findField(controllerClass, "mBluetoothA2dpConfigStore")
            hookBefore(writeMethod) {
                if (L2hcConstants.CODEC_NAME != args.getOrNull(0)?.toString()) return@hookBefore
                val store = storeField?.get(instance) ?: return@hookBefore
                store.javaClass.getMethod("setCodecType", Int::class.javaPrimitiveType)
                    .invoke(store, L2hcConstants.CODEC_INDEX)
                store.javaClass.getMethod("setCodecPriority", Int::class.javaPrimitiveType)
                    .invoke(store, L2hcConstants.CODEC_PRIORITY)
                result = null
            }
        }
        Log.i(TAG, "hooked codec controller=${controllerClass.name}")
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

    private fun findDeclaredMethod(cls: Class<*>, name: String, vararg params: Class<*>): java.lang.reflect.Method? {
        var c: Class<*>? = cls
        while (c != null) {
            runCatching {
                return c.getDeclaredMethod(name, *params).apply { isAccessible = true }
            }
            c = c.superclass
        }
        return null
    }

    private fun findDeclaredMethodByName(cls: Class<*>, name: String): java.lang.reflect.Method? {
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

    private fun appendString(values: Array<*>?): Array<String>? {
        values ?: return null
        val out = values.mapNotNull { it?.toString() }.toMutableList()
        if (L2hcConstants.CODEC_NAME !in out) out.add(L2hcConstants.CODEC_NAME)
        return out.toTypedArray()
    }

    private fun appendCharSequence(values: Array<*>?): Array<CharSequence>? {
        values ?: return null
        val out = values.filterIsInstance<CharSequence>().toMutableList()
        if (out.none { L2hcConstants.CODEC_NAME.contentEquals(it) }) {
            out.add(L2hcConstants.CODEC_NAME)
        }
        return out.toTypedArray()
    }
}
