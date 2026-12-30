package moe.chenxy.huaweipods.pods

import moe.chenxy.huaweipods.broadcast.sendHeadsetAppBroadcast

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import java.util.UUID
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.BottomPopupActivity
import moe.chenxy.huaweipods.BottomPopupAutoShowPolicy
import moe.chenxy.huaweipods.BottomPopupSessions
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.config.LowLatencyPrefs
import moe.chenxy.huaweipods.hook.ColorOsAudioRoutePolicyTracker
import moe.chenxy.huaweipods.hook.ColorOsBluetoothWearGateHook
import moe.chenxy.huaweipods.hook.ColorOsSystemBatteryBridge
import moe.chenxy.huaweipods.hook.AudioRouteDecision
import moe.chenxy.huaweipods.hook.AudioRouteGateInput
import moe.chenxy.huaweipods.hook.Log
import moe.chenxy.huaweipods.hook.WearMediaCommand
import moe.chenxy.huaweipods.hook.WearRemoveMediaAction
import moe.chenxy.huaweipods.l2hc.L2hcHvsController
import moe.chenxy.huaweipods.platform.RomFamily
import moe.chenxy.huaweipods.platform.RomIntegrationPolicy
import moe.chenxy.huaweipods.smartaudio.OfficialImageIdentityBridge
import moe.chenxy.huaweipods.utils.MediaControl
import moe.chenxy.huaweipods.utils.miuiStrongToast.MiuiStrongToastUtil
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.BatteryParams
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.PodParams
import moe.chenxy.huaweipods.utils.notificationDisplayName
import moe.chenxy.huaweipods.utils.shouldRefreshBluetoothDisplayName
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.addHuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.normalizedEarbudAvailability
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast

@SuppressLint("MissingPermission", "StaticFieldLeak")
object HuaweiHfpController {
    private const val TAG = "HuaweiPods-HuaweiHfp"
    private const val ANC_CONFIRM_DELAY_MS = 450L
    private const val ANC_REFRESH_MIN_INTERVAL_MS = 750L
    private const val BATTERY_REFRESH_MIN_INTERVAL_MS = 10_000L
    private const val BACKGROUND_BATTERY_REFRESH_INTERVAL_MS = 30_000L
    /** ColorOS 的状态栏、设备空间直接读取系统电量通道，刷新更频繁才能及时反映电量变化。 */
    private const val COLOR_OS_BACKGROUND_BATTERY_REFRESH_INTERVAL_MS = 15_000L
    private const val GESTURE_CONFIRM_DELAY_MS = 300L
    private const val GESTURE_REFRESH_MIN_INTERVAL_MS = 750L
    private const val EQUALIZER_CONFIRM_DELAY_MS = 450L
    private const val EQUALIZER_REFRESH_MIN_INTERVAL_MS = 750L
    private const val FREECLIP2_AUDIO_CONFIRM_DELAY_MS = 450L
    private const val FREECLIP2_SMART_AUDIO_BRIDGE_TIMEOUT_MS = 1_500L
    private const val FREECLIP2_AUDIO_REFRESH_MIN_INTERVAL_MS = 2_500L
    private const val SPATIAL_REFRESH_MIN_INTERVAL_MS = 4_000L
    private const val DEVICE_INFO_REFRESH_MIN_INTERVAL_MS = 60_000L
    private const val LOW_LATENCY_AUTO_APPLY_DELAY_MS = 2_500L
    private const val WEAR_DETECTION_CONFIRM_DELAY_MS = 300L
    private const val WEAR_AND_LOCK_POLL_INTERVAL_MS = 1_500L
    private const val LOCK_POLL_EVERY_N_TICKS = 4
    private const val WEAR_RESUME_PLAY_DELAY_MS = 300L
    private const val LOW_LATENCY_AUTO_APPLY_RETRY_DELAY_MS = 2_500L
    private const val LOW_LATENCY_AUTO_APPLY_MAX_ATTEMPTS = 2
    private const val FREEBUDS3_SNAPSHOT_TTL_MS = 10 * 60_000L
    private val CACHED_NOTIFICATION_RESTORE_DELAYS_MS = longArrayOf(400L, 1_200L)
    private const val EXTRA_STATE_CACHED = "state_cached"
    private const val HOT_RELOAD_ADDRESS_KEY = "huawei_hfp_address"
    private const val HOT_RELOAD_ROUTE_KEY = "huawei_hfp_route"
    private const val HOT_RELOAD_BATTERY_KEY = "huawei_hfp_battery"

    private var context: Context? = null
    private var device: BluetoothDevice? = null
    private var sessionRoute = HuaweiDeviceRoute.UNSUPPORTED
    private var receiverRegistered = false
    @Volatile
    private var currentBattery: BatteryParams? = null
    @Volatile
    private var currentBatteryIsCached = false
    /** 耳机主动上报的整体入耳状态；null 表示本次会话尚未收到。 */
    @Volatile
    private var currentInEar: Boolean? = null
    @Volatile
    private var currentWornCount: Int? = null
    @Volatile
    private var live2B25Confirmed = false
    @Volatile
    private var wearDetectionEnabled: Boolean? = null
    @Volatile
    private var currentDualDevices: List<HuaweiDualDeviceEntry> = emptyList()
    @Volatile
    private var currentLockState: HuaweiConnectionLockState? = null
    @Volatile
    private var currentLockedToOtherDevice = false
    private val audioRoutePolicyTracker = ColorOsAudioRoutePolicyTracker()
    private val wearPlayback = WearPlayback()
    private var wearPollActive = false
    private var wearPollInFlight = false
    private var wearPollTickCount = 0
    private var lockPollInFlight = false
    private var dualDeviceRequestInFlight = false
    @Volatile
    private var currentAnc = HuaweiAncState(NoiseControlMode.UNKNOWN)
    @Volatile
    private var currentAncIsCached = false
    private var currentAncLevel = 0
    private var currentTransparencySubMode = 0xFF
    private var lastDispatchedAncLevel: Int? = null
    @Volatile
    private var currentSpatialMode: FreeClip2SpatialAudioMode? = null
    private var connectedBroadcastSent = false
    private var lastBatteryRequestAt = 0L
    private var lastAncRequestAt = 0L
    private var lastGestureStateRequestAt = 0L
    private var lastEqualizerStateRequestAt = 0L
    private var lastFreeClip2AudioStateRequestAt = 0L
    private var lastSpatialRequestAt = 0L
    private var spatial7iRevision = 0L
    private var spatial7iPendingUntil = 0L
    private var lastDeviceInfoRequestAt = 0L
    private var batteryRequestInFlight = false
    private var ancRequestInFlight = false
    private var pendingAncFallbackState: HuaweiAncState? = null
    private var deviceInfoRequestInFlight = false
    private var equalizerStateRequestInFlight = false
    private var deviceIdentityPublishInFlight = false
    private var deviceIdentityPublished = false
    private var deviceInfoQueryUnavailableLogged = false
    private var currentDeviceInfoIdentity: HuaweiDeviceInfoIdentity? = null
    @Volatile private var sessionGeneration = 0L
    private var freeClipSessionEpoch = 0L
    private var lowLatencyAutoApplyRequest: LowLatencyAutoApplyRequest? = null
    private var lowLatencyAppliedGeneration: Long? = null
    private val lowLatencyWritePolicy = LowLatencyWritePolicy()
    private val freeClip2AudioStateTracker = FreeClip2AudioStateTracker()
    private val bottomPopupAutoShowPolicy = BottomPopupAutoShowPolicy()
    private var bottomPopupSessionId = ""
    private val freeBuds3SnapshotStore = FreeBuds3StateSnapshotStore()
    private val sessionStateLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val freeClip2AudioConfirmationRunnable = Runnable {
        requestFreeClip2AudioState(force = true, pendingOnly = true)
    }
    private var pendingSmartAudioSpatialWrite: PendingSmartAudioSpatialWrite? = null
    private var pendingSmartAudioAudioQuery: PendingSmartAudioAudioQuery? = null
    private val smartAudioSpatialTimeoutRunnable = Runnable {
        val pending = pendingSmartAudioSpatialWrite ?: return@Runnable
        pendingSmartAudioSpatialWrite = null
        if (shouldFallbackAfterSmartAudioBridgeTimeout(pending.accepted)) {
            Log.d(TAG, "Smart Audio spatial bridge unavailable; using direct transaction")
            dispatchDirectFreeClip2AudioWrite(pending.request)
        } else {
            synchronized(sessionStateLock) {
                freeClip2AudioStateTracker.completeWrite(pending.request.token, success = false)
            }
            Log.w(
                TAG,
                "Smart Audio accepted spatial write but readback was delayed; " +
                    "direct RFCOMM fallback suppressed to avoid stealing its control channel",
            )
        }
    }
    private val smartAudioAudioQueryTimeoutRunnable = Runnable {
        val pending = pendingSmartAudioAudioQuery ?: return@Runnable
        pendingSmartAudioAudioQuery = null
        /*
         * “已受理”只表示智慧音频调用了异步查询 API。设备页未创建时，官方 API
         * 可能不会经过 SpatialAudioWidget.setSpatialAudioState()，因而没有任何状态
         * 回调。此处是只读查询，超时后必须直接向耳机核实，否则系统界面
         * 会永久停留在各自的旧缓存。空间音频写入仍沿用下方更保守的冲突策略。
         */
        Log.i(
            TAG,
            "Smart Audio state query produced no confirmed state; " +
                "using direct transaction accepted=${pending.accepted}",
        )
        dispatchDirectFreeClip2AudioStateQuery(pending.request)
    }
    private val lowLatencyAutoApplyRunnable = Runnable {
        applyAutoLowLatency()
    }
    private val isColorOs: Boolean by lazy {
        RomIntegrationPolicy.detect(Build.MANUFACTURER, Build.BRAND) == RomFamily.COLOR_OS
    }
    private val backgroundBatteryRefreshIntervalMs: Long
        get() = if (isColorOs) {
            COLOR_OS_BACKGROUND_BATTERY_REFRESH_INTERVAL_MS
        } else {
            BACKGROUND_BATTERY_REFRESH_INTERVAL_MS
        }
    private var screenStateReceiverRegistered = false
    /** 亮屏恢复电量与实时佩戴/锁定状态轮询；熄屏且无媒体/通话时暂停轮询以省电。 */
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    if (device != null) {
                        requestPrivateBattery()
                        updateWearAndLockPolling()
                        if (isColorOs && live2B25Confirmed && wearDetectionEnabled == true) {
                            requestLiveInEarStatus()
                        }
                        if (isColorOs && HuaweiDualDeviceController.supportsConnectionLock(sessionRoute)) {
                            requestConnectionLockState()
                        }
                    }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    if (isColorOs && !shouldKeepWearPollAlive()) {
                        stopWearAndLockPolling()
                    }
                }
            }
        }
    }
    private val wearAndLockPollRunnable = object : Runnable {
        override fun run() {
            if (!wearPollActive || !isColorOs || device == null) {
                stopWearAndLockPolling()
                return
            }
            if (!shouldKeepWearPollAlive()) {
                stopWearAndLockPolling()
                return
            }
            if (live2B25Confirmed && wearDetectionEnabled == true && !wearPollInFlight) {
                requestLiveInEarStatus()
            }
            if (
                HuaweiDualDeviceController.supportsConnectionLock(sessionRoute) &&
                wearPollTickCount % LOCK_POLL_EVERY_N_TICKS == 0 &&
                !lockPollInFlight
            ) {
                requestConnectionLockState()
            }
            wearPollTickCount++
            if (wearPollActive) {
                mainHandler.postDelayed(this, WEAR_AND_LOCK_POLL_INTERVAL_MS)
            }
        }
    }
    private var backgroundBatteryRefreshActive = false
    private val backgroundBatteryRefreshRunnable = object : Runnable {
        override fun run() {
            if (!backgroundBatteryRefreshActive) return
            if (device == null || !sessionRoute.supportsBackgroundBatteryRefresh) {
                stopBackgroundBatteryRefresh()
                return
            }
            requestPrivateBattery()
            mainHandler.postDelayed(this, backgroundBatteryRefreshIntervalMs)
        }
    }

    fun closeForHotReload() {
        backgroundBatteryRefreshActive = false
        wearPollActive = false
        mainHandler.removeCallbacksAndMessages(null)
        FreeClipControlHost.reset()
        cancelPendingSmartAudioSpatialWrite()
        cancelPendingSmartAudioAudioQuery()
        cancelAutoLowLatency()
        ColorOsBluetoothWearGateHook.clearDevice(device?.address)
        synchronized(sessionStateLock) {
            sessionGeneration++
            lowLatencyWritePolicy.resetSession()
            freeClip2AudioStateTracker.reset()
            audioRoutePolicyTracker.reset()
            wearPlayback.clear()
        }
        val receiverContext = context
        if (receiverRegistered && receiverContext != null) {
            runCatching { receiverContext.unregisterReceiver(receiver) }
                .onFailure { error ->
                    if (error !is IllegalArgumentException) {
                        Log.w(TAG, "Failed to unregister Huawei HFP receiver", error)
                    }
                }
        }
        receiverRegistered = false
        if (screenStateReceiverRegistered && receiverContext != null) {
            runCatching { receiverContext.unregisterReceiver(screenStateReceiver) }
        }
        screenStateReceiverRegistered = false
        HuaweiL2capAncController.disconnect(device)
        context = null
        device = null
        sessionRoute = HuaweiDeviceRoute.UNSUPPORTED
        currentBattery = null
        currentInEar = null
        currentWornCount = null
        live2B25Confirmed = false
        wearDetectionEnabled = null
        currentDualDevices = emptyList()
        currentLockState = null
        currentLockedToOtherDevice = false
        wearPollInFlight = false
        wearPollTickCount = 0
        lockPollInFlight = false
        dualDeviceRequestInFlight = false
        currentAnc = HuaweiAncState(NoiseControlMode.UNKNOWN)
        currentSpatialMode = null
        spatial7iPendingUntil = 0L
        lastSpatialRequestAt = 0L
        currentDeviceInfoIdentity = null
        connectedBroadcastSent = false
        batteryRequestInFlight = false
        ancRequestInFlight = false
        pendingAncFallbackState = null
        equalizerStateRequestInFlight = false
        deviceInfoRequestInFlight = false
        deviceIdentityPublishInFlight = false
    }

    /** 使用纯基础类型交接状态，避免跨 ClassLoader 传 Parcelable。 */
    fun saveHotReloadState(outState: Bundle) {
        synchronized(sessionStateLock) {
            val currentDevice = device ?: return
            outState.putString(HOT_RELOAD_ADDRESS_KEY, currentDevice.address)
            outState.putString(HOT_RELOAD_ROUTE_KEY, sessionRoute.name)
            val battery = currentBattery ?: return
            outState.putIntArray(HOT_RELOAD_BATTERY_KEY, encodeHotReloadBattery(battery))
        }
    }

    fun hotReloadSessionAddress(savedState: Bundle): String? =
        savedState.getString(HOT_RELOAD_ADDRESS_KEY)

    /** 在 HeadsetStateDispatcher 恢复会话后补回电量，并主动重建通知。 */
    fun restoreHotReloadState(savedState: Bundle) {
        val restoredAddress = savedState.getString(HOT_RELOAD_ADDRESS_KEY) ?: return
        val restoredRoute = savedState.getString(HOT_RELOAD_ROUTE_KEY)
            ?.let { runCatching { HuaweiDeviceRoute.valueOf(it) }.getOrNull() }
            ?: return
        val restoredBattery = savedState.getIntArray(HOT_RELOAD_BATTERY_KEY)
            ?.let(::decodeHotReloadBattery)
            ?: return
        synchronized(sessionStateLock) {
            val currentDevice = device ?: return
            if (!currentDevice.address.equals(restoredAddress, ignoreCase = true) ||
                sessionRoute != restoredRoute
            ) {
                return
            }
            // connectPod() 已经发起真实电量查询；若回包先到，不允许旧缓存覆盖新状态。
            if (currentBattery != null && !currentBatteryIsCached) return
            currentBattery = restoredBattery
            currentBatteryIsCached = true
            sendConnectionState("connected")
            sendConnected(force = true)
            sendBattery(restoredBattery, cached = true)
        }
        scheduleCachedNotificationRestore()
        Log.i(TAG, "API 102 battery state restored device=$restoredAddress")
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val receivedIntent = intent ?: return
            val action = receivedIntent.action ?: return
            if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(action, sentFromPackage)) {
                Log.w(TAG, "Rejected untrusted broadcast action=$action sender=$sentFromPackage")
                return
            }
            if (receivedIntent.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                val changedDevice = receivedIntent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java,
                ) ?: return
                if (receivedIntent.getIntExtra(
                        BluetoothDevice.EXTRA_BOND_STATE,
                        changedDevice.bondState,
                    ) == BluetoothDevice.BOND_NONE
                ) {
                    context?.let {
                        freeBuds3SnapshotStore.clearForAddress(it, changedDevice.address)
                    }
                    Log.i(TAG, "FreeBuds 3 cached state cleared after unbond device=${changedDevice.address}")
                }
                return
            }
            if (action == BluetoothDevice.ACTION_ALIAS_CHANGED || action == BluetoothDevice.ACTION_NAME_CHANGED) {
                val changedDevice = receivedIntent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                synchronized(sessionStateLock) {
                    if (shouldRefreshBluetoothDisplayName(device?.address, changedDevice?.address, currentBattery != null)) {
                        // Presentation only: do not start a session or turn cached battery into a fresh reading.
                        currentBattery?.let { sendBattery(it, cached = true) }
                        restoreCurrentNotification(presentationOnly = true)
                    }
                }
                return
            }
            when (HuaweiPodsAction.canonical(receivedIntent.action)) {
                HuaweiPodsAction.ACTION_PODS_UI_INIT,
                HuaweiPodsAction.ACTION_REFRESH_STATUS -> {
                    synchronized(sessionStateLock) {
                        sendConnectionState("connected")
                        sendConnected(force = true)
                        currentBattery?.let { sendBattery(it, cached = currentBatteryIsCached) }
                        // 我的设备 / 模块界面打开时读取耳机实时电量，而不只是重发缓存（受 10 秒限流）。
                        if (isColorOs) requestPrivateBattery()
                        if (receivedIntent.getBooleanExtra(
                                HuaweiPodsAction.EXTRA_RESTORE_NOTIFICATION,
                                false,
                            )
                        ) {
                            restoreCurrentNotification()
                        }
                    }
                    requestOfficialImageIdentity()
                    requestPrivateBattery()
                    scheduleAutoLowLatency()
                    if (sessionRoute.supportsAnc) {
                        val requestStarted = requestAncState()
                        synchronized(sessionStateLock) {
                            if (!requestStarted || currentAnc.mode.isKnown()) {
                                sendAnc(currentAnc, cached = currentAncIsCached)
                            }
                            if (currentAnc.mode == NoiseControlMode.NOISE_CANCELLATION ||
                                sessionRoute.supportsAncDirectionDial
                            ) {
                                sendAncLevel(currentAncLevel)
                            }
                        }
                    }
                    if (sessionRoute == HuaweiDeviceRoute.HUAWEI_FREECLIP2) {
                        requestFreeClip2AudioState()
                    } else if (sessionRoute.supportsSpatialAudio) {
                        currentSpatialMode?.let(::sendHuaweiSpatialState)
                        requestHuaweiSpatialState()
                    }
                    if (sessionRoute == HuaweiDeviceRoute.HUAWEI_FREEBUDS6I) {
                        requestHuaweiEqualizerState()
                    }
                    if (sessionRoute.supportsLowLatencyControl) {
                        sendLowLatencyState(
                            LowLatencyPrefs.desiredForHook(
                                device?.address.orEmpty(),
                                sessionRoute,
                            ) ?: false,
                        )
                    }
                }
                HuaweiPodsAction.ACTION_ANC_SELECT -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = true)) return
                    if (!receivedIntent.hasExtra("status")) {
                        Log.w(TAG, "Huawei ANC skipped: missing status")
                        return
                    }
                    val subMode = receivedIntent.getIntExtra("submode", -1).takeIf {
                        receivedIntent.hasExtra("submode") && it >= 0
                    }
                    setAncMode(receivedIntent.getIntExtra("status", NoiseControlMode.UNKNOWN.broadcastStatus), subMode)
                }
                HuaweiPodsAction.ACTION_CYCLE_ANC -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = true)) return
                    val knownMode = currentAnc.mode.takeIf(NoiseControlMode::isKnown) ?: run {
                        Log.i(TAG, "Huawei ANC cycle deferred until current state is known")
                        if (!requestAncState(force = true)) {
                            setAncMode(NoiseControlMode.NOISE_CANCELLATION.broadcastStatus)
                        }
                        return
                    }
                    val nextMode = nextHuaweiAncMode(sessionRoute, knownMode)
                    Log.i(TAG, "Huawei ANC cycle current=$knownMode next=$nextMode")
                    setAncMode(nextMode.broadcastStatus)
                }
                HuaweiPodsAction.ACTION_HUAWEI_ANC_LEVEL_SET -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = true)) return
                    setAncLevel(receivedIntent.getIntExtra("level", currentAncLevel))
                }
                HuaweiPodsAction.ACTION_HUAWEI_ANC_REFRESH -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = false)) return
                    if (currentAnc.mode.isKnown()) {
                        sendAnc(currentAnc, cached = true)
                    }
                    if (sessionRoute.supportsAncStateReadback) {
                        requestAncState(force = true)
                    }
                }
                HuaweiPodsAction.ACTION_HUAWEI_LOW_LATENCY_SET -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = true)) return
                    setLowLatency(receivedIntent)
                }
                HuaweiPodsAction.ACTION_FREECLIP_CONTROL_REQUEST -> {
                    receivedIntent.setExtrasClassLoader(FreeClipControlHost::class.java.classLoader)
                    if (!targetsCurrentSession(receivedIntent, requireAddress = true)) return
                    val currentContext = context ?: return
                    val currentDevice = device ?: return
                    val route = sessionRoute
                    val generation = sessionGeneration
                    val address = currentDevice.address
                    FreeClipControlHost.handle(
                        currentContext, currentDevice, route, receivedIntent, mainHandler,
                        generation, freeClipSessionEpoch,
                    ) { isCurrentSession(generation, address, route) }
                }
                HuaweiPodsAction.ACTION_SHARED_CONTROL_REQUEST -> {
                    if (sentFromPackage != BuildConfig.APPLICATION_ID ||
                        !targetsCurrentSession(receivedIntent, requireAddress = true)) return
                    val currentContext = context ?: return
                    val currentDevice = device ?: return
                    val route = sessionRoute
                    val generation = sessionGeneration
                    val address = currentDevice.address
                    HuaweiSharedControlHost.handle(
                        currentContext, currentDevice, route, receivedIntent,
                        writeLowLatency = { enabled, complete -> setLowLatency(enabled, complete) },
                        writeLowLatencyVerified = ::setFreeClip2LowLatencyVerified,
                        write7iSpatial = ::setFreeBuds7iSpatial,
                        onEqualizerConfirmed = ::sendHuaweiEqualizerState,
                    ) { isCurrentSession(generation, address, route) }
                }
                HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_SET -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = true)) return
                    setWearDetection(receivedIntent)
                }
                HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_REFRESH -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = false)) return
                    requestWearDetectionState()
                }
                HuaweiPodsAction.ACTION_HUAWEI_DUAL_DEVICE_REFRESH -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = false)) return
                    requestDualDeviceSnapshot(force = true)
                }
                HuaweiPodsAction.ACTION_HUAWEI_DUAL_DEVICE_LOCK_SET -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = true)) return
                    val targetId = receivedIntent.getStringExtra(HuaweiPodsAction.EXTRA_DUAL_DEVICE_TARGET_ID)
                        ?.takeIf(String::isNotBlank) ?: return
                    if (!receivedIntent.hasExtra(HuaweiPodsAction.EXTRA_DUAL_DEVICE_LOCK)) return
                    val lock = receivedIntent.getBooleanExtra(HuaweiPodsAction.EXTRA_DUAL_DEVICE_LOCK, false)
                    setDualDeviceConnectionLock(targetId, lock)
                }
                HuaweiPodsAction.ACTION_HUAWEI_LEGACY_DEBUG_SEND -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = true)) return
                    if (BuildConfig.DEBUG) sendLegacyDebugHex(receivedIntent.getStringExtra("hex").orEmpty())
                }
                HuaweiPodsAction.ACTION_HUAWEI_GESTURE_SET -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = true)) return
                    setGesture(receivedIntent)
                }
                HuaweiPodsAction.ACTION_HUAWEI_GESTURE_REFRESH -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = false)) return
                    requestGestureState(
                        requestedAddress = receivedIntent.getStringExtra(HuaweiGestureController.EXTRA_ADDRESS),
                        force = receivedIntent.getBooleanExtra("force", false),
                    )
                }
                HuaweiPodsAction.ACTION_FREECLIP2_AUDIO_SET -> {
                    if (!targetsCurrentFreeClip2Session(receivedIntent)) return
                    setFreeClip2Audio(receivedIntent)
                }
                HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_SET,
                HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_REFRESH -> {
                    val isSet = HuaweiPodsAction.canonical(receivedIntent.action) ==
                        HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_SET
                    if (!targetsCurrentSession(receivedIntent, requireAddress = isSet)) return
                    handleHuaweiSpatial(receivedIntent, isSet)
                }
                HuaweiPodsAction.ACTION_FREECLIP2_AUDIO_REFRESH -> {
                    if (!targetsCurrentFreeClip2Session(receivedIntent)) return
                    requestFreeClip2AudioState(
                        force = receivedIntent.getBooleanExtra("force", false),
                    )
                }
                HuaweiPodsAction.ACTION_HUAWEI_EQUALIZER_PRESET_SET -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = true)) return
                    setHuaweiEqualizerPreset(receivedIntent)
                }
                HuaweiPodsAction.ACTION_HUAWEI_EQUALIZER_REFRESH -> {
                    if (!targetsCurrentSession(receivedIntent, requireAddress = false)) return
                    requestHuaweiEqualizerState(
                        force = receivedIntent.getBooleanExtra("force", false),
                    )
                }
                HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_RESULT -> {
                    handleSmartAudioFreeClip2Result(receivedIntent, sentFromPackage)
                }
                HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_QUERY_RESULT -> {
                    handleSmartAudioFreeClip2QueryResult(receivedIntent, sentFromPackage)
                }
                HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_STATE -> {
                    handleSmartAudioFreeClip2State(receivedIntent, sentFromPackage)
                }
            }
        }
    }

    fun connectPod(
        context: Context,
        device: BluetoothDevice,
        isSessionRestore: Boolean = false,
    ) {
        val route = device.huaweiDeviceRoute()
        if (!route.isSupported) {
            Log.w(TAG, "Huawei session skipped: unsupported device=${device.address}")
            return
        }
        val restoredCachedBattery = synchronized(sessionStateLock) {
            ensureSession(context, device, route)
            // 同一代次的重复 connectPod 不得把恢复会话升级为允许自动弹窗。
            bottomPopupAutoShowPolicy.beginSession(sessionGeneration, isSessionRestore)
            val restored = restoreFreeBuds3StateAfterProcessRestart(context, device, route)
            sendConnectionState("connecting")
            sendConnected()
            restored?.battery?.let { sendBattery(it, cached = true) }
            restored?.moduleAnc?.let { sendAnc(it, cached = true) }
            restored?.battery != null
        }
        if (restoredCachedBattery) scheduleCachedNotificationRestore()
        // 开盖即弹：仅在真实新连接时弹出底部卡片；模块热重载/进程重启恢复已有连接
        // （isSessionRestore=true）时不弹窗，避免用户没有重新开盖却被打扰。
        // 卡片不等待较慢的 RFCOMM 电量查询，电量稍后通过广播自动回填。
        maybeShowBottomPopup(context, device)
        // 电量查询提到 RFCOMM 队列最前，让流体云与弹窗尽早拿到真实电量，不再被其他查询阻塞。
        requestPrivateBattery()
        requestOfficialImageIdentity(force = true)
        requestAncState(force = true)
        scheduleAutoLowLatency()
        if (route == HuaweiDeviceRoute.HUAWEI_FREECLIP2) {
            requestFreeClip2AudioState(force = true)
        } else if (route.supportsSpatialAudio) {
            requestHuaweiSpatialState()
        }
        if (route == HuaweiDeviceRoute.HUAWEI_FREEBUDS6I) {
            requestHuaweiEqualizerState(force = true)
        }
        if (isColorOs && HuaweiWearDetectionController.supports(route)) {
            if (HuaweiWearDetectionController.supportsDefaultLiveInEarPolling(route)) {
                live2B25Confirmed = true
            }
            requestWearDetectionState()
            requestLiveInEarStatus()
        }
        if (isColorOs && HuaweiDualDeviceController.supportsConnectionLock(route)) {
            requestConnectionLockState()
        }
        updateWearAndLockPolling()
    }

    internal fun audioSessionAddress(): String? = synchronized(sessionStateLock) { device?.address }
    internal fun audioSessionGeneration(): Long = synchronized(sessionStateLock) { sessionGeneration }

    fun disconnectedPod(context: Context, device: BluetoothDevice) {
        synchronized(sessionStateLock) {
            if (this.device?.address != device.address) return
            FreeClipControlHost.reset()
            if (sessionRoute == HuaweiDeviceRoute.HUAWEI_FREEBUDS3) {
                freeBuds3SnapshotStore.markDisconnected(
                    context = context,
                    address = device.address,
                    route = sessionRoute,
                    disconnectedAtMs = System.currentTimeMillis(),
                    writerBootCount = currentBootCount(context),
                )
            }
            stopBackgroundBatteryRefresh()
            stopWearAndLockPolling()
            ColorOsBluetoothWearGateHook.clearDevice(device.address)
            ColorOsSystemBatteryBridge.clear(context, device)
            MiuiStrongToastUtil.cancelPodsNotificationByMiuiBt(context, device)
            sendAppBroadcast(HuaweiPodsAction.ACTION_PODS_DISCONNECTED) {
                putExtra("address", device.address)
            }
            sendExternalBroadcast(HuaweiPodsAction.ACTION_PODS_DISCONNECTED) {
                putExtra("address", device.address)
            }
            currentBattery = null
            currentBatteryIsCached = false
            currentInEar = null
            currentWornCount = null
            live2B25Confirmed = false
            wearDetectionEnabled = null
            currentDualDevices = emptyList()
            currentLockState = null
            currentLockedToOtherDevice = false
            wearPollInFlight = false
            wearPollTickCount = 0
            lockPollInFlight = false
            dualDeviceRequestInFlight = false
            audioRoutePolicyTracker.reset()
            wearPlayback.clear()
            currentAnc = HuaweiAncState(NoiseControlMode.UNKNOWN)
            currentAncIsCached = false
            currentAncLevel = 0
            currentTransparencySubMode = 0xFF
            lastDispatchedAncLevel = null
            currentSpatialMode = null
            spatial7iPendingUntil = 0L
            connectedBroadcastSent = false
            lastBatteryRequestAt = 0L
            lastAncRequestAt = 0L
            lastGestureStateRequestAt = 0L
            lastEqualizerStateRequestAt = 0L
            lastFreeClip2AudioStateRequestAt = 0L
            lastSpatialRequestAt = 0L
            lastDeviceInfoRequestAt = 0L
            batteryRequestInFlight = false
            ancRequestInFlight = false
            pendingAncFallbackState = null
            deviceInfoRequestInFlight = false
            equalizerStateRequestInFlight = false
            deviceIdentityPublishInFlight = false
            deviceIdentityPublished = false
            deviceInfoQueryUnavailableLogged = false
            currentDeviceInfoIdentity = null
            cancelAutoLowLatency()
            sessionGeneration++
            lowLatencyWritePolicy.resetSession()
            synchronized(sessionStateLock) { freeClip2AudioStateTracker.reset() }
            mainHandler.removeCallbacks(freeClip2AudioConfirmationRunnable)
            cancelPendingSmartAudioSpatialWrite()
            cancelPendingSmartAudioAudioQuery()
            this.device = null
            this.context = null
            sessionRoute = HuaweiDeviceRoute.UNSUPPORTED
            L2hcHvsController.onWearCountChanged(device.address, null)
            HuaweiL2capAncController.disconnect(device)
            Log.d(TAG, "Huawei HFP disconnected device=${device.address}")
        }
    }

    fun handleAtCommand(
        context: Context,
        device: BluetoothDevice,
        text: String
    ): BatteryParams? {
        val result = HuaweiBatteryParser.parse(text) ?: return null
        val route = device.huaweiDeviceRoute()
        if (!route.isSupported) {
            Log.w(TAG, "Huawei battery ignored: unsupported device=${device.address}")
            return null
        }
        return synchronized(sessionStateLock) {
            // A late AT response from a closed/previous device must not recreate or replace
            // the session; connection ownership is established by the fresh Profile check.
            if (!this.device?.address.equals(device.address, ignoreCase = true)) {
                // Still consume the recognized AT command; do not let the stock stack send
                // an unsupported-command error just because session ownership changed.
                return@synchronized result.battery.normalizedEarbudAvailability()
            }
            ensureSession(context, device, route)
            val battery = result.battery.normalizedEarbudAvailability()
            currentBattery = battery
            currentBatteryIsCached = false
            if (route == HuaweiDeviceRoute.HUAWEI_FREEBUDS3) {
                freeBuds3SnapshotStore.saveRealBattery(
                    context = context,
                    address = device.address,
                    route = route,
                    battery = battery,
                    capturedAtMs = System.currentTimeMillis(),
                    writerPid = Process.myPid(),
                    writerBuild = BuildConfig.MODULE_BUILD_ID,
                    writerBootCount = currentBootCount(context),
                )
            }
            sendConnectionState("connected")
            sendConnected()
            sendBattery(battery)
            MiuiStrongToastUtil.showPodsNotificationByMiuiBt(context, battery, device)
            maybeShowBottomPopup(context, device)
            Log.i(TAG, "Huawei battery parsed device=${device.address} values=${result.values}")
            battery
        }
    }

    fun setAncMode(status: Int, subMode: Int? = null) {
        val currentDevice = device ?: run {
            Log.w(TAG, "Huawei ANC skipped: device null status=$status")
            return
        }
        if (!sessionRoute.isSupported) {
            Log.w(TAG, "Huawei ANC skipped: unsupported device=${currentDevice.address}")
            return
        }
        if (!sessionRoute.supportsAnc) {
            Log.w(TAG, "Huawei ANC skipped: feature unavailable device=${currentDevice.address}")
            return
        }
        val currentContext = context ?: run {
            Log.w(TAG, "Huawei ANC skipped: context null status=$status device=${currentDevice.address}")
            return
        }
        val targetMode = NoiseControlMode.fromBroadcastStatus(status)
        if (!targetMode.isKnown()) {
            Log.w(TAG, "Huawei ANC skipped: unknown status=$status device=${currentDevice.address}")
            sendAnc(currentAnc)
            return
        }
        if (targetMode == NoiseControlMode.TRANSPARENCY && !sessionRoute.supportsTransparency) {
            Log.w(TAG, "Huawei transparency skipped: feature unavailable device=${currentDevice.address}")
            sendAnc(currentAnc)
            return
        }
        if (
            targetMode == NoiseControlMode.NOISE_CANCELLATION &&
            sessionRoute.supportsDiscreteAncLevels &&
            subMode != null &&
            !sessionRoute.supportsAncSubMode(subMode)
        ) {
            Log.w(TAG, "Huawei ANC submode skipped: unsupported subMode=$subMode route=$sessionRoute")
            sendAnc(currentAnc)
            return
        }
        val rememberedSubMode = when (targetMode) {
            NoiseControlMode.NOISE_CANCELLATION ->
                subMode ?: currentAncLevel.takeIf { sessionRoute.supportsDiscreteAncLevels }
            NoiseControlMode.TRANSPARENCY -> subMode ?: currentTransparencySubMode
            else -> null
        }
        val normalizedSubMode = normalizeHuaweiAncSubMode(
            route = sessionRoute,
            mode = targetMode,
            requestedSubMode = rememberedSubMode,
            previousState = currentAnc,
        )
        val previousState = currentAnc
        val commandSubMode = huaweiAncCommandSubMode(
            route = sessionRoute,
            targetMode = targetMode,
            normalizedSubMode = normalizedSubMode,
            previousState = previousState,
        )
        val requestedAddress = currentDevice.address
        val requestedRoute = sessionRoute
        val requestedGeneration = sessionGeneration
        // FF is a verified mode-transition token, not a semantic ANC level. The subsequent
        // readback supplies the actual level retained by the earbuds.
        val targetState = HuaweiAncState(targetMode, normalizedSubMode)
        Log.i(
            TAG,
            "Huawei ANC dispatch mode=$targetMode subMode=$commandSubMode device=${currentDevice.address}",
        )
        HuaweiL2capAncController.setAncMode(
            currentContext,
            currentDevice,
            requestedRoute,
            targetMode,
            commandSubMode,
        ) { success ->
            synchronized(sessionStateLock) {
                if (!isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) return@setAncMode
                val supportsReadback = requestedRoute.supportsAncStateReadback
                if (!success) {
                    Log.w(TAG, "Huawei ANC write failed device=$requestedAddress; requesting confirmed state")
                    if (supportsReadback) {
                        scheduleAncConfirmation(requestedGeneration, requestedAddress, requestedRoute, previousState)
                    } else {
                        sendAnc(previousState)
                    }
                    return@setAncMode
                }
                currentAnc = targetState
                currentAncIsCached = false
                rememberAncSubMode(targetState)
                if (requestedRoute == HuaweiDeviceRoute.HUAWEI_FREEBUDS3) {
                    freeBuds3SnapshotStore.saveModuleAnc(
                        context = currentContext,
                        address = requestedAddress,
                        route = requestedRoute,
                        state = targetState,
                        capturedAtMs = System.currentTimeMillis(),
                        writerPid = Process.myPid(),
                        writerBuild = BuildConfig.MODULE_BUILD_ID,
                        writerBootCount = currentBootCount(currentContext),
                    )
                }
                sendAnc(targetState)
                if (supportsReadback) {
                    scheduleAncConfirmation(requestedGeneration, requestedAddress, requestedRoute, targetState)
                }
            }
        }
    }

    private fun targetsCurrentSession(intent: Intent, requireAddress: Boolean): Boolean {
        val activeDevice = device ?: return false
        val requestedAddress = intent.getStringExtra("address")?.takeIf(String::isNotBlank)
        if (requireAddress && requestedAddress == null) {
            Log.w(TAG, "Huawei command ignored: missing target address action=${intent.action}")
            return false
        }
        if (requestedAddress != null && !requestedAddress.equals(activeDevice.address, ignoreCase = true)) {
            Log.w(
                TAG,
                "Huawei command ignored: target mismatch action=${intent.action} " +
                    "requested=$requestedAddress current=${activeDevice.address}",
            )
            return false
        }
        val requestedRoute = decodeHuaweiDeviceRouteFromBroadcast(
            intent.getStringExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE),
        )
        if (requestedRoute == null) {
            Log.w(TAG, "Huawei command ignored: missing or invalid route action=${intent.action}")
            return false
        }
        if (!matchesHuaweiSessionTarget(
                activeAddress = activeDevice.address,
                activeRoute = sessionRoute,
                requestedAddress = requestedAddress,
                requestedRoute = requestedRoute,
                requireAddress = requireAddress,
            )
        ) {
            Log.w(
                TAG,
                "Huawei command ignored: route mismatch action=${intent.action} " +
                    "requested=$requestedRoute current=$sessionRoute",
            )
            return false
        }
        return true
    }

    private fun handleHuaweiSpatial(intent: Intent, isSet: Boolean) {
        if (!sessionRoute.supportsSpatialAudio) return
        val ctx = context ?: return
        val target = device ?: return
        val generation = sessionGeneration
        val address = target.address
        val route = sessionRoute
        val force = intent.getBooleanExtra("force", false)
        if (route == HuaweiDeviceRoute.HUAWEI_FREECLIP2) {
            if (isSet) {
                val mode = FreeClip2SpatialAudioMode.fromExtraValue(
                    intent.getStringExtra(HuaweiPodsAction.EXTRA_HUAWEI_SPATIAL_MODE),
                ) ?: return
                dispatchFreeClip2SpatialModeWrite(mode)
            } else {
                currentSpatialMode?.let { sendHuaweiSpatialState(it, cached = true) }
                requestFreeClip2AudioState(force = force)
            }
            return
        }
        if (!isSet) {
            currentSpatialMode?.let { sendHuaweiSpatialState(it, cached = true) }
            requestHuaweiSpatialState(force = force)
            return
        }
        val mode = FreeClip2SpatialAudioMode.fromExtraValue(
            intent.getStringExtra(HuaweiPodsAction.EXTRA_HUAWEI_SPATIAL_MODE),
        ) ?: return
        val onSetComplete: (Boolean) -> Unit = { success ->
            if (isCurrentSession(generation, address, route)) {
                if (success) {
                    sendHuaweiSpatialState(mode)
                    Log.i(TAG, "Huawei spatial confirmed route=$route mode=$mode")
                } else {
                    requestHuaweiSpatialState(force = true)
                }
            }
        }
        when (route) {
            HuaweiDeviceRoute.HUAWEI_FREEBUDS7 ->
                HuaweiFreeBuds7Controller.setSpatial(ctx, target, mode, onSetComplete)
            HuaweiDeviceRoute.HUAWEI_FREEBUDS7I ->
                setFreeBuds7iSpatial(mode, SystemClock.elapsedRealtime() + 8_000L) { }
            HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5 ->
                HuaweiFreeBudsPro5Controller.setSpatialAudioMode(ctx, target, mode, onSetComplete)
            else -> Unit
        }
    }

    private fun setFreeBuds7iSpatial(
        mode: FreeClip2SpatialAudioMode,
        deadline: Long,
        complete: (FreeClip2SpatialAudioMode?) -> Unit,
    ) {
        val route = HuaweiDeviceRoute.HUAWEI_FREEBUDS7I
        val ctx = context ?: return complete(null)
        val target = device ?: return complete(null)
        val address = target.address
        val generation = sessionGeneration
        val revision = synchronized(sessionStateLock) {
            val now = SystemClock.elapsedRealtime()
            // The tile cycles from confirmed state. Repeated taps during a pending write
            // must not enqueue the same write again or invalidate its confirmation.
            if (!isCurrentSession(generation, address, route) || now >= deadline || now < spatial7iPendingUntil) {
                return complete(null)
            }
            spatial7iPendingUntil = deadline
            ++spatial7iRevision
        }
        fun current() = isCurrentSession(generation, address, route) && revision == spatial7iRevision
        HuaweiFreeBuds7iController.writeSpatialInHost(
            ctx, target, mode,
            stillCurrent = { synchronized(sessionStateLock) { current() && SystemClock.elapsedRealtime() < deadline } },
        ) { actual ->
            synchronized(sessionStateLock) {
                if (!current()) return@writeSpatialInHost complete(null)
                spatial7iPendingUntil = 0L
                if (actual != null) sendHuaweiSpatialState(actual)
                if (actual != mode) Log.w(TAG, "FreeBuds 7i spatial requested=$mode readback=$actual")
                complete(actual)
            }
        }
    }

    private fun requestHuaweiSpatialState(force: Boolean = false) {
        val ctx = context ?: return
        val target = device ?: return
        val route = sessionRoute
        if (route != HuaweiDeviceRoute.HUAWEI_FREEBUDS7 &&
            route != HuaweiDeviceRoute.HUAWEI_FREEBUDS7I &&
            route != HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5
        ) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        val revision = synchronized(sessionStateLock) {
            if (route == HuaweiDeviceRoute.HUAWEI_FREEBUDS7I && now < spatial7iPendingUntil) return
            spatial7iRevision
        }
        if (!force && now - lastSpatialRequestAt < SPATIAL_REFRESH_MIN_INTERVAL_MS) return
        lastSpatialRequestAt = now
        val generation = sessionGeneration
        val address = target.address
        val onResult: (FreeClip2SpatialAudioMode?) -> Unit = { mode ->
            synchronized(sessionStateLock) {
                if (mode != null && isCurrentSession(generation, address, route) &&
                    (route != HuaweiDeviceRoute.HUAWEI_FREEBUDS7I || revision == spatial7iRevision)
                ) sendHuaweiSpatialState(mode)
            }
        }
        when (route) {
            HuaweiDeviceRoute.HUAWEI_FREEBUDS7 ->
                HuaweiFreeBuds7Controller.requestSpatial(ctx, target, onResult)
            HuaweiDeviceRoute.HUAWEI_FREEBUDS7I ->
                HuaweiFreeBuds7iController.requestSpatialAudioMode(ctx, target, onResult)
            HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5 ->
                HuaweiFreeBudsPro5Controller.requestSpatialAudioMode(ctx, target, onResult)
            else -> Unit
        }
    }

    private fun sendHuaweiSpatialState(mode: FreeClip2SpatialAudioMode, cached: Boolean = false) {
        if (!cached) currentSpatialMode = mode
        val fill: Intent.() -> Unit = {
            putExtra(HuaweiPodsAction.EXTRA_HUAWEI_SPATIAL_MODE, mode.extraValue)
            if (cached) putExtra(EXTRA_STATE_CACHED, true)
        }
        sendAppBroadcast(HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_CHANGED, fill)
        sendExternalBroadcast(HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_CHANGED, fill)
    }

    private fun targetsCurrentFreeClip2Session(intent: Intent): Boolean {
        val activeDevice = device ?: return false
        val requestedAddress = intent.getStringExtra("address")
        val requestedRoute = decodeHuaweiDeviceRouteFromBroadcast(
            intent.getStringExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE),
        )
        if (!matchesFreeClip2AudioSessionTarget(
                activeAddress = activeDevice.address,
                activeRoute = sessionRoute,
                requestedAddress = requestedAddress,
                requestedRoute = requestedRoute,
            )
        ) {
            Log.w(
                TAG,
                "FreeClip 2 audio command ignored: target mismatch action=${intent.action} " +
                    "requestedAddress=$requestedAddress requestedRoute=$requestedRoute " +
                    "currentAddress=${activeDevice.address} currentRoute=$sessionRoute",
            )
            return false
        }
        return true
    }

    private fun dispatchFreeClip2SpatialModeWrite(mode: FreeClip2SpatialAudioMode) {
        dispatchFreeClip2AudioWrite(
            kind = HuaweiPodsAction.FREECLIP2_AUDIO_KIND_SPATIAL_MODE,
            value = mode.extraValue,
            update = FreeClip2AudioState(mode = mode),
        )
    }

    private fun setFreeClip2Audio(intent: Intent) {
        val kind = intent.getStringExtra(HuaweiPodsAction.EXTRA_FREECLIP2_AUDIO_KIND)
        val value = intent.getStringExtra(HuaweiPodsAction.EXTRA_FREECLIP2_AUDIO_VALUE)
        val update = when (kind) {
            HuaweiPodsAction.FREECLIP2_AUDIO_KIND_SPATIAL_MODE -> {
                val mode = FreeClip2SpatialAudioMode.fromExtraValue(value) ?: run {
                    Log.w(TAG, "FreeClip 2 audio skipped: invalid spatial mode=$value")
                    return
                }
                FreeClip2AudioState(mode = mode)
            }
            HuaweiPodsAction.FREECLIP2_AUDIO_KIND_SPATIAL_SCENE -> {
                val scene = FreeClip2SpatialScene.fromExtraValue(value) ?: run {
                    Log.w(TAG, "FreeClip 2 audio skipped: invalid spatial scene=$value")
                    return
                }
                FreeClip2AudioState(scene = scene)
            }
            HuaweiPodsAction.FREECLIP2_AUDIO_KIND_SOUND_EFFECT -> {
                val effect = FreeClip2SoundEffect.fromExtraValue(value) ?: run {
                    Log.w(TAG, "FreeClip 2 audio skipped: invalid sound effect=$value")
                    return
                }
                if (!effect.isSelectable) {
                    Log.w(TAG, "FreeClip 2 audio skipped: read-only sound effect=$value")
                    return
                }
                FreeClip2AudioState(effect = effect)
            }
            else -> {
                Log.w(TAG, "FreeClip 2 audio skipped: invalid kind=$kind")
                return
            }
        }
        dispatchFreeClip2AudioWrite(requireNotNull(kind), value.orEmpty(), update)
    }

    private fun dispatchFreeClip2AudioWrite(
        kind: String,
        value: String,
        update: FreeClip2AudioState,
    ) {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        val writeToken = synchronized(sessionStateLock) {
            freeClip2AudioStateTracker.beginWrite(update, SystemClock.elapsedRealtime())
        } ?: run {
            Log.d(TAG, "FreeClip 2 duplicate audio write ignored kind=$kind value=$value device=$requestedAddress")
            return
        }
        val request = FreeClip2AudioWriteRequest(
            context = currentContext,
            device = currentDevice,
            generation = requestedGeneration,
            address = requestedAddress,
            kind = kind,
            value = value,
            update = update,
            token = writeToken,
        )
        if (update.mode != null &&
            L2hcHvsController.tryHandleSpatialMode(
                currentContext,
                currentDevice,
                sessionRoute,
                update.mode,
            ) { ok ->
                if (ok) {
                    acceptFreeClip2WriteConfirmation(
                        request,
                        FreeClip2AudioState(mode = update.mode),
                        source = "l2hc-hvs",
                    )
                } else {
                    synchronized(sessionStateLock) {
                        freeClip2AudioStateTracker.completeWrite(request.token, success = false)
                    }
                }
            }
        ) {
            return
        }
        if (update.scene != null &&
            L2hcHvsController.tryHandleSpatialScene(
                currentContext,
                currentDevice,
                sessionRoute,
                update.scene,
            )
        ) {
            acceptFreeClip2WriteConfirmation(
                request,
                FreeClip2AudioState(scene = update.scene),
                source = "l2hc-hvs",
            )
            return
        }
        if (update.mode != null) {
            dispatchSmartAudioSpatialWrite(request, update.mode)
        } else {
            dispatchDirectFreeClip2AudioWrite(request)
        }
    }

    private fun dispatchSmartAudioSpatialWrite(
        request: FreeClip2AudioWriteRequest,
        mode: FreeClip2SpatialAudioMode,
    ) {
        cancelPendingSmartAudioSpatialWrite()
        val pending = PendingSmartAudioSpatialWrite(
            nonce = UUID.randomUUID().toString(),
            mode = mode,
            request = request,
        )
        pendingSmartAudioSpatialWrite = pending
        val dispatched = runCatching {
            request.context.sendIdentitySharingBroadcast(
                Intent(HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_SET).apply {
                    putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_NONCE, pending.nonce)
                    putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_ADDRESS, request.address)
                    putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_MODE, mode.protocolValue)
                    setPackage(SmartAudioFreeClip2BridgePolicy.SMART_AUDIO_PACKAGE)
                    addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                },
            )
        }.onFailure {
            Log.w(TAG, "Unable to dispatch Smart Audio spatial bridge request", it)
        }.isSuccess
        if (!dispatched) {
            pendingSmartAudioSpatialWrite = null
            dispatchDirectFreeClip2AudioWrite(request)
            return
        }
        mainHandler.postDelayed(
            smartAudioSpatialTimeoutRunnable,
            FREECLIP2_SMART_AUDIO_BRIDGE_TIMEOUT_MS,
        )
    }

    private fun handleSmartAudioFreeClip2Result(intent: Intent, senderPackage: String?) {
        if (!SmartAudioFreeClip2BridgePolicy.isTrustedResultSender(senderPackage)) {
            Log.w(TAG, "Rejected untrusted Smart Audio spatial result")
            return
        }
        val pending = pendingSmartAudioSpatialWrite ?: return
        val nonce = SmartAudioFreeClip2BridgePolicy.normalizeNonce(
            intent.getStringExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_NONCE),
        ) ?: return
        val address = SmartAudioFreeClip2BridgePolicy.normalizeAddress(
            intent.getStringExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_ADDRESS),
        ) ?: return
        val requestedMode = FreeClip2SpatialAudioMode.fromProtocolValue(
            intent.getIntExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_MODE, -1),
        ) ?: return
        if (
            nonce != pending.nonce ||
            !address.equals(pending.request.address, ignoreCase = true) ||
            requestedMode != pending.mode ||
            !isCurrentSession(
                pending.request.generation,
                pending.request.address,
                HuaweiDeviceRoute.HUAWEI_FREECLIP2,
            )
        ) {
            Log.d(TAG, "Stale Smart Audio spatial result ignored")
            return
        }
        if (!intent.getBooleanExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_ACCEPTED, false)) {
            Log.d(TAG, "Smart Audio spatial bridge declined; using direct transaction")
            pendingSmartAudioSpatialWrite = null
            mainHandler.removeCallbacks(smartAudioSpatialTimeoutRunnable)
            dispatchDirectFreeClip2AudioWrite(pending.request)
            return
        }
        pending.accepted = true
        // Receiver acceptance only proves that the asynchronous official API was invoked. Keep
        // the timeout armed until the official state observer reports the requested mode. Once
        // accepted, timeout must not open a second RFCOMM connection and evict Smart Audio.
        Log.d(TAG, "Smart Audio spatial bridge accepted; awaiting confirmed mode=${pending.mode}")
    }

    private fun handleSmartAudioFreeClip2State(intent: Intent, senderPackage: String?) {
        if (!SmartAudioFreeClip2BridgePolicy.isTrustedResultSender(senderPackage)) {
            Log.w(TAG, "Rejected untrusted Smart Audio FreeClip 2 state")
            return
        }
        val address = SmartAudioFreeClip2BridgePolicy.normalizeAddress(
            intent.getStringExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_ADDRESS),
        ) ?: return
        val activeDevice = device ?: return
        if (!address.equals(activeDevice.address, ignoreCase = true)) return
        val mode = intent.takeIf {
            it.hasExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_OFFICIAL_MODE)
        }?.let {
            SmartAudioFreeClip2BridgePolicy.modeFromOfficial(
                it.getIntExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_OFFICIAL_MODE, -1),
            )
        }
        // Smart Audio's existing observer also reports the verified 7i mode values.
        // Do not run FreeClip 2 EQ/scene handling or treat a widget update as a write ACK.
        synchronized(sessionStateLock) {
            if (sessionRoute == HuaweiDeviceRoute.HUAWEI_FREEBUDS7I) {
                if (mode != null && address.equals(device?.address, ignoreCase = true) &&
                    SystemClock.elapsedRealtime() >= spatial7iPendingUntil
                ) {
                    spatial7iRevision++
                    sendHuaweiSpatialState(mode)
                }
                return
            }
            if (sessionRoute != HuaweiDeviceRoute.HUAWEI_FREECLIP2) return
        }
        val effect = intent.takeIf {
            it.hasExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_OFFICIAL_EFFECT)
        }?.let {
            SmartAudioFreeClip2BridgePolicy.soundEffectFromOfficial(
                it.getIntExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_OFFICIAL_EFFECT, -1),
            )
        }
        val equalizer = intent.takeIf {
            it.hasExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_EQ_SELECTED_ID)
        }?.let {
            val selectedId = it.getIntExtra(
                HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_EQ_SELECTED_ID,
                -1,
            )
            val gains = it.getIntArrayExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_EQ_GAINS)
                ?.toList()
                ?.takeIf { values ->
                    values.size == HuaweiEqualizerCodec.BAND_COUNT &&
                        values.all { value -> value in HuaweiEqualizerCodec.GAIN_RANGE }
                }
            val customPresets = it.readHuaweiEqualizerCustomPresets()
            selectedId.takeIf { value -> value in 0..0xFF }?.let { validId ->
                HuaweiEqualizerState(
                    supported = it.getBooleanExtra(
                        HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_EQ_SUPPORTED,
                        true,
                    ),
                    selectedId = validId,
                    builtInIds = emptyList(),
                    bandCount = gains?.size ?: HuaweiEqualizerCodec.BAND_COUNT,
                    selectedName = it.getStringExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_EQ_NAME),
                    selectedGains = gains,
                    customPresets = customPresets ?: if (
                        validId in 0x64..0x66 && gains != null
                    ) {
                        listOf(
                            HuaweiEqualizerPreset(
                                id = validId,
                                name = it.getStringExtra(
                                    HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_EQ_NAME,
                                ).orEmpty(),
                                gains = gains,
                            ),
                        )
                    } else {
                        emptyList()
                    },
                )
            }
        }
        val resolvedEffect = effect ?: equalizer?.selectedId?.let(
            SmartAudioFreeClip2BridgePolicy::soundEffectFromOfficial,
        )
        if (mode == null && resolvedEffect == null && equalizer == null) return

        var wasOurQuery = false
        pendingSmartAudioAudioQuery?.let { pending ->
            if (address.equals(pending.request.address, ignoreCase = true)) {
                wasOurQuery = true
                pendingSmartAudioAudioQuery = null
                mainHandler.removeCallbacks(smartAudioAudioQueryTimeoutRunnable)
            }
        }

        val pending = pendingSmartAudioSpatialWrite
        if (mode != null && pending != null) {
            if (mode == pending.mode) {
                pendingSmartAudioSpatialWrite = null
                mainHandler.removeCallbacks(smartAudioSpatialTimeoutRunnable)
                acceptFreeClip2WriteConfirmation(
                    pending.request,
                    FreeClip2AudioState(mode = mode),
                    source = "smart-audio-readback",
                )
            } else {
                Log.d(
                    TAG,
                    "Ignored stale Smart Audio spatial state=$mode while awaiting=${pending.mode}",
                )
            }
        }

        val rawExternalMode = mode.takeIf { pending == null }
        val ignoreExternalMode = rawExternalMode != null &&
            L2hcHvsController.shouldIgnoreSmartAudioSpatialMode(address, wasOurQuery, rawExternalMode)
        if (ignoreExternalMode) {
            Log.d(
                TAG,
                "Ignored Smart Audio spatial echo mode=$rawExternalMode wasOurQuery=$wasOurQuery device=$address",
            )
        }
        val externalMode = rawExternalMode.takeUnless { ignoreExternalMode }
        if (externalMode != null) {
            context?.let { ctx ->
                L2hcHvsController.syncFromSmartAudioState(ctx, activeDevice, sessionRoute, externalMode)
            }
        }
        val update = FreeClip2AudioState(
            mode = externalMode,
            effect = resolvedEffect,
            equalizer = equalizer,
        )
        if (update.mode == null && update.effect == null && update.equalizer == null) return
        val confirmed = synchronized(sessionStateLock) {
            freeClip2AudioStateTracker.acceptExternalConfirmation(update)
        } ?: return
        val effectiveConfirmed = if (
            L2hcHvsController.isHvsControlling(address) && externalMode == null
        ) {
            confirmed.copy(
                mode = L2hcHvsController.currentSpatialMode(),
                scene = L2hcHvsController.currentSpatialScene(),
            )
        } else {
            confirmed
        }
        mainHandler.removeCallbacks(freeClip2AudioConfirmationRunnable)
        sendFreeClip2AudioState(effectiveConfirmed)
        Log.i(
            TAG,
            "FreeClip 2 official state confirmed mode=$mode effect=$resolvedEffect " +
                "equalizer=${equalizer?.selectedId} device=$address",
        )
    }

    private fun handleSmartAudioFreeClip2QueryResult(intent: Intent, senderPackage: String?) {
        if (!SmartAudioFreeClip2BridgePolicy.isTrustedResultSender(senderPackage)) {
            Log.w(TAG, "Rejected untrusted Smart Audio state-query result")
            return
        }
        val pending = pendingSmartAudioAudioQuery ?: return
        val nonce = SmartAudioFreeClip2BridgePolicy.normalizeNonce(
            intent.getStringExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_NONCE),
        ) ?: return
        val address = SmartAudioFreeClip2BridgePolicy.normalizeAddress(
            intent.getStringExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_ADDRESS),
        ) ?: return
        if (
            nonce != pending.nonce ||
            !address.equals(pending.request.address, ignoreCase = true) ||
            !isCurrentSession(
                pending.request.generation,
                pending.request.address,
                HuaweiDeviceRoute.HUAWEI_FREECLIP2,
            )
        ) return
        if (intent.getBooleanExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_ACCEPTED, false)) {
            pending.accepted = true
            Log.d(TAG, "Smart Audio FreeClip 2 state query accepted")
        } else {
            pendingSmartAudioAudioQuery = null
            mainHandler.removeCallbacks(smartAudioAudioQueryTimeoutRunnable)
            dispatchDirectFreeClip2AudioStateQuery(pending.request)
        }
    }

    private fun dispatchDirectFreeClip2AudioWrite(request: FreeClip2AudioWriteRequest) {
        if (!isCurrentSession(
                request.generation,
                request.address,
                HuaweiDeviceRoute.HUAWEI_FREECLIP2,
            )
        ) return
        val onState: (FreeClip2AudioState?) -> Unit = { state ->
            state?.let { acceptFreeClip2WriteConfirmation(request, it, source = "rfcomm") }
        }
        val onComplete: (Boolean) -> Unit = completion@{ success ->
            if (!isCurrentSession(
                    request.generation,
                    request.address,
                    HuaweiDeviceRoute.HUAWEI_FREECLIP2,
                )
            ) return@completion
            val isLatestWrite = synchronized(sessionStateLock) {
                freeClip2AudioStateTracker.completeWrite(request.token, success)
            }
            if (!isLatestWrite) return@completion
            if (!success) {
                Log.w(
                    TAG,
                    "FreeClip 2 audio write failed kind=${request.kind} " +
                        "value=${request.value} device=${request.address}",
                )
                return@completion
            }
            val stillPending = synchronized(sessionStateLock) {
                freeClip2AudioStateTracker.isPending(request.token)
            }
            if (stillPending) {
                mainHandler.removeCallbacks(freeClip2AudioConfirmationRunnable)
                mainHandler.postDelayed(
                    freeClip2AudioConfirmationRunnable,
                    FREECLIP2_AUDIO_CONFIRM_DELAY_MS,
                )
            }
        }
        when (request.kind) {
            HuaweiPodsAction.FREECLIP2_AUDIO_KIND_SPATIAL_MODE ->
                HuaweiFreeClip2Controller.setSpatialAudioMode(
                    request.context,
                    request.device,
                    requireNotNull(request.update.mode),
                    onComplete,
                    onState,
                )
            HuaweiPodsAction.FREECLIP2_AUDIO_KIND_SPATIAL_SCENE ->
                HuaweiFreeClip2Controller.setSpatialScene(
                    request.context,
                    request.device,
                    requireNotNull(request.update.scene),
                    onComplete,
                    onState,
                )
            HuaweiPodsAction.FREECLIP2_AUDIO_KIND_SOUND_EFFECT ->
                HuaweiFreeClip2Controller.setSoundEffect(
                    request.context,
                    request.device,
                    requireNotNull(request.update.effect),
                    onComplete,
                    onState,
                )
        }
    }

    private fun acceptFreeClip2WriteConfirmation(
        request: FreeClip2AudioWriteRequest,
        update: FreeClip2AudioState,
        source: String,
    ) {
        if (!isCurrentSession(
                request.generation,
                request.address,
                HuaweiDeviceRoute.HUAWEI_FREECLIP2,
            )
        ) return
        val confirmed = synchronized(sessionStateLock) {
            freeClip2AudioStateTracker.acceptWriteConfirmation(request.token, update)
        } ?: return
        mainHandler.removeCallbacks(freeClip2AudioConfirmationRunnable)
        sendFreeClip2AudioState(confirmed)
        Log.i(TAG, "FreeClip 2 audio write confirmed source=$source update=$update")
    }

    private fun cancelPendingSmartAudioSpatialWrite() {
        pendingSmartAudioSpatialWrite = null
        mainHandler.removeCallbacks(smartAudioSpatialTimeoutRunnable)
    }

    private fun cancelPendingSmartAudioAudioQuery() {
        pendingSmartAudioAudioQuery = null
        mainHandler.removeCallbacks(smartAudioAudioQueryTimeoutRunnable)
    }

    fun setAncLevel(level: Int) {
        val currentDevice = device ?: run {
            Log.w(TAG, "Huawei ANC level skipped: device null level=$level")
            return
        }
        if (!sessionRoute.isSupported) {
            Log.w(TAG, "Huawei ANC level skipped: unsupported device=${currentDevice.address}")
            return
        }
        val currentContext = context ?: run {
            Log.w(TAG, "Huawei ANC level skipped: context null level=$level device=${currentDevice.address}")
            return
        }
        val activeMode = currentAnc.mode
        if (activeMode == NoiseControlMode.TRANSPARENCY && sessionRoute.supportsTransparency) {
            val validLevel = normalizeHuaweiAncSubMode(
                route = sessionRoute,
                mode = activeMode,
                requestedSubMode = level,
                previousState = currentAnc,
            ) ?: run {
                Log.w(TAG, "Huawei transparency submode skipped: invalid level=$level")
                return
            }
            currentTransparencySubMode = validLevel
            setAncMode(activeMode.broadcastStatus, validLevel)
            return
        }
        if (sessionRoute.supportsDiscreteAncLevels) {
            val validLevel = level.takeIf(sessionRoute::supportsAncSubMode) ?: run {
                Log.w(TAG, "Huawei ANC submode skipped: invalid level=$level")
                return
            }
            currentAncLevel = validLevel
            setAncMode(NoiseControlMode.NOISE_CANCELLATION.broadcastStatus, validLevel)
            return
        }
        if (!sessionRoute.supportsAncDirectionDial) {
            Log.w(TAG, "Huawei ANC level skipped: feature unavailable device=${currentDevice.address}")
            return
        }
        val safeLevel = level.coerceIn(0, 8)
        currentAncLevel = safeLevel
        if (lastDispatchedAncLevel == safeLevel) {
            Log.i(TAG, "Huawei ANC level duplicate skipped level=$safeLevel device=${currentDevice.address}")
            sendAncLevel(safeLevel)
            return
        }
        lastDispatchedAncLevel = safeLevel
        Log.i(TAG, "Huawei ANC level dispatch level=$safeLevel device=${currentDevice.address}")
        HuaweiL2capAncController.setAncLevel(
            currentContext,
            currentDevice,
            sessionRoute,
            safeLevel,
        )
        sendAncLevel(safeLevel)
    }

    fun sendLegacyDebugHex(hex: String) {
        val currentDevice = device ?: run {
            Log.w(TAG, "Huawei legacy debug skipped: device null")
            return
        }
        if (!sessionRoute.isSupported) {
            Log.w(TAG, "Huawei legacy debug skipped: unsupported device=${currentDevice.address}")
            return
        }
        val currentContext = context ?: run {
            Log.w(TAG, "Huawei legacy debug skipped: context null device=${currentDevice.address}")
            return
        }
        val packet = parseHex(hex) ?: run {
            Log.w(TAG, "Huawei legacy debug invalid HEX: $hex")
            return
        }
        Log.i(TAG, "Huawei legacy debug send bytes=${packet.size} device=${currentDevice.address}")
        HuaweiL2capAncController.sendRawPacket(
            currentContext,
            currentDevice,
            sessionRoute,
            packet,
            "debug",
        )
    }

    fun setGesture(intent: Intent) {
        val currentDevice = device ?: run {
            Log.w(TAG, "Huawei gesture skipped: device null")
            return
        }
        if (!sessionRoute.isSupported) {
            Log.w(TAG, "Huawei gesture skipped: unsupported device=${currentDevice.address}")
            return
        }
        if (!sessionRoute.supportsGestureConfiguration) {
            Log.w(TAG, "Huawei gesture skipped: unverified model device=${currentDevice.address}")
            return
        }
        val requestedAddress = intent.getStringExtra(HuaweiGestureController.EXTRA_ADDRESS)
        if (!requestedAddress.isNullOrBlank() && !requestedAddress.equals(currentDevice.address, ignoreCase = true)) {
            Log.w(
                TAG,
                "Huawei gesture skipped: target mismatch requested=$requestedAddress current=${currentDevice.address}",
            )
            return
        }
        val currentContext = context ?: run {
            Log.w(TAG, "Huawei gesture skipped: context null device=${currentDevice.address}")
            return
        }
        val side = HuaweiGestureSide.fromExtra(intent.getStringExtra(HuaweiGestureController.EXTRA_SIDE))
            ?: HuaweiGestureSide.fromProtocolValue(intent.getIntExtra(HuaweiGestureController.EXTRA_SIDE, -1))
            ?: run {
                Log.w(TAG, "Huawei gesture skipped: invalid side device=${currentDevice.address}")
                return
            }
        val kindExtra = intent.getStringExtra(HuaweiGestureController.EXTRA_GESTURE_KIND)
        val kind = if (kindExtra.isNullOrBlank()) {
            HuaweiGestureKind.DOUBLE_TAP
        } else {
            HuaweiGestureKind.fromExtra(kindExtra) ?: run {
                Log.w(TAG, "Huawei gesture skipped: invalid kind=$kindExtra device=${currentDevice.address}")
                return
            }
        }
        val onComplete: (Boolean) -> Unit = { success ->
            if (!success) {
                Log.w(
                    TAG,
                    "Huawei gesture write failed kind=${kind.extraValue} side=${side.extraValue} device=${currentDevice.address}",
                )
            }
            if (HuaweiGestureController.buildGestureStateQuery(sessionRoute) != null) {
                mainHandler.postDelayed(
                    { requestGestureState(currentDevice.address, force = true) },
                    GESTURE_CONFIRM_DELAY_MS,
                )
            }
        }
        if (kind == HuaweiGestureKind.SWIPE) {
            val action = HuaweiSwipeAction.fromExtra(
                intent.getStringExtra(HuaweiGestureController.EXTRA_GESTURE_ACTION),
            ) ?: HuaweiSwipeAction.fromProtocolValue(
                sessionRoute,
                intent.getIntExtra(HuaweiGestureController.EXTRA_GESTURE_ACTION, -1),
            ) ?: run {
                Log.w(TAG, "Huawei swipe skipped: invalid action device=${currentDevice.address}")
                return
            }
            if (!HuaweiGestureController.supportsSwipeAction(sessionRoute, action)) {
                Log.w(TAG, "Huawei swipe skipped: unsupported action=$action route=$sessionRoute")
                return
            }
            Log.i(
                TAG,
                "Huawei gesture dispatch kind=${kind.extraValue} side=${side.extraValue} action=${action.extraValue} device=${currentDevice.address}",
            )
            HuaweiGestureController.setSwipe(
                currentContext,
                currentDevice,
                sessionRoute,
                side,
                action,
                onComplete,
            )
            return
        }
        val action = HuaweiTapAction.fromExtra(intent.getStringExtra(HuaweiGestureController.EXTRA_GESTURE_ACTION))
            ?: HuaweiTapAction.fromProtocolValue(
                sessionRoute,
                kind,
                intent.getIntExtra(HuaweiGestureController.EXTRA_GESTURE_ACTION, -1),
            )
            ?: run {
                Log.w(TAG, "Huawei gesture skipped: invalid action device=${currentDevice.address}")
                return
            }
        if (!HuaweiGestureController.supportsTapAction(sessionRoute, kind, action)) {
            Log.w(TAG, "Huawei gesture skipped: unsupported kind=$kind action=$action route=$sessionRoute")
            return
        }
        Log.i(
            TAG,
            "Huawei gesture dispatch kind=${kind.extraValue} side=${side.extraValue} action=${action.extraValue} device=${currentDevice.address}",
        )
        HuaweiGestureController.setTap(
            currentContext,
            currentDevice,
            sessionRoute,
            kind,
            side,
            action,
            onComplete,
        )
    }

    private fun ensureSession(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
    ) {
        val previousDevice = this.device
        val deviceChanged = previousDevice != null &&
            !previousDevice.address.equals(device.address, ignoreCase = true)
        val routeChanged = sessionRoute.isSupported && sessionRoute != route
        val newSession = previousDevice == null || deviceChanged || routeChanged
        if (deviceChanged || routeChanged) {
            stopBackgroundBatteryRefresh()
            HuaweiL2capAncController.disconnect(previousDevice)
        }
        if (newSession) {
            bottomPopupSessionId = UUID.randomUUID().toString()
            stopWearAndLockPolling()
            currentDualDevices = emptyList()
            dualDeviceRequestInFlight = false
            audioRoutePolicyTracker.reset()
            wearPlayback.clear()
            currentWornCount = null
            wearDetectionEnabled = null
            live2B25Confirmed = false
            currentLockedToOtherDevice = false
            currentLockState = null
            FreeClipControlHost.reset()
            // elapsedRealtime can tie during rapid reconnect; keep the wire epoch strictly ordered.
            freeClipSessionEpoch = maxOf(SystemClock.elapsedRealtime(), freeClipSessionEpoch + 1L)
            freeBuds3SnapshotStore.clearIfIdentityChanged(context, device.address, route)
            currentBattery = null
            currentBatteryIsCached = false
            currentAnc = HuaweiAncState(NoiseControlMode.UNKNOWN)
            currentAncIsCached = false
            currentAncLevel = if (route.supportsDiscreteAncLevels) {
                route.defaultAncSubMode ?: 0
            } else {
                0
            }
            currentTransparencySubMode = defaultTransparencySubMode(route)
            lastDispatchedAncLevel = null
            currentSpatialMode = null
            spatial7iPendingUntil = 0L
            connectedBroadcastSent = false
            lastBatteryRequestAt = 0L
            lastAncRequestAt = 0L
            lastGestureStateRequestAt = 0L
            lastEqualizerStateRequestAt = 0L
            lastFreeClip2AudioStateRequestAt = 0L
            lastSpatialRequestAt = 0L
            lastDeviceInfoRequestAt = 0L
            batteryRequestInFlight = false
            ancRequestInFlight = false
            equalizerStateRequestInFlight = false
            deviceInfoRequestInFlight = false
            deviceIdentityPublishInFlight = false
            deviceIdentityPublished = false
            deviceInfoQueryUnavailableLogged = false
            currentDeviceInfoIdentity = null
            cancelAutoLowLatency()
            synchronized(sessionStateLock) { freeClip2AudioStateTracker.reset() }
            mainHandler.removeCallbacks(freeClip2AudioConfirmationRunnable)
            cancelPendingSmartAudioSpatialWrite()
            cancelPendingSmartAudioAudioQuery()
            currentInEar = null
            sessionGeneration++
            lowLatencyWritePolicy.resetSession()
            Log.i(
                TAG,
                "Huawei session switched from=${previousDevice?.address} to=${device.address} route=$route",
            )
        }
        this.context = context.applicationContext ?: context
        this.device = device
        sessionRoute = route
        registerReceiver()
        startBackgroundBatteryRefresh()
    }

    private fun restoreFreeBuds3StateAfterProcessRestart(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
    ): FreeBuds3RestoredState? {
        if (route != HuaweiDeviceRoute.HUAWEI_FREEBUDS3) return null
        val restored = freeBuds3SnapshotStore.restoreAfterProcessRestart(
            context = context,
            address = device.address,
            route = route,
            nowMs = System.currentTimeMillis(),
            ttlMs = FREEBUDS3_SNAPSHOT_TTL_MS,
            currentPid = Process.myPid(),
            currentBuild = BuildConfig.MODULE_BUILD_ID,
            currentBootCount = currentBootCount(context),
        ) ?: return null

        val battery = restored.battery?.takeIf { currentBattery == null }
        val moduleAnc = restored.moduleAnc?.takeIf { !currentAnc.mode.isKnown() }
        battery?.let {
            currentBattery = it
            currentBatteryIsCached = true
        }
        moduleAnc?.let {
            currentAnc = it
            currentAncIsCached = true
            rememberAncSubMode(it)
        }
        if (battery == null && moduleAnc == null) return null
        Log.i(
            TAG,
            "FreeBuds 3 cached state restored device=${device.address} " +
                "batteryAgeMs=${restored.batteryAgeMs} ancAgeMs=${restored.moduleAncAgeMs}",
        )
        return FreeBuds3RestoredState(
            battery = battery,
            batteryAgeMs = restored.batteryAgeMs.takeIf { battery != null },
            moduleAnc = moduleAnc,
            moduleAncAgeMs = restored.moduleAncAgeMs.takeIf { moduleAnc != null },
        )
    }

    private fun requestPrivateBattery() {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        if (!sessionRoute.supportsRfcommBattery) return
        if (batteryRequestInFlight) return
        val now = SystemClock.elapsedRealtime()
        val firstRequest = lastBatteryRequestAt == 0L
        if (!firstRequest && now - lastBatteryRequestAt < BATTERY_REFRESH_MIN_INTERVAL_MS) return
        lastBatteryRequestAt = now
        val requestedAddress = currentDevice.address
        val requestedRoute = sessionRoute
        val requestedGeneration = sessionGeneration
        batteryRequestInFlight = true
        HuaweiL2capAncController.requestBattery(
            context = currentContext,
            device = currentDevice,
            route = requestedRoute,
            initialRead = firstRequest && (currentBattery == null || currentBatteryIsCached),
            onBattery = { battery ->
                if (isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                    device?.let { activeDevice ->
                        val normalizedBattery = normalizeHuaweiPrivateBattery(requestedRoute, battery)
                        currentBattery = normalizedBattery
                        currentBatteryIsCached = false
                        sendConnectionState("connected")
                        sendConnected()
                        sendBattery(normalizedBattery)
                        MiuiStrongToastUtil.showPodsNotificationByMiuiBt(
                            currentContext,
                            normalizedBattery,
                            activeDevice,
                        )
                        maybeShowBottomPopup(currentContext, activeDevice)
                        Log.i(TAG, "Huawei RFCOMM battery updated device=$requestedAddress")
                    }
                }
            },
            onComplete = { success ->
                if (isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                    batteryRequestInFlight = false
                    if (!success) {
                        Log.w(TAG, "Huawei RFCOMM battery refresh failed device=$requestedAddress")
                    }
                }
            }
        )
    }

    /**
     * 非华为系统在 A2DP 建链时可能把耳机的低时延模式恢复为关闭。协议尚无可靠回读，
     * 因此仅在用户明确开启自动保持后，于物理连接稳定后重新发送一次已验证的开启命令。
     */
    private fun scheduleAutoLowLatency() {
        if (lowLatencyWritePolicy.autoToken() == null) return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        if (!LowLatencyPrefs.isAutoApplyEnabled(currentDevice.address, requestedRoute)) {
            cancelAutoLowLatency()
            return
        }
        if (lowLatencyAppliedGeneration == sessionGeneration) return
        val existing = lowLatencyAutoApplyRequest
        if (existing != null && existing.generation == sessionGeneration) return
        lowLatencyAutoApplyRequest = LowLatencyAutoApplyRequest(
            generation = sessionGeneration,
            address = currentDevice.address,
            route = requestedRoute,
            attempt = 1,
        )
        mainHandler.removeCallbacks(lowLatencyAutoApplyRunnable)
        mainHandler.postDelayed(lowLatencyAutoApplyRunnable, LOW_LATENCY_AUTO_APPLY_DELAY_MS)
        Log.i(
            TAG,
            "Huawei low-latency auto-apply scheduled route=$requestedRoute device=${currentDevice.address}",
        )
    }

    private fun applyAutoLowLatency() {
        val request = lowLatencyAutoApplyRequest ?: return
        val token = lowLatencyWritePolicy.autoToken() ?: return
        val currentContext = context ?: return cancelAutoLowLatency()
        val currentDevice = device ?: return cancelAutoLowLatency()
        if (!matchesLowLatencyAutoApplyRequest(request)) return cancelAutoLowLatency()
        if (!LowLatencyPrefs.isAutoApplyEnabled(request.address, request.route)) {
            cancelAutoLowLatency()
            return
        }
        val onComplete: (Boolean) -> Unit = completion@{ success ->
            if (lowLatencyAutoApplyRequest != request ||
                !matchesLowLatencyAutoApplyRequest(request)
            ) {
                return@completion
            }
            if (success) {
                lowLatencyAppliedGeneration = request.generation
                lowLatencyAutoApplyRequest = null
                Log.i(
                    TAG,
                    "Huawei low-latency auto-apply sent route=${request.route} " +
                        "attempt=${request.attempt} device=${request.address}",
                )
                return@completion
            }
            if (request.attempt >= LOW_LATENCY_AUTO_APPLY_MAX_ATTEMPTS ||
                !LowLatencyPrefs.isAutoApplyEnabled(request.address, request.route)
            ) {
                lowLatencyAutoApplyRequest = null
                Log.w(
                    TAG,
                    "Huawei low-latency auto-apply failed route=${request.route} " +
                        "attempt=${request.attempt} device=${request.address}",
                )
                return@completion
            }
            lowLatencyAutoApplyRequest = request.copy(attempt = request.attempt + 1)
            mainHandler.postDelayed(
                lowLatencyAutoApplyRunnable,
                LOW_LATENCY_AUTO_APPLY_RETRY_DELAY_MS,
            )
        }
        HuaweiLowLatencyController.sendInHost(
            context = currentContext,
            device = currentDevice,
            route = request.route,
            enabled = true,
            shouldWrite = { lowLatencyWritePolicy.canAutoWrite(token) },
            onComplete = onComplete,
        )
    }

    private fun matchesLowLatencyAutoApplyRequest(request: LowLatencyAutoApplyRequest): Boolean =
        matchesLowLatencyAutoApplySession(
            request = request,
            activeGeneration = sessionGeneration,
            activeAddress = device?.address,
            activeRoute = sessionRoute,
        )

    private fun cancelAutoLowLatency() {
        mainHandler.removeCallbacks(lowLatencyAutoApplyRunnable)
        lowLatencyAutoApplyRequest = null
        lowLatencyAppliedGeneration = null
    }

    private fun setLowLatency(intent: Intent) {
        if (!intent.hasExtra(HuaweiPodsAction.EXTRA_HUAWEI_LOW_LATENCY_ENABLED)) return
        setLowLatency(intent.getBooleanExtra(
            HuaweiPodsAction.EXTRA_HUAWEI_LOW_LATENCY_ENABLED,
            false,
        ))
    }

    private fun setLowLatency(requestedEnabled: Boolean, complete: (Boolean) -> Unit = {}) {
        val currentContext = context
        val currentDevice = device
        val requestedRoute = sessionRoute
        if (currentContext == null || currentDevice == null || !requestedRoute.supportsLowLatencyControl) {
            complete(false)
            return
        }
        val token = lowLatencyWritePolicy.beginManual()
        cancelAutoLowLatency()
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        val previousDesired = LowLatencyPrefs.desiredForHook(
            requestedAddress,
            requestedRoute,
        ) ?: false
        HuaweiLowLatencyController.sendInHost(
            context = currentContext,
            device = currentDevice,
            route = requestedRoute,
            enabled = requestedEnabled,
            shouldWrite = { lowLatencyWritePolicy.isCurrent(token) },
        ) { success ->
            if (!lowLatencyWritePolicy.finishManual(token) ||
                !isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)
            ) {
                complete(false)
                return@sendInHost
            }
            val effectiveEnabled = if (success) {
                LowLatencyPrefs.setDesiredFromHook(
                    requestedAddress,
                    requestedRoute,
                    requestedEnabled,
                )
                if (requestedEnabled) {
                    lowLatencyAppliedGeneration = requestedGeneration
                } else {
                    cancelAutoLowLatency()
                }
                requestedEnabled
            } else {
                previousDesired
            }
            sendLowLatencyState(effectiveEnabled, writeSuccess = success)
            complete(success)
            Log.i(
                TAG,
                "Huawei low-latency write route=$requestedRoute enabled=$requestedEnabled " +
                    "success=$success device=$requestedAddress",
            )
        }
    }

    private fun setFreeClip2LowLatencyVerified(
        requestedEnabled: Boolean,
        requestCurrent: () -> Boolean,
        complete: (FreeClip2LowLatencyResult) -> Unit,
    ) {
        synchronized(sessionStateLock) {
            val currentContext = context
            val currentDevice = device
            val requestedRoute = sessionRoute
            if (currentContext == null || currentDevice == null ||
                requestedRoute != HuaweiDeviceRoute.HUAWEI_FREECLIP2 || !requestCurrent()
            ) {
                complete(FreeClip2LowLatencyResult(null, false))
                return
            }
            val requestedAddress = currentDevice.address
            val requestedGeneration = sessionGeneration
            val previousDesired = LowLatencyPrefs.desiredForHook(requestedAddress, requestedRoute) ?: false
            val token = lowLatencyWritePolicy.beginManual()
            cancelAutoLowLatency()
            val stillCurrent = {
                synchronized(sessionStateLock) {
                    lowLatencyWritePolicy.isCurrent(token) && requestCurrent() &&
                        isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)
                }
            }
            FreeClip2LowLatencyTransaction.run(
                enabled = requestedEnabled,
                stillCurrent = stillCurrent,
                write = { shouldWrite, written ->
                    HuaweiLowLatencyController.sendInHost(
                        context = currentContext,
                        device = currentDevice,
                        route = requestedRoute,
                        enabled = requestedEnabled,
                        shouldWrite = shouldWrite,
                        onComplete = written,
                    )
                },
                read = { onState ->
                    HuaweiFreeClip2Controller.requestLowLatencyState(currentContext, currentDevice, onState)
                },
                commit = {
                    synchronized(sessionStateLock) {
                        // 核实和提交之间也可能发生换会话、新操作或客户端超时。
                        if (!stillCurrent()) {
                            false
                        } else {
                            LowLatencyPrefs.setDesiredFromHook(requestedAddress, requestedRoute, requestedEnabled)
                            if (requestedEnabled) {
                                lowLatencyAppliedGeneration = requestedGeneration
                            } else {
                                cancelAutoLowLatency()
                            }
                            true
                        }
                    }
                },
                complete = { result ->
                    synchronized(sessionStateLock) {
                        val current = stillCurrent()
                        val finished = lowLatencyWritePolicy.finishManual(token)
                        val effective = if (current && finished) result else FreeClip2LowLatencyResult(null, false)
                        if (current && finished) {
                            // 失败不能通过状态广播把未确认的新策略带回 App。
                            sendLowLatencyState(
                                if (effective.success) requestedEnabled else previousDesired,
                                writeSuccess = effective.success,
                            )
                        }
                        complete(effective)
                    }
                },
            )
        }
    }

    private fun requestOfficialImageIdentity(force: Boolean = false) {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        if (HuaweiAncPackets.deviceInfoQuery(requestedRoute) == null) {
            if (!deviceInfoQueryUnavailableLogged) {
                deviceInfoQueryUnavailableLogged = true
                Log.i(
                    TAG,
                    "Official image identity unavailable from device; " +
                        "catalog selection required route=$requestedRoute",
                )
            }
            return
        }
        if (
            deviceIdentityPublished ||
            deviceInfoRequestInFlight ||
            deviceIdentityPublishInFlight
        ) {
            return
        }
        currentDeviceInfoIdentity?.let {
            publishCachedOfficialImageIdentity(
                currentContext = currentContext,
                currentDevice = currentDevice,
                requestedRoute = requestedRoute,
                identity = it,
            )
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastDeviceInfoRequestAt < DEVICE_INFO_REFRESH_MIN_INTERVAL_MS) return
        lastDeviceInfoRequestAt = now
        deviceInfoRequestInFlight = true
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        HuaweiL2capAncController.requestDeviceInfoIdentity(
            context = currentContext,
            device = currentDevice,
            route = requestedRoute,
        ) result@{ identity ->
            if (!isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                return@result
            }
            deviceInfoRequestInFlight = false
            if (identity == null) {
                Log.i(TAG, "Huawei DeviceInfo identity unavailable device=$requestedAddress")
                return@result
            }
            if (!HuaweiDeviceInfoRoutePolicy.isCompatible(requestedRoute, identity.modelId)) {
                Log.w(
                    TAG,
                    "Huawei DeviceInfo identity conflicts with route " +
                        "model=${identity.modelId} route=$requestedRoute",
                )
                return@result
            }
            currentDeviceInfoIdentity = identity
            publishCachedOfficialImageIdentity(
                currentContext = currentContext,
                currentDevice = currentDevice,
                requestedRoute = requestedRoute,
                identity = identity,
            )
        }
    }

    private fun publishCachedOfficialImageIdentity(
        currentContext: Context,
        currentDevice: BluetoothDevice,
        requestedRoute: HuaweiDeviceRoute,
        identity: HuaweiDeviceInfoIdentity,
    ) {
        val request = HuaweiDeviceInfoPublishRequest(
            generation = sessionGeneration,
            address = currentDevice.address,
            route = requestedRoute,
            identity = identity,
        )
        if (!matchesCurrentDeviceInfoPublishRequest(request)) return
        deviceIdentityPublishInFlight = true
        OfficialImageIdentityBridge.publishAsync(
            context = currentContext,
            address = request.address,
            route = requestedRoute,
            identity = identity,
            callbackHandler = mainHandler,
        ) result@{ accepted ->
            if (!matchesCurrentDeviceInfoPublishRequest(request)) return@result
            deviceIdentityPublishInFlight = false
            deviceIdentityPublished = accepted
            if (accepted) {
                Log.i(
                    TAG,
                    "Huawei official image identity published " +
                        "model=${identity.modelId}/${identity.subModelId} device=${request.address}",
                )
            } else {
                Log.d(
                    TAG,
                    "Huawei official image identity pending module provider " +
                        "model=${identity.modelId}/${identity.subModelId}",
                )
            }
        }
    }

    private fun matchesCurrentDeviceInfoPublishRequest(
        request: HuaweiDeviceInfoPublishRequest,
    ): Boolean = matchesHuaweiDeviceInfoPublishSession(
        request = request,
        activeGeneration = sessionGeneration,
        activeAddress = device?.address,
        activeRoute = sessionRoute,
        activeIdentity = currentDeviceInfoIdentity,
    )

    private fun startBackgroundBatteryRefresh() {
        if (!sessionRoute.supportsBackgroundBatteryRefresh || backgroundBatteryRefreshActive) return
        backgroundBatteryRefreshActive = true
        mainHandler.removeCallbacks(backgroundBatteryRefreshRunnable)
        mainHandler.postDelayed(
            backgroundBatteryRefreshRunnable,
            backgroundBatteryRefreshIntervalMs,
        )
        Log.i(TAG, "Huawei background battery refresh started interval=$backgroundBatteryRefreshIntervalMs")
    }

    private fun stopBackgroundBatteryRefresh() {
        backgroundBatteryRefreshActive = false
        batteryRequestInFlight = false
        mainHandler.removeCallbacks(backgroundBatteryRefreshRunnable)
    }

    private fun maybeShowBottomPopup(
        context: Context,
        device: BluetoothDevice,
    ) {
        val generation: Long
        val address: String
        val route: HuaweiDeviceRoute
        val sessionId: String
        synchronized(sessionStateLock) {
            if (!this.device?.address.equals(device.address, ignoreCase = true)) return
            generation = sessionGeneration
            address = device.address
            route = sessionRoute
            sessionId = bottomPopupSessionId
            if (!bottomPopupAutoShowPolicy.claim(generation, ConfigManager.bottomPopupEnabled())) return
        }
        runCatching {
            val validator = BottomPopupSessions.createHostValidator(context) {
                synchronized(sessionStateLock) {
                    isCurrentSession(generation, address, route) &&
                        bottomPopupSessionId == sessionId &&
                        bottomPopupAutoShowPolicy.isAllowed(generation) &&
                        ConfigManager.bottomPopupEnabled()
                }
            }
            val token = BottomPopupSessions.requestLaunchToken(
                context = context,
                sessionId = sessionId,
                address = address,
                deviceName = device.notificationDisplayName(),
                route = route,
                validator = validator,
            ) ?: return
            val intent = Intent().apply {
                // 模块运行在 Bluetooth UID；凭据由模块 Provider 验证真实调用 UID 后签发。
                setClassName(BuildConfig.APPLICATION_ID, BottomPopupActivity::class.java.name)
                putExtra(BottomPopupSessions.EXTRA_LAUNCH_TOKEN, token)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onSuccess {
            Log.i(TAG, "Huawei bottom popup requested device=${device.address}")
        }.onFailure {
            Log.e(TAG, "Bottom popup launch failed safely device=${device.address}", it)
        }
    }

    private fun requestAncState(
        force: Boolean = false,
        fallbackState: HuaweiAncState? = null,
    ): Boolean {
        val currentContext = context ?: return false
        val currentDevice = device ?: return false
        val requestedRoute = sessionRoute
        if (HuaweiAncPackets.currentStateQuery(requestedRoute) == null) return false
        if (ancRequestInFlight) {
            if (fallbackState != null) pendingAncFallbackState = fallbackState
            return true
        }
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastAncRequestAt < ANC_REFRESH_MIN_INTERVAL_MS) return false
        lastAncRequestAt = now
        ancRequestInFlight = true
        pendingAncFallbackState = fallbackState
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        HuaweiL2capAncController.requestAncState(
            currentContext,
            currentDevice,
            requestedRoute,
        ) { state ->
            if (!isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) return@requestAncState
            ancRequestInFlight = false
            val effectiveFallback = pendingAncFallbackState ?: fallbackState
            pendingAncFallbackState = null
            if (state == null) {
                Log.w(TAG, "Huawei ANC state query returned no verified state device=$requestedAddress")
                effectiveFallback?.let {
                    currentAnc = it
                    currentAncIsCached = false
                    rememberAncSubMode(it)
                    sendAnc(it)
                    if (it.mode == NoiseControlMode.NOISE_CANCELLATION) {
                        sendAncLevel(currentAncLevel)
                    }
                }
                return@requestAncState
            }
            currentAnc = state
            currentAncIsCached = false
            rememberAncSubMode(state)
            sendAnc(state)
            if (state.mode == NoiseControlMode.NOISE_CANCELLATION) {
                sendAncLevel(currentAncLevel)
            }
            Log.i(TAG, "Huawei ANC state confirmed state=$state device=$requestedAddress")
        }
        return true
    }

    private fun requestGestureState(
        requestedAddress: String? = null,
        force: Boolean = false,
    ) {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        if (HuaweiGestureController.buildGestureStateQuery(requestedRoute) == null) return
        if (!requestedAddress.isNullOrBlank() &&
            !requestedAddress.equals(currentDevice.address, ignoreCase = true)
        ) {
            Log.w(
                TAG,
                "Huawei gesture state skipped: target mismatch requested=$requestedAddress current=${currentDevice.address}",
            )
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastGestureStateRequestAt < GESTURE_REFRESH_MIN_INTERVAL_MS) return
        lastGestureStateRequestAt = now
        val activeAddress = currentDevice.address
        val activeGeneration = sessionGeneration
        HuaweiGestureController.requestGestureState(
            context = currentContext,
            device = currentDevice,
            route = requestedRoute,
        ) { state ->
            if (!isCurrentSession(activeGeneration, activeAddress, requestedRoute)) {
                return@requestGestureState
            }
            sendGestureState(state)
            Log.i(
                TAG,
                "Huawei gesture state confirmed device=$activeAddress double=${state.doubleTap} triple=${state.tripleTap} swipe=${state.swipe}",
            )
        }
    }

    /**
     * “我的设备”等外部入口的佩戴检测开关。会话已确认机型，直接使用抓包验证过的 2B10 写入与
     * 2B11 回读；写入后以回读结果为准再广播，避免界面显示假成功。
     */
    private fun setWearDetection(intent: Intent) {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        val packet = if (intent.hasExtra(HuaweiPodsAction.EXTRA_HUAWEI_WEAR_DETECTION_ENABLED)) {
            HuaweiWearDetectionController.setPacket(
                requestedRoute,
                intent.getBooleanExtra(HuaweiPodsAction.EXTRA_HUAWEI_WEAR_DETECTION_ENABLED, false),
            )
        } else {
            null
        }
        if (packet == null) {
            Log.w(TAG, "Huawei wear-detection command ignored route=$requestedRoute")
            return
        }
        val requestedEnabled = intent.getBooleanExtra(
            HuaweiPodsAction.EXTRA_HUAWEI_WEAR_DETECTION_ENABLED,
            false,
        )
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        HuaweiL2capAncController.sendRawPacketOnce(
            context = currentContext,
            device = currentDevice,
            route = requestedRoute,
            packet = packet,
            description = "wear-detection enabled=$requestedEnabled route=$requestedRoute",
        ) { success ->
            if (!isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                return@sendRawPacketOnce
            }
            if (!success) {
                Log.w(TAG, "Huawei wear-detection write failed device=$requestedAddress")
                requestWearDetectionState(writeExpected = requestedEnabled)
                return@sendRawPacketOnce
            }
            mainHandler.postDelayed({
                if (isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                    requestWearDetectionState(writeExpected = requestedEnabled)
                }
            }, WEAR_DETECTION_CONFIRM_DELAY_MS)
        }
    }

    private fun requestWearDetectionState(writeExpected: Boolean? = null) {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        val packet = HuaweiWearDetectionController.stateQueryPacket(requestedRoute) ?: return
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        HuaweiL2capAncController.requestRawPacketOnce(
            context = currentContext,
            device = currentDevice,
            route = requestedRoute,
            packet = packet,
            description = "wear-detection-state route=$requestedRoute",
            responseComplete = { HuaweiWearDetectionController.parseState(it) != null },
        ) { response ->
            if (!isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                return@requestRawPacketOnce
            }
            val enabled = HuaweiWearDetectionController.parseState(response) ?: run {
                Log.w(TAG, "Huawei wear-detection state unavailable device=$requestedAddress")
                return@requestRawPacketOnce
            }
            wearDetectionEnabled = enabled
            updateWearAndLockPolling()
            applyColorOsAudioRoutePolicy()
            sendWearDetectionState(enabled, writeSuccess = writeExpected?.let { it == enabled })
            Log.i(TAG, "Huawei wear-detection state confirmed enabled=$enabled device=$requestedAddress")
        }
    }

    private fun shouldKeepWearPollAlive(): Boolean {
        val currentContext = context ?: return false
        if (wearPlayback.waiting()) return true
        val interactive = runCatching {
            currentContext.getSystemService(PowerManager::class.java)?.isInteractive == true
        }.getOrDefault(false)
        if (interactive) return true
        val audioActive = runCatching {
            val audio = currentContext.getSystemService(AudioManager::class.java)
            audio?.isMusicActive == true ||
                (audio?.mode ?: AudioManager.MODE_NORMAL) != AudioManager.MODE_NORMAL
        }.getOrDefault(false)
        return audioActive
    }

    private fun updateWearAndLockPolling() {
        val currentRoute = sessionRoute
        val needsWearPoll = live2B25Confirmed && wearDetectionEnabled == true
        val needsLockPoll = HuaweiDualDeviceController.supportsConnectionLock(currentRoute)
        val shouldPoll = isColorOs && device != null && (needsWearPoll || needsLockPoll) && shouldKeepWearPollAlive()
        if (!shouldPoll) {
            stopWearAndLockPolling()
            return
        }
        if (wearPollActive) return
        wearPollActive = true
        wearPollTickCount = 0
        mainHandler.removeCallbacks(wearAndLockPollRunnable)
        mainHandler.postDelayed(wearAndLockPollRunnable, WEAR_AND_LOCK_POLL_INTERVAL_MS)
    }

    private fun stopWearAndLockPolling() {
        wearPollActive = false
        wearPollInFlight = false
        lockPollInFlight = false
        mainHandler.removeCallbacks(wearAndLockPollRunnable)
    }

    private fun requestLiveInEarStatus() {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        if (!HuaweiWearDetectionController.supports(requestedRoute) || wearPollInFlight) return
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        wearPollInFlight = true
        HuaweiL2capAncController.requestInEarStatus(
            context = currentContext,
            device = currentDevice,
            route = requestedRoute,
            onStatus = { status ->
                if (!isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                    return@requestInEarStatus
                }
                if (status != null) {
                    updateInEarStatus(status)
                }
            },
            onComplete = {
                if (isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                    wearPollInFlight = false
                }
            },
        )
    }

    private fun requestConnectionLockState() {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        if (!HuaweiDualDeviceController.supportsConnectionLock(requestedRoute) || lockPollInFlight) return
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        lockPollInFlight = true
        HuaweiL2capAncController.requestConnectionLockState(
            context = currentContext,
            device = currentDevice,
            route = requestedRoute,
            onState = { lockState ->
                if (!isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                    return@requestConnectionLockState
                }
                if (lockState != null) {
                    updateConnectionLockState(lockState, broadcastAlways = false)
                }
            },
            onComplete = {
                if (isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                    lockPollInFlight = false
                }
            },
        )
    }

    private fun requestDualDeviceSnapshot(force: Boolean = false) {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        if (!HuaweiDualDeviceController.supportsConnectionLock(requestedRoute)) return
        if (dualDeviceRequestInFlight && !force) return
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        dualDeviceRequestInFlight = true
        HuaweiL2capAncController.requestDualDeviceSnapshot(
            context = currentContext,
            device = currentDevice,
            route = requestedRoute,
            onResult = { devices, lockState ->
                if (!isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                    return@requestDualDeviceSnapshot
                }
                if (devices.isNotEmpty()) {
                    currentDualDevices = devices
                }
                if (lockState != null) {
                    updateConnectionLockState(lockState, broadcastAlways = true)
                } else {
                    sendDualDeviceState(writeSuccess = null, lockConfirmed = false)
                }
            },
            onComplete = {
                if (isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                    dualDeviceRequestInFlight = false
                }
            },
        )
    }

    private fun setDualDeviceConnectionLock(targetId: String, lock: Boolean) {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        if (!HuaweiDualDeviceController.supportsConnectionLock(requestedRoute)) return
        val normalizedTarget = HuaweiDualDeviceController.normalizeMac(targetId) ?: run {
            sendDualDeviceState(writeSuccess = false, lockConfirmed = false)
            return
        }
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        var callbackHandled = false
        HuaweiL2capAncController.setConnectionLock(
            context = currentContext,
            device = currentDevice,
            route = requestedRoute,
            deviceId = normalizedTarget,
            lock = lock,
            stillCurrent = { isCurrentSession(requestedGeneration, requestedAddress, requestedRoute) },
            onState = { lockState ->
                if (!isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                    return@setConnectionLock
                }
                callbackHandled = true
                if (lockState == null) {
                    Log.w(TAG, "Connection lock readback unavailable target=$normalizedTarget lock=$lock")
                    sendDualDeviceState(writeSuccess = false, lockConfirmed = false)
                    return@setConnectionLock
                }
                val confirmed = HuaweiDualDeviceController.confirmsLock(normalizedTarget, lock, lockState)
                updateConnectionLockState(lockState, broadcastAlways = false)
                sendDualDeviceState(writeSuccess = confirmed, lockConfirmed = true)
                Log.i(
                    TAG,
                    "Connection lock updated target=$normalizedTarget requested=$lock confirmed=$confirmed state=$lockState",
                )
            },
            onComplete = { success ->
                if (!success && !callbackHandled && isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                    sendDualDeviceState(writeSuccess = false, lockConfirmed = false)
                }
            },
        )
    }

    private fun updateConnectionLockState(
        lockState: HuaweiConnectionLockState,
        broadcastAlways: Boolean,
    ) {
        val currentContext = context ?: return
        val localMac = ColorOsBluetoothWearGateHook.resolveLocalBluetoothAddress(currentContext)
        val localName = runCatching {
            currentContext.getSystemService(BluetoothManager::class.java)?.adapter?.name
        }.getOrNull()
        val lockedToOther = HuaweiDualDeviceController.isLockedToOtherDevice(
            lockState = lockState,
            localBluetoothAddress = localMac,
            devices = currentDualDevices,
            localDeviceName = localName,
        )
        val changed = currentLockState != lockState || currentLockedToOtherDevice != lockedToOther
        currentLockState = lockState
        currentLockedToOtherDevice = lockedToOther
        if (changed) {
            Log.i(
                TAG,
                "Connection lock state changed locked=${lockState.locked} deviceId=${lockState.deviceId} lockedToOther=$lockedToOther",
            )
            applyColorOsAudioRoutePolicy()
        }
        if (changed || broadcastAlways) {
            sendDualDeviceState(writeSuccess = null, lockConfirmed = true)
        }
    }

    private fun sendDualDeviceState(writeSuccess: Boolean?, lockConfirmed: Boolean) {
        val currentContext = context ?: return
        val localMac = ColorOsBluetoothWearGateHook.resolveLocalBluetoothAddress(currentContext)
        val localName = runCatching {
            currentContext.getSystemService(BluetoothManager::class.java)?.adapter?.name
        }.getOrNull()
        val annotated = HuaweiDualDeviceController.annotateDevices(
            devices = currentDualDevices,
            lockState = currentLockState,
            localBluetoothAddress = localMac,
            localDeviceName = localName,
        )
        val ids = ArrayList(annotated.map { it.deviceId })
        val names = ArrayList(annotated.map { it.name })
        val connected = BooleanArray(annotated.size) { annotated[it].connected }
        val isLocal = BooleanArray(annotated.size) { annotated[it].isLocalDevice }
        val lockedId = currentLockState?.takeIf { it.locked }?.deviceId
        sendAppBroadcast(HuaweiPodsAction.ACTION_HUAWEI_DUAL_DEVICE_CHANGED) {
            putStringArrayListExtra(HuaweiPodsAction.EXTRA_DUAL_DEVICE_IDS, ids)
            putStringArrayListExtra(HuaweiPodsAction.EXTRA_DUAL_DEVICE_NAMES, names)
            putExtra(HuaweiPodsAction.EXTRA_DUAL_DEVICE_CONNECTED, connected)
            putExtra(HuaweiPodsAction.EXTRA_DUAL_DEVICE_IS_LOCAL, isLocal)
            lockedId?.let { putExtra(HuaweiPodsAction.EXTRA_DUAL_DEVICE_LOCKED_ID, it) }
            putExtra(HuaweiPodsAction.EXTRA_DUAL_DEVICE_LOCK_CONFIRMED, lockConfirmed)
            writeSuccess?.let {
                putExtra(HuaweiPodsAction.EXTRA_DUAL_DEVICE_WRITE_SUCCESS, it)
            }
        }
    }

    private fun applyColorOsAudioRoutePolicy() {
        if (!isColorOs) return
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val action = WearRemoveMediaAction.fromPrefValue(ConfigManager.wearRemoveMediaAction())
        val isPlaying = MediaControl.isMusicActive(currentContext)
        val transition = audioRoutePolicyTracker.evaluate(
            input = AudioRouteGateInput(
                wearDetectionEnabled = wearDetectionEnabled == true,
                wornCount = currentWornCount,
                lockedToOtherDevice = currentLockedToOtherDevice,
                wearRemoveAction = action,
            ),
            isMusicActive = isPlaying,
        )
        if (wearDetectionEnabled != true || currentLockedToOtherDevice ||
            action != WearRemoveMediaAction.PAUSE_MEDIA || !wearPlayback.waiting()
        ) wearPlayback.clear()
        // Capture the player while this device is still the active A2DP output.
        if (transition.mediaCommand == WearMediaCommand.PAUSE) {
            wearPlayback.pause(currentContext, currentDevice.address)
        }
        if (transition.decisionChanged) {
            when (transition.decision) {
                AudioRouteDecision.ROUTE_TO_PHONE_SEAMLESS ->
                    ColorOsBluetoothWearGateHook.suppressAudioRoute(
                        currentContext,
                        currentDevice,
                        suppressNoisyIntent = true,
                    )
                AudioRouteDecision.ROUTE_TO_PHONE_AND_PAUSE ->
                    ColorOsBluetoothWearGateHook.suppressAudioRoute(
                        currentContext,
                        currentDevice,
                        suppressNoisyIntent = false,
                    )
                AudioRouteDecision.ROUTE_TO_EARBUDS ->
                    ColorOsBluetoothWearGateHook.restoreAudioRoute(
                        currentContext,
                        currentDevice,
                    )
            }
        }
        val requestedGeneration = sessionGeneration
        val requestedAddress = currentDevice.address
        val requestedRoute = sessionRoute
        if (transition.mediaCommand == WearMediaCommand.RESUME) {
            val resume = wearPlayback.resumeAction(currentContext, requestedAddress) ?: return
            mainHandler.postDelayed({
                if (isCurrentSession(requestedGeneration, requestedAddress, requestedRoute) &&
                    (currentWornCount ?: 0) > 0 && wearDetectionEnabled == true && !currentLockedToOtherDevice &&
                    WearRemoveMediaAction.fromPrefValue(ConfigManager.wearRemoveMediaAction()) == WearRemoveMediaAction.PAUSE_MEDIA
                ) resume.run()
            }, if (transition.decisionChanged) WEAR_RESUME_PLAY_DELAY_MS else 0L)
        }
    }

    private fun sendWearDetectionState(enabled: Boolean, writeSuccess: Boolean? = null) {
        val fillState: Intent.() -> Unit = {
            putExtra(HuaweiPodsAction.EXTRA_HUAWEI_WEAR_DETECTION_ENABLED, enabled)
            writeSuccess?.let {
                putExtra(HuaweiPodsAction.EXTRA_HUAWEI_WEAR_DETECTION_WRITE_SUCCESS, it)
            }
        }
        sendAppBroadcast(HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_CHANGED, fillState)
        sendExternalBroadcast(HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_CHANGED, fillState)
    }

    private fun setHuaweiEqualizerPreset(intent: Intent) {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        if (requestedRoute != HuaweiDeviceRoute.HUAWEI_FREEBUDS6I) return
        val presetId = intent.getIntExtra(
            HuaweiPodsAction.EXTRA_HUAWEI_EQUALIZER_SELECTED_ID,
            -1,
        )
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        fun applyPreset(packet: ByteArray) {
            HuaweiL2capAncController.sendRawPacket(
                currentContext,
                currentDevice,
                requestedRoute,
                packet,
                "equalizer preset=$presetId",
                keepSocket = true,
                shouldWrite = { isCurrentSession(requestedGeneration, requestedAddress, requestedRoute) },
            ) { success ->
                mainHandler.postDelayed({
                    if (isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                        requestHuaweiEqualizerState(force = true)
                    }
                }, if (success) EQUALIZER_CONFIRM_DELAY_MS else 0L)
            }
        }
        if (presetId !in 0x64..0x66) {
            HuaweiEqualizerCodec.buildBuiltInPresetPacket(requestedRoute, presetId)?.let(::applyPreset)
            return
        }
        HuaweiL2capAncController.requestRawPacketOnce(
            currentContext,
            currentDevice,
            requestedRoute,
            HuaweiEqualizerCodec.stateQueryPacket(),
            description = "6i saved equalizer read",
            responseWindowMs = 1_500L,
            responseComplete = { HuaweiEqualizerCodec.parseState(it) != null },
            keepSocket = true,
        ) { response ->
            if (!isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) return@requestRawPacketOnce
            val state = HuaweiEqualizerCodec.parseState(response) ?: return@requestRawPacketOnce
            val packet = HuaweiEqualizerCodec.saved6iPresetPacket(state, presetId)
            if (packet == null || state.selectedId == presetId) sendHuaweiEqualizerState(state)
            else applyPreset(packet)
        }
    }

    private fun requestHuaweiEqualizerState(force: Boolean = false) {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        if (requestedRoute != HuaweiDeviceRoute.HUAWEI_FREEBUDS6I &&
            requestedRoute != HuaweiDeviceRoute.HUAWEI_FREECLIP
        ) return
        if (equalizerStateRequestInFlight) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastEqualizerStateRequestAt < EQUALIZER_REFRESH_MIN_INTERVAL_MS) return
        lastEqualizerStateRequestAt = now
        equalizerStateRequestInFlight = true
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        HuaweiL2capAncController.requestRawPacketOnce(
            context = currentContext,
            device = currentDevice,
            route = requestedRoute,
            packet = HuaweiEqualizerCodec.stateQueryPacket(),
            description = "equalizer-state-query route=$requestedRoute",
            responseWindowMs = 1_500L,
            keepSocket = true,
            responseComplete = { HuaweiEqualizerCodec.parseState(it) != null },
            onComplete = { success ->
                if (!success && isCurrentSession(
                        requestedGeneration,
                        requestedAddress,
                        requestedRoute,
                    )
                ) {
                    equalizerStateRequestInFlight = false
                }
            },
        ) { state ->
            val parsedState = HuaweiEqualizerCodec.parseState(state)
            if (!isCurrentSession(requestedGeneration, requestedAddress, requestedRoute)) {
                return@requestRawPacketOnce
            }
            equalizerStateRequestInFlight = false
            if (parsedState == null || !parsedState.supported) {
                Log.w(TAG, "Huawei equalizer state query returned no verified state device=$requestedAddress")
                return@requestRawPacketOnce
            }
            sendHuaweiEqualizerState(parsedState)
            Log.i(
                TAG,
                "Huawei equalizer state confirmed id=${parsedState.selectedId} device=$requestedAddress",
            )
        }
    }

    private fun restoreCurrentNotification(presentationOnly: Boolean = false) {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val battery = currentBattery ?: return
        MiuiStrongToastUtil.showPodsNotificationByMiuiBt(
            currentContext,
            battery,
            currentDevice,
            presentationOnly = presentationOnly,
        )
    }

    /** 等待 API 102 的小米蓝牙新代接收器完成注册，再用缓存电量替换旧通知。 */
    private fun scheduleCachedNotificationRestore() {
        val currentDevice = device ?: return
        val generation = sessionGeneration
        val address = currentDevice.address
        val route = sessionRoute
        CACHED_NOTIFICATION_RESTORE_DELAYS_MS.forEach { delayMs ->
            mainHandler.postDelayed({
                if (!isCurrentSession(generation, address, route)) return@postDelayed
                restoreCurrentNotification()
                Log.i(TAG, "Cached notification restored device=$address delayMs=$delayMs")
            }, delayMs)
        }
    }

    private fun requestFreeClip2AudioState(
        force: Boolean = false,
        pendingOnly: Boolean = false,
    ) {
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val requestedRoute = sessionRoute
        if (requestedRoute != HuaweiDeviceRoute.HUAWEI_FREECLIP2) return
        val now = SystemClock.elapsedRealtime()
        val stableSnapshot = synchronized(sessionStateLock) {
            freeClip2AudioStateTracker.stableRefreshSnapshot()
        }
        if (!pendingOnly) {
            val snapshot = if (L2hcHvsController.isHvsControlling(currentDevice.address)) {
                (stableSnapshot ?: FreeClip2AudioState()).copy(
                    mode = L2hcHvsController.currentSpatialMode(),
                    scene = L2hcHvsController.currentSpatialScene(),
                )
            } else {
                stableSnapshot
            }
            snapshot?.let(::sendFreeClip2AudioState)
        }
        if (!force && now - lastFreeClip2AudioStateRequestAt < FREECLIP2_AUDIO_REFRESH_MIN_INTERVAL_MS) {
            return
        }
        lastFreeClip2AudioStateRequestAt = now
        val requestedAddress = currentDevice.address
        val requestedGeneration = sessionGeneration
        val pendingUpdate = synchronized(sessionStateLock) {
            freeClip2AudioStateTracker.pendingUpdate()
        }
        if (pendingOnly && pendingUpdate == null) return
        val queryToken = synchronized(sessionStateLock) { freeClip2AudioStateTracker.beginQuery() }
        val request = FreeClip2AudioQueryRequest(
            context = currentContext,
            device = currentDevice,
            generation = requestedGeneration,
            address = requestedAddress,
            pendingOnly = pendingOnly,
            pendingUpdate = pendingUpdate,
            queryToken = queryToken,
        )
        dispatchSmartAudioFreeClip2AudioQuery(request)
    }

    private fun dispatchSmartAudioFreeClip2AudioQuery(request: FreeClip2AudioQueryRequest) {
        cancelPendingSmartAudioAudioQuery()
        val pending = PendingSmartAudioAudioQuery(
            nonce = UUID.randomUUID().toString(),
            request = request,
        )
        pendingSmartAudioAudioQuery = pending
        val dispatched = runCatching {
            request.context.sendIdentitySharingBroadcast(
                Intent(HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_QUERY).apply {
                    putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_NONCE, pending.nonce)
                    putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_ADDRESS, request.address)
                    setPackage(SmartAudioFreeClip2BridgePolicy.SMART_AUDIO_PACKAGE)
                    addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                },
            )
        }.onFailure { Log.w(TAG, "Unable to dispatch Smart Audio state query", it) }.isSuccess
        if (!dispatched) {
            pendingSmartAudioAudioQuery = null
            dispatchDirectFreeClip2AudioStateQuery(request)
            return
        }
        mainHandler.postDelayed(
            smartAudioAudioQueryTimeoutRunnable,
            FREECLIP2_SMART_AUDIO_BRIDGE_TIMEOUT_MS,
        )
    }

    private fun dispatchDirectFreeClip2AudioStateQuery(request: FreeClip2AudioQueryRequest) {
        if (!isCurrentSession(
                request.generation,
                request.address,
                HuaweiDeviceRoute.HUAWEI_FREECLIP2,
            )
        ) return
        val acceptState: (FreeClip2AudioState?) -> Unit = accept@{ update ->
            if (!isCurrentSession(
                    request.generation,
                    request.address,
                    HuaweiDeviceRoute.HUAWEI_FREECLIP2,
                )
            ) {
                return@accept
            }
            if (update == null) {
                val fallback = request.pendingUpdate
                    ?.takeIf { request.pendingOnly }
                    ?.let { pendingUpdate ->
                        synchronized(sessionStateLock) {
                            freeClip2AudioStateTracker.acceptUnavailableQueryFallback(
                                request.queryToken,
                                pendingUpdate,
                            )
                        }
                    }
                if (fallback != null) {
                    sendFreeClip2AudioState(fallback)
                    Log.i(
                        TAG,
                        "FreeClip 2 audio state accepted after successful write; " +
                            "firmware returned no readable confirmation device=${request.address}",
                    )
                } else {
                    Log.w(
                        TAG,
                        "FreeClip 2 audio state query returned no verified state " +
                            "device=${request.address}",
                    )
                }
                return@accept
            }
            val confirmed = synchronized(sessionStateLock) {
                freeClip2AudioStateTracker.acceptQuery(request.queryToken, update)
            } ?: run {
                Log.d(TAG, "FreeClip 2 stale audio query response ignored update=$update device=${request.address}")
                return@accept
            }
            val effectiveConfirmed = if (L2hcHvsController.isHvsControlling(request.address)) {
                confirmed.copy(
                    mode = L2hcHvsController.currentSpatialMode(),
                    scene = L2hcHvsController.currentSpatialScene(),
                )
            } else {
                confirmed
            }
            sendFreeClip2AudioState(effectiveConfirmed)
            Log.i(TAG, "FreeClip 2 audio state confirmed update=$update device=${request.address}")
        }
        if (!request.pendingOnly || request.pendingUpdate?.mode != null || request.pendingUpdate?.scene != null) {
            HuaweiFreeClip2Controller.requestSpatialAudioState(
                request.context,
                request.device,
                acceptState,
            )
        }
        if (!request.pendingOnly || request.pendingUpdate?.effect != null) {
            HuaweiFreeClip2Controller.requestSoundEffectState(
                request.context,
                request.device,
                acceptState,
            )
        }
    }

    private fun scheduleAncConfirmation(
        generation: Long,
        address: String,
        route: HuaweiDeviceRoute,
        fallbackState: HuaweiAncState?,
    ) {
        mainHandler.postDelayed({
            if (!isCurrentSession(generation, address, route)) return@postDelayed
            requestAncState(force = true, fallbackState = fallbackState)
        }, ANC_CONFIRM_DELAY_MS)
    }

    private fun isCurrentSession(
        generation: Long,
        address: String,
        route: HuaweiDeviceRoute,
    ): Boolean {
        val activeDevice = device ?: return false
        return sessionGeneration == generation &&
            sessionRoute == route &&
            activeDevice.address.equals(address, ignoreCase = true)
    }

    private fun registerReceiver() {
        val ctx = context ?: return
        if (receiverRegistered) return
        ctx.registerReceiver(receiver, IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ALIAS_CHANGED)
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_UI_INIT)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_REFRESH_STATUS)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_ANC_SELECT)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_CYCLE_ANC)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_ANC_LEVEL_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_ANC_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_LOW_LATENCY_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_DUAL_DEVICE_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_DUAL_DEVICE_LOCK_SET)
            if (BuildConfig.DEBUG) {
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_LEGACY_DEBUG_SEND)
            }
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_GESTURE_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_GESTURE_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_FREECLIP2_AUDIO_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_FREECLIP2_AUDIO_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_EQUALIZER_PRESET_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_EQUALIZER_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_FREECLIP_CONTROL_REQUEST)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SHARED_CONTROL_REQUEST)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_RESULT)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_QUERY_RESULT)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_STATE)
        }, Context.RECEIVER_EXPORTED)
        receiverRegistered = true
        if (isColorOs && !screenStateReceiverRegistered) {
            runCatching {
                ctx.registerReceiver(
                    screenStateReceiver,
                    IntentFilter().apply {
                        addAction(Intent.ACTION_SCREEN_ON)
                        addAction(Intent.ACTION_SCREEN_OFF)
                    },
                    Context.RECEIVER_NOT_EXPORTED,
                )
            }.onSuccess { screenStateReceiverRegistered = true }
                .onFailure { Log.w(TAG, "Screen-state refresh receiver unavailable", it) }
        }
    }

    private fun sendConnected(force: Boolean = false) {
        if (connectedBroadcastSent && !force) return
        val currentDevice = device ?: return
        val deviceName = currentDevice.name ?: currentDevice.alias ?: ""
        sendAppBroadcast(HuaweiPodsAction.ACTION_PODS_CONNECTED) {
            putExtra("address", currentDevice.address)
            putExtra("device_name", deviceName)
        }
        val codec = context?.let { currentA2dpCodec(it, currentDevice) }
        sendExternalBroadcast(HuaweiPodsAction.ACTION_PODS_CONNECTED) {
            putExtra("device_name", deviceName)
            codec?.let { putExtra(HuaweiPodsAction.EXTRA_ACTIVE_CODEC, it) }
        }
        connectedBroadcastSent = true
    }

    private fun sendConnectionState(state: String) {
        val currentDevice = device ?: return
        val deviceName = currentDevice.name ?: currentDevice.alias ?: ""
        sendAppBroadcast(HuaweiPodsAction.ACTION_PODS_CONNECTION_STATE_CHANGED) {
            putExtra("address", currentDevice.address)
            putExtra("device_name", deviceName)
            putExtra("state", state)
        }
    }

    private fun sendBattery(
        battery: BatteryParams,
        cached: Boolean = currentBatteryIsCached,
    ) {
        if (!cached) {
            val currentContext = context
            val currentDevice = device
            if (currentContext != null && currentDevice != null) {
                ColorOsSystemBatteryBridge.publish(currentContext, currentDevice, battery, currentInEar)
            }
        }
        val knownAncMode = currentAnc.mode.takeIf { it.isKnown() }
        val inEar = currentInEar
        sendAppBroadcast(HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED) {
            putExtra("status", battery)
            putBatteryExtras(battery)
            knownAncMode?.let { putExtra("anc_status", it.broadcastStatus) }
            inEar?.let { putExtra("in_ear", it) }
            if (cached) putExtra(EXTRA_STATE_CACHED, true)
        }
        sendExternalBroadcast(HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED) {
            putExtra("status", battery)
            putBatteryExtras(battery)
            inEar?.let { putExtra("in_ear", it) }
            if (cached) putExtra(EXTRA_STATE_CACHED, true)
        }
    }

    internal fun wearStatusObserver(address: String, route: HuaweiDeviceRoute): ((HuaweiInEarStatus) -> Unit)? {
        val generation = sessionGeneration
        if (!isCurrentSession(generation, address, route)) return null
        return { status ->
            if (isCurrentSession(generation, address, route)) updateInEarStatus(status)
        }
    }

    internal fun connectionLockObserver(address: String, route: HuaweiDeviceRoute): ((HuaweiConnectionLockState) -> Unit)? {
        if (!HuaweiDualDeviceController.supportsConnectionLock(route)) return null
        val generation = sessionGeneration
        if (!isCurrentSession(generation, address, route)) return null
        return { lockState ->
            if (isCurrentSession(generation, address, route)) {
                updateConnectionLockState(lockState, broadcastAlways = false)
            }
        }
    }

    internal fun wearObserver(address: String, route: HuaweiDeviceRoute): ((Boolean) -> Unit)? {
        val generation = sessionGeneration
        if (!isCurrentSession(generation, address, route)) return null
        return { worn ->
            if (isCurrentSession(generation, address, route)) {
                updateInEarStatus(
                    HuaweiInEarStatus(
                        wornCount = if (worn) 2 else 0,
                        fromLive2B25 = false,
                    ),
                )
            }
        }
    }

    private fun updateInEarStatus(status: HuaweiInEarStatus) {
        if (status.fromLive2B25) {
            val newlyConfirmed = !live2B25Confirmed
            live2B25Confirmed = true
            if (newlyConfirmed) updateWearAndLockPolling()
        } else if (live2B25Confirmed) {
            // Once live 2B25 is supported/confirmed, ignore coarse legacy 2B03 reports.
            return
        }
        val countChanged = currentWornCount != status.wornCount
        currentWornCount = status.wornCount
        val inEarChanged = currentInEar != status.inEar
        currentInEar = status.inEar
        if (countChanged || inEarChanged) {
            Log.i(
                TAG,
                "Huawei in-ear state updated wornCount=${status.wornCount} inEar=${status.inEar} " +
                    "live2B25=${status.fromLive2B25} device=${device?.address}",
            )
            L2hcHvsController.onWearCountChanged(device?.address, status.wornCount)
            applyColorOsAudioRoutePolicy()
        }
        if (!inEarChanged) return
        val currentContext = context ?: return
        val currentDevice = device ?: return
        val battery = currentBattery?.takeUnless { currentBatteryIsCached } ?: return
        ColorOsSystemBatteryBridge.publish(currentContext, currentDevice, battery, status.inEar)
        sendExternalBroadcast(HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED) {
            putExtra("status", battery)
            putBatteryExtras(battery)
            putExtra("in_ear", status.inEar)
        }
    }

    private fun sendAnc(
        state: HuaweiAncState,
        cached: Boolean = currentAncIsCached,
    ) {
        sendAppBroadcast(HuaweiPodsAction.ACTION_PODS_ANC_CHANGED) {
            putExtra("status", state.mode.broadcastStatus)
            state.subMode?.let { putExtra("submode", it) }
            if (cached) putExtra(EXTRA_STATE_CACHED, true)
        }
        sendExternalBroadcast(HuaweiPodsAction.ACTION_PODS_ANC_CHANGED) {
            putExtra("status", state.mode.broadcastStatus)
            state.subMode?.let { putExtra("submode", it) }
            if (cached) putExtra(EXTRA_STATE_CACHED, true)
        }
    }

    private fun sendAncLevel(level: Int) {
        sendAppBroadcast(HuaweiPodsAction.ACTION_HUAWEI_ANC_LEVEL_CHANGED) {
            putExtra("level", level)
        }
        sendExternalBroadcast(HuaweiPodsAction.ACTION_HUAWEI_ANC_LEVEL_CHANGED) {
            putExtra("level", level)
        }
    }

    private fun rememberAncSubMode(state: HuaweiAncState) {
        when (state.mode) {
            NoiseControlMode.NOISE_CANCELLATION -> {
                if (sessionRoute.supportsDiscreteAncLevels) {
                    state.subMode?.takeIf(sessionRoute::supportsAncSubMode)?.let {
                        currentAncLevel = it
                    }
                }
            }
            NoiseControlMode.TRANSPARENCY -> {
                normalizeHuaweiAncSubMode(
                    route = sessionRoute,
                    mode = state.mode,
                    requestedSubMode = state.subMode,
                    previousState = state,
                )?.let { currentTransparencySubMode = it }
            }
            else -> Unit
        }
    }

    private fun defaultTransparencySubMode(route: HuaweiDeviceRoute): Int =
        route.defaultTransparencySubMode ?: 0xFF

    private fun sendGestureState(state: HuaweiGestureState) {
        val fillState: Intent.() -> Unit = {
            state.doubleTap?.let { tap ->
                putExtra("left_action", tap.left.extraValue)
                putExtra("right_action", tap.right.extraValue)
                putExtra(HuaweiGestureController.EXTRA_DOUBLE_LEFT_ACTION, tap.left.extraValue)
                putExtra(HuaweiGestureController.EXTRA_DOUBLE_RIGHT_ACTION, tap.right.extraValue)
            }
            state.tripleTap?.let { tap ->
                putExtra(HuaweiGestureController.EXTRA_TRIPLE_LEFT_ACTION, tap.left.extraValue)
                putExtra(HuaweiGestureController.EXTRA_TRIPLE_RIGHT_ACTION, tap.right.extraValue)
            }
            state.swipe?.let { swipe ->
                putExtra(HuaweiGestureController.EXTRA_SWIPE_LEFT_ACTION, swipe.left.extraValue)
                putExtra(HuaweiGestureController.EXTRA_SWIPE_RIGHT_ACTION, swipe.right.extraValue)
            }
            state.longPress?.let { longPress ->
                putExtra(HuaweiGestureController.EXTRA_LONG_PRESS_LEFT_ACTION, longPress.left.extraValue)
                putExtra(HuaweiGestureController.EXTRA_LONG_PRESS_RIGHT_ACTION, longPress.right.extraValue)
            }
        }
        sendAppBroadcast(HuaweiPodsAction.ACTION_HUAWEI_GESTURE_CHANGED, fillState)
        sendExternalBroadcast(HuaweiPodsAction.ACTION_HUAWEI_GESTURE_CHANGED, fillState)
    }

    private fun sendFreeClip2AudioState(state: FreeClip2AudioState) {
        val fillState: Intent.() -> Unit = {
            putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_AUDIO_CONFIRMED, true)
            state.mode?.let {
                putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_SPATIAL_MODE, it.extraValue)
            }
            state.scene?.let {
                putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_SPATIAL_SCENE, it.extraValue)
            }
            state.effect?.let {
                putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_SOUND_EFFECT, it.extraValue)
            }
            state.equalizer?.let {
                putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_EQ_SUPPORTED, it.supported)
                putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_EQ_SELECTED_ID, it.selectedId)
                putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_EQ_NAME, it.selectedName)
                it.selectedGains?.let { gains ->
                    putExtra(HuaweiPodsAction.EXTRA_FREECLIP2_BRIDGE_EQ_GAINS, gains.toIntArray())
                }
                putHuaweiEqualizerCustomPresets(it.customPresets)
            }
        }
        sendAppBroadcast(HuaweiPodsAction.ACTION_FREECLIP2_AUDIO_CHANGED, fillState)
        sendExternalBroadcast(HuaweiPodsAction.ACTION_FREECLIP2_AUDIO_CHANGED, fillState)
        state.mode?.let(::sendHuaweiSpatialState)
    }

    private fun sendHuaweiEqualizerState(state: HuaweiEqualizerState) {
        val fillState: Intent.() -> Unit = {
            putExtra(HuaweiPodsAction.EXTRA_HUAWEI_EQUALIZER_CONFIRMED, true)
            putExtra(HuaweiPodsAction.EXTRA_HUAWEI_EQUALIZER_SELECTED_ID, state.selectedId)
            putHuaweiEqualizerCustomPresets(state.customPresets)
        }
        sendAppBroadcast(HuaweiPodsAction.ACTION_HUAWEI_EQUALIZER_CHANGED, fillState)
        sendExternalBroadcast(HuaweiPodsAction.ACTION_HUAWEI_EQUALIZER_CHANGED, fillState)
    }

    private fun sendLowLatencyState(
        enabled: Boolean,
        writeSuccess: Boolean? = null,
    ) {
        val fillState: Intent.() -> Unit = {
            putExtra(HuaweiPodsAction.EXTRA_HUAWEI_LOW_LATENCY_ENABLED, enabled)
            writeSuccess?.let {
                putExtra(HuaweiPodsAction.EXTRA_HUAWEI_LOW_LATENCY_WRITE_SUCCESS, it)
            }
        }
        sendAppBroadcast(HuaweiPodsAction.ACTION_HUAWEI_LOW_LATENCY_CHANGED, fillState)
        sendExternalBroadcast(HuaweiPodsAction.ACTION_HUAWEI_LOW_LATENCY_CHANGED, fillState)
    }

    private fun sendAppBroadcast(action: String, fill: Intent.() -> Unit = {}) {
        val ctx = context ?: return
        val currentDevice = device
        Intent(action).apply {
            putExtra("vendor", "huawei")
            // 仅用于关联会话，不是启动凭据；发送方仍必须通过广播信任策略认证。
            putExtra(BottomPopupSessions.EXTRA_SESSION_ID, bottomPopupSessionId)
            putExtra(HuaweiPodsAction.EXTRA_EVENT_ELAPSED_REALTIME, SystemClock.elapsedRealtime())
            encodeHuaweiDeviceRouteForBroadcast(sessionRoute)?.let {
                putExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE, it)
            }
            currentDevice?.let {
                putExtra("address", it.address)
                putExtra("device_name", it.name ?: it.alias ?: "")
                putExtra(HuaweiPodsAction.EXTRA_DEVICE_DISPLAY_NAME, it.notificationDisplayName())
            }
            fill()
            setPackage(BuildConfig.APPLICATION_ID)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            ctx.sendHeadsetAppBroadcast(this)
        }
    }

    private fun sendExternalBroadcast(action: String, fill: Intent.() -> Unit = {}) {
        val ctx = context ?: return
        val currentDevice = device
        val canonicalAction = HuaweiPodsAction.canonical(action)
        val targets = buildList {
            add("com.heytap.mydevices")
            add("com.oplus.wirelesssettings")
            // 两个进程都独立持有电量仓库；只向它们投递受限状态，不扩展控制广播权限。
            if (canonicalAction in setOf(
                    HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED,
                    HuaweiPodsAction.ACTION_PODS_DISCONNECTED,
                )
            ) {
                add("com.android.settings")
            }
            if (canonicalAction in setOf(
                    HuaweiPodsAction.ACTION_PODS_CONNECTED,
                    HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED,
                    HuaweiPodsAction.ACTION_PODS_DISCONNECTED,
                    HuaweiPodsAction.ACTION_PODS_ANC_CHANGED,
                    HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_CHANGED,
                )
            ) {
                add("com.android.systemui")
            }
        }
        targets.forEach { targetPackage ->
            Intent(action).apply {
                putExtra("vendor", "huawei")
                putExtra(HuaweiPodsAction.EXTRA_EVENT_ELAPSED_REALTIME, SystemClock.elapsedRealtime())
                encodeHuaweiDeviceRouteForBroadcast(sessionRoute)?.let {
                    putExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE, it)
                }
                currentDevice?.let {
                    putExtra("address", it.address)
                    putExtra("device_name", it.name ?: it.alias ?: "")
                    putExtra(HuaweiPodsAction.EXTRA_DEVICE_DISPLAY_NAME, it.notificationDisplayName())
                }
                fill()
                setPackage(targetPackage)
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                ctx.sendIdentitySharingBroadcast(this)
            }
        }
    }

    private fun Intent.putBatteryExtras(status: BatteryParams) {
        putExtra("left_battery", status.left?.battery ?: 0)
        putExtra("left_charging", status.left?.isCharging ?: false)
        putExtra("left_connected", status.left?.isConnected ?: false)
        putExtra("right_battery", status.right?.battery ?: 0)
        putExtra("right_charging", status.right?.isCharging ?: false)
        putExtra("right_connected", status.right?.isConnected ?: false)
        putExtra("case_battery", status.case?.battery ?: 0)
        putExtra("case_charging", status.case?.isCharging ?: false)
        putExtra("case_connected", status.case?.isConnected ?: false)
    }

    private fun parseHex(hex: String): ByteArray? {
        val normalized = hex.filterNot { it.isWhitespace() || it == ':' || it == '-' }
        if (normalized.isEmpty() || normalized.length % 2 != 0) return null
        if (!normalized.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return normalized.chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()
    }
}

private const val HOT_RELOAD_POD_FIELD_COUNT = 5
private const val HOT_RELOAD_BATTERY_FIELD_COUNT = HOT_RELOAD_POD_FIELD_COUNT * 3

internal fun encodeHotReloadBattery(battery: BatteryParams): IntArray = IntArray(
    HOT_RELOAD_BATTERY_FIELD_COUNT,
).also { encoded ->
    fun write(offset: Int, pod: PodParams?) {
        encoded[offset] = if (pod == null) 0 else 1
        if (pod == null) return
        encoded[offset + 1] = pod.battery
        encoded[offset + 2] = if (pod.isCharging) 1 else 0
        encoded[offset + 3] = if (pod.isConnected) 1 else 0
        encoded[offset + 4] = pod.rawStatus
    }
    write(0, battery.left)
    write(HOT_RELOAD_POD_FIELD_COUNT, battery.right)
    write(HOT_RELOAD_POD_FIELD_COUNT * 2, battery.case)
}

internal fun decodeHotReloadBattery(encoded: IntArray): BatteryParams? {
    if (encoded.size != HOT_RELOAD_BATTERY_FIELD_COUNT) return null
    fun read(offset: Int): PodParams? {
        if (encoded[offset] == 0) return null
        return PodParams(
            battery = encoded[offset + 1],
            isCharging = encoded[offset + 2] != 0,
            isConnected = encoded[offset + 3] != 0,
            rawStatus = encoded[offset + 4],
        )
    }
    return BatteryParams(
        left = read(0),
        right = read(HOT_RELOAD_POD_FIELD_COUNT),
        case = read(HOT_RELOAD_POD_FIELD_COUNT * 2),
    )
}

private data class FreeClip2AudioWriteRequest(
    val context: Context,
    val device: BluetoothDevice,
    val generation: Long,
    val address: String,
    val kind: String,
    val value: String,
    val update: FreeClip2AudioState,
    val token: FreeClip2AudioStateTracker.WriteToken,
)

private data class PendingSmartAudioSpatialWrite(
    val nonce: String,
    val mode: FreeClip2SpatialAudioMode,
    val request: FreeClip2AudioWriteRequest,
    var accepted: Boolean = false,
)

private data class FreeClip2AudioQueryRequest(
    val context: Context,
    val device: BluetoothDevice,
    val generation: Long,
    val address: String,
    val pendingOnly: Boolean,
    val pendingUpdate: FreeClip2AudioState?,
    val queryToken: FreeClip2AudioStateTracker.QueryToken,
)

private data class PendingSmartAudioAudioQuery(
    val nonce: String,
    val request: FreeClip2AudioQueryRequest,
    var accepted: Boolean = false,
)

internal fun shouldFallbackAfterSmartAudioBridgeTimeout(accepted: Boolean): Boolean = !accepted

internal data class LowLatencyAutoApplyRequest(
    val generation: Long,
    val address: String,
    val route: HuaweiDeviceRoute,
    val attempt: Int,
)

internal fun matchesLowLatencyAutoApplySession(
    request: LowLatencyAutoApplyRequest,
    activeGeneration: Long,
    activeAddress: String?,
    activeRoute: HuaweiDeviceRoute,
): Boolean =
    request.generation == activeGeneration &&
        request.route == activeRoute &&
        activeAddress?.equals(request.address, ignoreCase = true) == true

internal fun matchesHuaweiSessionTarget(
    activeAddress: String,
    activeRoute: HuaweiDeviceRoute,
    requestedAddress: String?,
    requestedRoute: HuaweiDeviceRoute?,
    requireAddress: Boolean,
): Boolean {
    val normalizedAddress = requestedAddress?.takeIf(String::isNotBlank)
    if (requireAddress && normalizedAddress == null) return false
    if (normalizedAddress != null && !normalizedAddress.equals(activeAddress, ignoreCase = true)) {
        return false
    }
    return requestedRoute != null && requestedRoute == activeRoute
}

internal fun matchesFreeClip2AudioSessionTarget(
    activeAddress: String,
    activeRoute: HuaweiDeviceRoute,
    requestedAddress: String?,
    requestedRoute: HuaweiDeviceRoute?,
): Boolean =
    activeRoute == HuaweiDeviceRoute.HUAWEI_FREECLIP2 &&
        requestedRoute == HuaweiDeviceRoute.HUAWEI_FREECLIP2 &&
        matchesHuaweiSessionTarget(
            activeAddress = activeAddress,
            activeRoute = activeRoute,
            requestedAddress = requestedAddress,
            requestedRoute = requestedRoute,
            requireAddress = true,
        )

internal fun normalizeHuaweiPrivateBattery(
    route: HuaweiDeviceRoute,
    battery: BatteryParams,
): BatteryParams = if (route.usesReportedEarbudAvailability) {
    battery
} else {
    battery.normalizedEarbudAvailability()
}

internal fun nextHuaweiAncMode(
    route: HuaweiDeviceRoute,
    currentMode: NoiseControlMode,
): NoiseControlMode = if (route.supportsTransparency) {
    when (currentMode) {
        NoiseControlMode.UNKNOWN,
        NoiseControlMode.OFF -> NoiseControlMode.NOISE_CANCELLATION
        NoiseControlMode.NOISE_CANCELLATION -> NoiseControlMode.TRANSPARENCY
        NoiseControlMode.TRANSPARENCY -> NoiseControlMode.OFF
    }
} else if (currentMode == NoiseControlMode.NOISE_CANCELLATION) {
    NoiseControlMode.OFF
} else {
    NoiseControlMode.NOISE_CANCELLATION
}

internal fun normalizeHuaweiAncSubMode(
    route: HuaweiDeviceRoute,
    mode: NoiseControlMode,
    requestedSubMode: Int?,
    previousState: HuaweiAncState,
): Int? {
    if (mode == NoiseControlMode.NOISE_CANCELLATION && route.supportsDiscreteAncLevels) {
        return requestedSubMode
            ?.takeIf(route::supportsAncSubMode)
            ?: previousState.subMode
                ?.takeIf { previousState.mode == mode && route.supportsAncSubMode(it) }
            ?: route.defaultAncSubMode
    }
    if (mode != NoiseControlMode.TRANSPARENCY || !route.supportsTransparency) return null
    val accepted = route.transparencySubModes
    if (accepted.isEmpty()) return null
    return requestedSubMode
        ?.takeIf(accepted::contains)
        ?: previousState.subMode?.takeIf { previousState.mode == mode && it in accepted }
        ?: route.defaultTransparencySubMode
}

/**
 * Modern FreeBuds use FF when entering ANC/transparency and concrete values only while changing
 * a submode inside the already active mode. The Pro 3 and 6i captures both use 01FF/02FF for main
 * mode transitions; using 010x/020x directly after OFF changes no mode and produces no prompt.
 */
internal fun huaweiAncCommandSubMode(
    route: HuaweiDeviceRoute,
    targetMode: NoiseControlMode,
    normalizedSubMode: Int?,
    previousState: HuaweiAncState,
): Int? = when {
    route == HuaweiDeviceRoute.HUAWEI_FREEBUDS3 -> normalizedSubMode
    targetMode == NoiseControlMode.OFF -> null
    targetMode != previousState.mode -> 0xFF
    else -> normalizedSubMode
}
