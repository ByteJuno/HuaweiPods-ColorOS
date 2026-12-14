package moe.chenxy.huaweipods.config

import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.service.XposedService
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.chenxy.huaweipods.l2hc.L2hcConstants

@Serializable
data class AppConfig(
    val logLevel: Int = ConfigManager.LOG_LEVEL_BASIC,
    val persistentNotificationEnabled: Boolean = true,
    val lockscreenNotificationEnabled: Boolean = true,
    val notificationClickAction: Int = ConfigManager.NOTIFICATION_CLICK_MODULE_POPUP,
    val moreClickAction: Int = ConfigManager.MORE_CLICK_MODULE,
    val lowBatteryReminderEnabled: Boolean = true,
    /**
     * 设备空间三段电量的位掩码：bit0 = 往宿主 DTO 写三段，bit1 = 卡片切 `MULTI` 布局。
     * 默认 0（全关）：宿主的多段布局是给 AirPods 准备的，没验证过就不要替用户打开。
     */
    val multiBatteryMask: Int = 0,
    val bottomPopupEnabled: Boolean = false,
    val l2hcEnabled: Boolean = true,
    val l2hcBitrateKbps: Int = L2hcConstants.BITRATE_ADAPTIVE,
    val l2hcSampleRate96k: Boolean = false,
)

object ConfigManager {
    private const val TAG = "HuaweiPods-Config"
    // LSPosed remote preferences and app preferences must use the same name.
    const val PREFS_NAME = "huaweipods_settings"
    const val PREF_KEY_CONFIG_JSON = "config_json"
    const val PREF_KEY_LOG_LEVEL = "log_level"
    const val PREF_KEY_PERSISTENT_NOTIFICATION_ENABLED = "persistent_notification_enabled"
    const val PREF_KEY_LOCKSCREEN_NOTIFICATION_ENABLED = "lockscreen_notification_enabled"
    const val PREF_KEY_NOTIFICATION_CLICK_ACTION = "notification_click_action"
    const val PREF_KEY_MORE_CLICK_ACTION = "more_click_action"
    const val PREF_KEY_LOW_BATTERY_REMINDER_ENABLED = "low_battery_reminder_enabled"
    const val PREF_KEY_MULTI_BATTERY_MASK = "multi_battery_mask"
    const val PREF_KEY_BOTTOM_POPUP_ENABLED = "bottom_popup_enabled"
    const val PREF_KEY_L2HC_ENABLED = "l2hc_enabled"
    const val PREF_KEY_L2HC_BITRATE_KBPS = "l2hc_bitrate_kbps"
    const val PREF_KEY_L2HC_SAMPLE_RATE_96K = "l2hc_sample_rate_96k"
    const val MULTI_BATTERY_DTO_BIT = 1
    const val MULTI_BATTERY_CARD_BIT = 2
    const val MULTI_BATTERY_MASK_MAX = MULTI_BATTERY_DTO_BIT or MULTI_BATTERY_CARD_BIT
    const val LOG_LEVEL_OFF = 0
    const val LOG_LEVEL_BASIC = 1
    const val LOG_LEVEL_DEBUG = 2
    const val NOTIFICATION_CLICK_MODULE_POPUP = 0
    const val NOTIFICATION_CLICK_SYSTEM_SETTINGS = 1
    const val NOTIFICATION_CLICK_SMART_AUDIO = 2
    const val MORE_CLICK_SMART_AUDIO = 0
    const val MORE_CLICK_SYSTEM_SETTINGS = 1
    const val MORE_CLICK_MODULE = 2

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var cachedConfig: AppConfig = AppConfig()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        listeners.forEach { runCatching { it() } }
    }

    fun init(prefs: SharedPreferences) {
        val oldConfig = cachedConfig
        cachedConfig = readConfig(prefs, "init")
        logConfigChange("init", oldConfig, cachedConfig)
        notifyListeners()
    }

    fun refreshFromPrefs(prefs: SharedPreferences): AppConfig {
        val oldConfig = cachedConfig
        return readConfig(prefs, "refreshFromPrefs").also {
            cachedConfig = it
            logConfigChange("refreshFromPrefs", oldConfig, it)
            notifyListeners()
        }
    }

    fun current(): AppConfig = cachedConfig

    fun logLevel(): Int = current().logLevel.coerceIn(LOG_LEVEL_OFF, LOG_LEVEL_DEBUG)

    fun persistentNotificationEnabled(): Boolean = current().persistentNotificationEnabled

    fun lockscreenNotificationEnabled(): Boolean = current().lockscreenNotificationEnabled

    fun notificationClickAction(): Int = current().notificationClickAction.normalizedNotificationClickAction()

    fun moreClickAction(): Int = current().moreClickAction.normalizedMoreClickAction()

    fun lowBatteryReminderEnabled(): Boolean = current().lowBatteryReminderEnabled

    fun bottomPopupEnabled(): Boolean = current().bottomPopupEnabled

    fun l2hcEnabled(): Boolean = current().l2hcEnabled

    fun l2hcBitrateKbps(): Int = current().l2hcBitrateKbps

    fun l2hcSampleRate96k(): Boolean = current().l2hcSampleRate96k

    /** 设备空间三段电量的位掩码，见 [AppConfig.multiBatteryMask]。 */
    fun multiBatteryMask(): Int = current().multiBatteryMask

    fun updateMultiBatteryMask(prefs: SharedPreferences, service: XposedService?, mask: Int) {
        save(prefs, service, current().copy(multiBatteryMask = mask))
    }

    fun updateLogLevel(prefs: SharedPreferences, service: XposedService?, logLevel: Int) {
        val config = current().copy(logLevel = logLevel.coerceIn(LOG_LEVEL_OFF, LOG_LEVEL_DEBUG))
        save(prefs, service, config)
    }

    fun updateLockscreenNotificationEnabled(
        prefs: SharedPreferences,
        service: XposedService?,
        enabled: Boolean,
    ) {
        save(prefs, service, current().copy(lockscreenNotificationEnabled = enabled))
    }

    fun updatePersistentNotificationEnabled(
        prefs: SharedPreferences,
        service: XposedService?,
        enabled: Boolean,
    ) {
        save(prefs, service, current().copy(persistentNotificationEnabled = enabled))
    }

    fun updateNotificationClickAction(prefs: SharedPreferences, service: XposedService?, action: Int) {
        val config = current().copy(notificationClickAction = action.normalizedNotificationClickAction())
        save(prefs, service, config)
    }

    fun updateLowBatteryReminderEnabled(
        prefs: SharedPreferences,
        service: XposedService?,
        enabled: Boolean,
    ) {
        save(prefs, service, current().copy(lowBatteryReminderEnabled = enabled))
    }

    fun updateMoreClickAction(prefs: SharedPreferences, service: XposedService?, action: Int) {
        val config = current().copy(moreClickAction = action.normalizedMoreClickAction())
        save(prefs, service, config)
    }

    fun updateBottomPopupEnabled(
        prefs: SharedPreferences,
        service: XposedService?,
        enabled: Boolean,
    ) {
        save(prefs, service, current().copy(bottomPopupEnabled = enabled))
    }

    fun updateL2hcEnabled(
        prefs: SharedPreferences,
        service: XposedService?,
        enabled: Boolean,
    ) {
        save(prefs, service, current().copy(l2hcEnabled = enabled))
    }

    fun updateL2hcBitrateKbps(
        prefs: SharedPreferences,
        service: XposedService?,
        bitrateKbps: Int,
    ) {
        save(prefs, service, current().copy(l2hcBitrateKbps = bitrateKbps))
    }

    fun updateL2hcSampleRate96k(
        prefs: SharedPreferences,
        service: XposedService?,
        rate96k: Boolean,
    ) {
        save(prefs, service, current().copy(l2hcSampleRate96k = rate96k))
    }

    fun save(prefs: SharedPreferences, config: AppConfig) {
        val oldConfig = cachedConfig
        val normalized = config.normalized()
        cachedConfig = normalized
        writePrefs(prefs, normalized)
        logConfigChange("save", oldConfig, normalized)
        notifyListeners()
    }

    fun save(prefs: SharedPreferences, service: XposedService?, config: AppConfig) {
        val oldConfig = cachedConfig
        val normalized = config.normalized()
        cachedConfig = normalized
        writePrefs(prefs, normalized)
        val remotePrefs = runCatching {
            service?.getRemotePreferences(PREFS_NAME)
        }.onFailure {
            Log.w(TAG, "save remote prefs unavailable", it)
        }.getOrNull()
        if (remotePrefs == null) {
            Log.w(TAG, "save remote prefs skipped: LSPosed service is null")
        } else {
            runCatching { writePrefs(remotePrefs, normalized) }
                .onSuccess {
                    Log.d(
                        TAG,
                        "save remote prefs class=${remotePrefs.javaClass.name}",
                    )
                }
                .onFailure { Log.w(TAG, "save remote prefs failed", it) }
        }
        logConfigChange("save", oldConfig, normalized)
        notifyListeners()
    }

    private fun writePrefs(prefs: SharedPreferences, config: AppConfig) {
        prefs.edit()
            .putString(PREF_KEY_CONFIG_JSON, json.encodeToString(AppConfig.serializer(), config))
            .putInt(PREF_KEY_LOG_LEVEL, config.logLevel)
            .putBoolean(PREF_KEY_PERSISTENT_NOTIFICATION_ENABLED, config.persistentNotificationEnabled)
            .putBoolean(PREF_KEY_LOCKSCREEN_NOTIFICATION_ENABLED, config.lockscreenNotificationEnabled)
            .putInt(PREF_KEY_NOTIFICATION_CLICK_ACTION, config.notificationClickAction)
            .putInt(PREF_KEY_MORE_CLICK_ACTION, config.moreClickAction)
            .putBoolean(PREF_KEY_LOW_BATTERY_REMINDER_ENABLED, config.lowBatteryReminderEnabled)
            .putInt(PREF_KEY_MULTI_BATTERY_MASK, config.multiBatteryMask)
            .putBoolean(PREF_KEY_BOTTOM_POPUP_ENABLED, config.bottomPopupEnabled)
            .putBoolean(PREF_KEY_L2HC_ENABLED, config.l2hcEnabled)
            .putInt(PREF_KEY_L2HC_BITRATE_KBPS, config.l2hcBitrateKbps)
            .putBoolean(PREF_KEY_L2HC_SAMPLE_RATE_96K, config.l2hcSampleRate96k)
            .commit()
    }

    private fun readConfig(prefs: SharedPreferences, source: String): AppConfig {
        val directLogLevel = prefs.getInt(PREF_KEY_LOG_LEVEL, Int.MIN_VALUE)
        val directPersistentNotificationEnabled = prefs.booleanOrNull(
            PREF_KEY_PERSISTENT_NOTIFICATION_ENABLED,
        )
        val directLockscreenNotificationEnabled = prefs.booleanOrNull(
            PREF_KEY_LOCKSCREEN_NOTIFICATION_ENABLED,
        )
        val directNotificationClickAction = prefs.getInt(PREF_KEY_NOTIFICATION_CLICK_ACTION, Int.MIN_VALUE)
        val directMoreClickAction = prefs.getInt(PREF_KEY_MORE_CLICK_ACTION, Int.MIN_VALUE)
        val directLowBatteryReminderEnabled = prefs.booleanOrNull(PREF_KEY_LOW_BATTERY_REMINDER_ENABLED)
        val directMultiBatteryMask = prefs.getInt(PREF_KEY_MULTI_BATTERY_MASK, Int.MIN_VALUE)
        val directBottomPopupEnabled = prefs.booleanOrNull(PREF_KEY_BOTTOM_POPUP_ENABLED)
        val directL2hcEnabled = prefs.booleanOrNull(PREF_KEY_L2HC_ENABLED)
        val directL2hcBitrateKbps = prefs.getInt(PREF_KEY_L2HC_BITRATE_KBPS, Int.MIN_VALUE)
        val directL2hcSampleRate96k = prefs.booleanOrNull(PREF_KEY_L2HC_SAMPLE_RATE_96K)
        val raw = prefs.getString(PREF_KEY_CONFIG_JSON, null)
        logPrefsSnapshot(source, prefs, raw)
        val config = raw?.let {
            runCatching { json.decodeFromString(AppConfig.serializer(), it) }.getOrNull()
        } ?: AppConfig()
        return config.copy(
            logLevel = directLogLevel.takeIf { it != Int.MIN_VALUE } ?: config.logLevel,
            persistentNotificationEnabled = directPersistentNotificationEnabled
                ?: config.persistentNotificationEnabled,
            lockscreenNotificationEnabled = directLockscreenNotificationEnabled
                ?: config.lockscreenNotificationEnabled,
            notificationClickAction = directNotificationClickAction.takeIf { it != Int.MIN_VALUE } ?: config.notificationClickAction,
            moreClickAction = directMoreClickAction.takeIf { it != Int.MIN_VALUE } ?: config.moreClickAction,
            lowBatteryReminderEnabled = directLowBatteryReminderEnabled ?: config.lowBatteryReminderEnabled,
            multiBatteryMask = directMultiBatteryMask.takeIf { it != Int.MIN_VALUE } ?: config.multiBatteryMask,
            bottomPopupEnabled = directBottomPopupEnabled ?: config.bottomPopupEnabled,
            l2hcEnabled = directL2hcEnabled ?: config.l2hcEnabled,
            l2hcBitrateKbps = directL2hcBitrateKbps.takeIf { it != Int.MIN_VALUE } ?: config.l2hcBitrateKbps,
            l2hcSampleRate96k = directL2hcSampleRate96k ?: config.l2hcSampleRate96k,
        ).normalized()
    }

    private fun AppConfig.normalized(): AppConfig = copy(
        logLevel = logLevel.coerceIn(LOG_LEVEL_OFF, LOG_LEVEL_DEBUG),
        notificationClickAction = notificationClickAction.normalizedNotificationClickAction(),
        moreClickAction = moreClickAction.normalizedMoreClickAction(),
        multiBatteryMask = multiBatteryMask and MULTI_BATTERY_MASK_MAX,
        l2hcBitrateKbps = l2hcBitrateKbps.normalizedL2hcBitrateKbps(),
    )

    internal fun Int.normalizedL2hcBitrateKbps(): Int = when (this) {
        L2hcConstants.BITRATE_ADAPTIVE,
        L2hcConstants.BITRATE_320,
        L2hcConstants.BITRATE_640,
        L2hcConstants.BITRATE_960,
        -> this
        else -> L2hcConstants.BITRATE_ADAPTIVE
    }

    internal fun Int.normalizedNotificationClickAction(): Int = when (this) {
        NOTIFICATION_CLICK_SYSTEM_SETTINGS,
        NOTIFICATION_CLICK_SMART_AUDIO,
        -> this
        else -> NOTIFICATION_CLICK_MODULE_POPUP
    }

    internal fun Int.normalizedMoreClickAction(): Int = when (this) {
        MORE_CLICK_SMART_AUDIO,
        MORE_CLICK_SYSTEM_SETTINGS,
        MORE_CLICK_MODULE,
        -> this
        else -> MORE_CLICK_MODULE
    }

    private fun SharedPreferences.booleanOrNull(key: String): Boolean? =
        if (contains(key)) getBoolean(key, false) else null

    private fun logConfigChange(source: String, oldConfig: AppConfig, newConfig: AppConfig) {
        val changes = changedFields(oldConfig, newConfig)
        if (changes.isEmpty()) {
            Log.d(TAG, "$source config unchanged: $newConfig")
        } else {
            Log.d(TAG, "$source config changed: ${changes.joinToString()}")
        }
    }

    private fun logPrefsSnapshot(source: String, prefs: SharedPreferences, rawConfig: String?) {
        val all = runCatching { prefs.all }.getOrElse { error -> mapOf("<getAllError>" to error.message) }
        Log.d(
            TAG,
            "$source prefs snapshot class=${prefs.javaClass.name} keys=${all.keys.sorted()} " +
                "$PREF_KEY_CONFIG_JSON=$rawConfig all=$all"
        )
    }

    private fun changedFields(oldConfig: AppConfig, newConfig: AppConfig): List<String> {
        return buildList {
            if (oldConfig.logLevel != newConfig.logLevel) {
                add("logLevel=${oldConfig.logLevel}->${newConfig.logLevel}")
            }
            if (oldConfig.persistentNotificationEnabled != newConfig.persistentNotificationEnabled) {
                add(
                    "persistentNotificationEnabled=${oldConfig.persistentNotificationEnabled}->" +
                        newConfig.persistentNotificationEnabled,
                )
            }
            if (oldConfig.lockscreenNotificationEnabled != newConfig.lockscreenNotificationEnabled) {
                add(
                    "lockscreenNotificationEnabled=${oldConfig.lockscreenNotificationEnabled}->" +
                        newConfig.lockscreenNotificationEnabled,
                )
            }
            if (oldConfig.notificationClickAction != newConfig.notificationClickAction) {
                add("notificationClickAction=${oldConfig.notificationClickAction}->${newConfig.notificationClickAction}")
            }
            if (oldConfig.lowBatteryReminderEnabled != newConfig.lowBatteryReminderEnabled) {
                add(
                    "lowBatteryReminderEnabled=${oldConfig.lowBatteryReminderEnabled}->" +
                        newConfig.lowBatteryReminderEnabled,
                )
            }
            if (oldConfig.moreClickAction != newConfig.moreClickAction) {
                add("moreClickAction=${oldConfig.moreClickAction}->${newConfig.moreClickAction}")
            }
            if (oldConfig.multiBatteryMask != newConfig.multiBatteryMask) {
                add("multiBatteryMask=${oldConfig.multiBatteryMask}->${newConfig.multiBatteryMask}")
            }
            if (oldConfig.bottomPopupEnabled != newConfig.bottomPopupEnabled) {
                add(
                    "bottomPopupEnabled=${oldConfig.bottomPopupEnabled}->" +
                        newConfig.bottomPopupEnabled,
                )
            }
            if (oldConfig.l2hcEnabled != newConfig.l2hcEnabled) {
                add("l2hcEnabled=${oldConfig.l2hcEnabled}->${newConfig.l2hcEnabled}")
            }
            if (oldConfig.l2hcBitrateKbps != newConfig.l2hcBitrateKbps) {
                add("l2hcBitrateKbps=${oldConfig.l2hcBitrateKbps}->${newConfig.l2hcBitrateKbps}")
            }
            if (oldConfig.l2hcSampleRate96k != newConfig.l2hcSampleRate96k) {
                add("l2hcSampleRate96k=${oldConfig.l2hcSampleRate96k}->${newConfig.l2hcSampleRate96k}")
            }
        }
    }
}
