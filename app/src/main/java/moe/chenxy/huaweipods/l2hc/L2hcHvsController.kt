package moe.chenxy.huaweipods.l2hc

import android.annotation.SuppressLint
import android.app.BroadcastOptions
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.hook.Log
import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.FreeClip2SpatialScene
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.HuaweiL2capAncController
import moe.chenxy.huaweipods.pods.isSupported
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction

/**
 * 蓝牙进程内的 HVS 1.5 高清空间音频协调器（B1 外置资产架构）。
 *
 * 复用 HuaweiPods 现有的 `HuaweiL2capAncController` 串行 RFCOMM 通道与 `2B 25` 佩戴状态，
 * 不另开第二个 SPP socket，也不依赖 Huawei Smart Audio / DexKit。
 */
@SuppressLint("MissingPermission")
object L2hcHvsController {
    private const val TAG = "HuaweiPods-HVS"
    private const val PREFS_NAME = "huaweipods_l2hc_hvs"
    private const val PREF_ENABLED = "hvs_enabled"
    private const val PREF_MODE = "hvs_mode"
    private const val PREF_USER_ROOM = "hvs_user_room"
    private const val PREF_TARGET_ADDR = "hvs_target_addr"

    private const val PLAYBACK_POLL_MS = 200L
    private const val AUDIBLE_ACTIVE_MS = 500
    private const val AUDIBLE_STOP_MS = 1000
    private const val HIECHO_SCENE_DEFAULT = 0
    private const val HIECHO_SCENE_SPATIAL = 17
    private const val HIECHO_CONNECT_DELAY_MS = 1500L

    private val imuPolicy = HvsImuPolicy()
    private val monitorRunning = AtomicBoolean(false)

    @Volatile private var hostContext: Context? = null
    @Volatile private var mainHandler: Handler? = null
    @Volatile private var prefs: SharedPreferences? = null

    @Volatile private var hvsEnabled = false
    @Volatile private var hvsMode = 2
    @Volatile private var hvsUserRoom = HvsRoomMapper.ROOM_FIDELITY
    @Volatile private var hvsWearMode = HvsRoomMapper.DEFAULT_WEAR
    @Volatile private var hvsRoomIndex = HvsRoomMapper.mapRoomIndex(
        HvsRoomMapper.ROOM_FIDELITY,
        HvsRoomMapper.DEFAULT_WEAR,
    )
    @Volatile private var targetAddr: String? = null
    @Volatile private var targetDevice: BluetoothDevice? = null
    @Volatile private var targetRoute: HuaweiDeviceRoute = HuaweiDeviceRoute.UNSUPPORTED
    @Volatile private var targetL2hcActive = false
    @Volatile private var assetsReady = false
    @Volatile private var lastLocalWriteElapsedMs: Long = -1L
    @Volatile private var hvsDisabledIndependentSpatial = false

    private val playbackMonitorTask = object : Runnable {
        override fun run() {
            if (!hvsEnabled || !targetL2hcActive) {
                monitorRunning.set(false)
                return
            }
            pollPlaybackAndHid()
            mainHandler?.postDelayed(this, PLAYBACK_POLL_MS)
        }
    }

    fun configure(context: Context, handler: Handler) {
        val app = context.applicationContext ?: context
        hostContext = app
        mainHandler = handler
        prefs = runCatching {
            app.createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()
        restoreState()
        broadcastStatus(app)
    }

    fun close() {
        stopPlaybackMonitor()
        mainHandler?.removeCallbacksAndMessages(null)
        imuPolicy.onDisconnected()
        L2hcNative.setHvsEnabled(false)
        L2hcNative.setHvsTargetAddr(null)
        targetDevice = null
        targetL2hcActive = false
        lastLocalWriteElapsedMs = -1L
        hvsDisabledIndependentSpatial = false
        hostContext = null
        mainHandler = null
    }

    private fun restoreState() {
        val p = prefs
        if (p != null) {
            hvsEnabled = p.getBoolean(PREF_ENABLED, false)
            hvsMode = p.getInt(PREF_MODE, 2).let { if (it in 1..2) it else 2 }
            hvsUserRoom = HvsRoomMapper.normalizeUserRoom(
                p.getInt(PREF_USER_ROOM, HvsRoomMapper.ROOM_FIDELITY),
            )
            targetAddr = p.getString(PREF_TARGET_ADDR, null)?.uppercase()
        }
        hvsRoomIndex = HvsRoomMapper.mapRoomIndex(hvsUserRoom, hvsWearMode)
        assetsReady = L2hcNative.hvsProbeExternal()
        L2hcNative.setHvsMode(hvsMode)
        L2hcNative.setHvsRoom(hvsRoomIndex)
        if (hvsEnabled && assetsReady) {
            L2hcNative.setHvsEnabled(true)
            if (!L2hcNative.hvsActive()) {
                hvsEnabled = false
                persistState()
            }
        } else {
            if (hvsEnabled) {
                hvsEnabled = false
                persistState()
            }
            L2hcNative.setHvsEnabled(false)
        }
        L2hcNative.setHvsTargetAddr(HvsMbbPackets.macToBytes(targetAddr))
        Log.i(
            TAG,
            "HVS restored enabled=$hvsEnabled mode=$hvsMode room=$hvsRoomIndex " +
                "assetsReady=$assetsReady target=$targetAddr fault=${L2hcNative.hvsFaultName()}",
        )
    }

    private fun persistState() {
        prefs?.edit()
            ?.putBoolean(PREF_ENABLED, hvsEnabled)
            ?.putInt(PREF_MODE, hvsMode)
            ?.putInt(PREF_USER_ROOM, hvsUserRoom)
            ?.apply {
                val addr = targetAddr
                if (addr != null) putString(PREF_TARGET_ADDR, addr)
                else remove(PREF_TARGET_ADDR)
            }
            ?.apply()
    }

    fun isHolding48kFor(address: String?): Boolean {
        if (!hvsEnabled || address == null) return false
        val target = targetAddr ?: return false
        return target.equals(address, ignoreCase = true)
    }

    fun isHvsControlling(address: String?): Boolean =
        hvsEnabled && targetL2hcActive && isTargetAddress(address)

    fun shouldIgnoreSmartAudioSpatialMode(
        address: String?,
        wasOurQuery: Boolean,
        incomingMode: FreeClip2SpatialAudioMode,
    ): Boolean {
        if (!isTargetAddress(address)) return false
        val elapsed = lastLocalWriteElapsedMs
            .takeIf { it >= 0L }
            ?.let { SystemClock.elapsedRealtime() - it }
        return HvsActivationPolicy.shouldIgnoreSmartAudioSpatialMode(
            hvsControlling = isHvsControlling(address),
            hvsDisabledIndependentSpatial = hvsDisabledIndependentSpatial,
            wasOurQuery = wasOurQuery,
            incomingMode = incomingMode,
            elapsedSinceLocalHvsWriteMs = elapsed,
        )
    }

    fun currentSpatialMode(): FreeClip2SpatialAudioMode =
        HvsActivationPolicy.fromHvsMode(hvsEnabled && L2hcNative.hvsActive(), hvsMode)

    fun currentSpatialScene(): FreeClip2SpatialScene =
        HvsRoomMapper.userRoomToScene(hvsUserRoom)

    fun onL2hcCodecState(device: BluetoothDevice, isL2hc: Boolean) {
        val addr = device.address ?: return
        val name = runCatching { device.name }.getOrNull()
        // targetRoute belongs to the previous address. An unrelated device's codec
        // callback must not inherit that FreeClip route or take over its rate guard.
        if (!isTargetAddress(addr)) {
            if (targetL2hcActive || !isL2hc ||
                !HvsActivationPolicy.isVerifiedHvsRoute(HuaweiDeviceRoute.UNSUPPORTED, name)
            ) return
            targetRoute = HuaweiDeviceRoute.UNSUPPORTED
        }

        targetDevice = device
        if (targetAddr == null || !targetAddr.equals(addr, ignoreCase = true)) {
            targetAddr = addr.uppercase()
            persistState()
        }
        hvsWearMode = HvsRoomMapper.wearingModeForRoute(targetRoute, name)
        hvsRoomIndex = HvsRoomMapper.mapRoomIndex(hvsUserRoom, hvsWearMode)
        L2hcNative.setHvsTargetAddr(HvsMbbPackets.macToBytes(targetAddr))

        val wasActive = targetL2hcActive
        targetL2hcActive = isL2hc
        if (isL2hc && hvsEnabled && assetsReady) {
            L2hcNative.setHvsMode(hvsMode)
            L2hcNative.setHvsRoom(hvsRoomIndex)
            if (!L2hcNative.hvsActive()) {
                L2hcNative.setHvsEnabled(true)
            }
            if (L2hcNative.hvsActive()) {
                if (!wasActive) {
                    L2hcBluetoothHook.syncHvsRateGuard(device, hold48k = true)
                    mainHandler?.postDelayed({
                        if (hvsEnabled && targetL2hcActive && isTargetAddress(device.address)) {
                            sendHiechoScene(device.address, HIECHO_SCENE_SPATIAL)
                        }
                    }, HIECHO_CONNECT_DELAY_MS)
                }
                startPlaybackMonitor()
            } else {
                disableFailClosed(hostContext, device, "codec_state_inactive")
            }
        } else if (!isL2hc) {
            stopPlaybackMonitor()
            imuPolicy.onDisconnected()
            if (wasActive && hvsEnabled) hostContext?.let(::broadcastStatus)
        }
    }

    fun onDeviceDisconnected(address: String?) {
        if (!isTargetAddress(address)) return
        stopPlaybackMonitor()
        imuPolicy.onDisconnected()
        targetL2hcActive = false
        targetDevice = null
        lastLocalWriteElapsedMs = -1L
        hvsDisabledIndependentSpatial = false
        if (hvsEnabled) hostContext?.let(::broadcastStatus)
        Log.i(TAG, "HVS target disconnected addr=$address")
    }

    fun onWearCountChanged(address: String?, wornCount: Int?) {
        if (!isTargetAddress(address)) return
        if (wornCount == null) {
            imuPolicy.clearWear()
            return
        }
        val left = wornCount >= 1
        val right = wornCount >= 2
        imuPolicy.onWear(left, right)
        if (!imuPolicy.isBothWorn()) {
            if (imuPolicy.isFollowActiveOrPending()) {
                imuPolicy.onImuOff(expectAck = false)
                Log.i(TAG, "HVS wear lost (wornCount=$wornCount); paused IMU follow locally")
            }
            return
        }
        if (!hvsEnabled || hvsMode != 1 || !targetL2hcActive || !imuPolicy.isStreamActive()) return
        if (imuPolicy.isFollowPending() || imuPolicy.imuMode() == 1) return
        val ctx = hostContext ?: return
        val dev = targetDevice ?: return
        sendImuFollow(ctx, dev, newSequence = true, reason = "wear_both")
    }

    fun tryHandleSpatialMode(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
        mode: FreeClip2SpatialAudioMode,
        onDone: (Boolean) -> Unit,
    ): Boolean {
        val name = runCatching { device.name }.getOrNull()
        val l2hcActive = L2hcBluetoothHook.isDeviceUsingL2hc(device)
        val ready = L2hcNative.hvsProbeExternal()
        assetsReady = ready
        if (!HvsActivationPolicy.shouldRouteSpatialToHvs(route, name, l2hcActive, ready)) {
            return false
        }
        val handled = applySpatialMode(context, device, route, mode, sendRfcomm = true)
        if (!handled) {
            return false
        }
        onDone(true)
        return true
    }

    fun tryHandleSpatialScene(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
        scene: FreeClip2SpatialScene,
    ): Boolean {
        if (!isHvsControlling(device.address)) return false
        val name = runCatching { device.name }.getOrNull()
        targetRoute = route
        hvsWearMode = HvsRoomMapper.wearingModeForRoute(route, name)
        hvsUserRoom = HvsRoomMapper.sceneToUserRoom(scene)
        hvsRoomIndex = HvsRoomMapper.mapRoomIndex(hvsUserRoom, hvsWearMode)
        L2hcNative.setHvsRoom(hvsRoomIndex)
        persistState()
        if (!L2hcNative.hvsActive()) {
            disableFailClosed(context, device, "room_change_inactive")
            return false
        }
        if (hvsMode == 1 && imuPolicy.isStreamActive() && !imuPolicy.isFollowPending() &&
            imuPolicy.canStartFollow()
        ) {
            sendImuFollow(context, device, newSequence = true, reason = "room_change")
        }
        broadcastStatus(context)
        Log.i(TAG, "HVS scene updated scene=$scene userRoom=$hvsUserRoom roomIndex=$hvsRoomIndex")
        return true
    }

    fun syncFromSmartAudioState(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
        mode: FreeClip2SpatialAudioMode,
    ) {
        val name = runCatching { device.name }.getOrNull()
        val l2hcActive = L2hcBluetoothHook.isDeviceUsingL2hc(device)
        val ready = L2hcNative.hvsProbeExternal()
        assetsReady = ready
        if (!HvsActivationPolicy.shouldRouteSpatialToHvs(route, name, l2hcActive, ready)) {
            return
        }
        // Repeated Smart Audio reports must not restart a pending rate negotiation.
        if (isHvsControlling(device.address) && mode == currentSpatialMode() &&
            mode != FreeClip2SpatialAudioMode.OFF
        ) return
        // Smart Audio 已自行通过 SPP 控制了耳机，这里只同步原生 HVS 渲染和 Hiecho 场景，避免争用通道。
        applySpatialMode(context, device, route, mode, sendRfcomm = false)
    }

    fun reloadAssetsAndBroadcast(context: Context) {
        val ok = L2hcNative.hvsReload()
        assetsReady = ok && L2hcNative.hvsProbeExternal()
        if (!assetsReady && hvsEnabled) {
            disableFailClosed(context, targetDevice, "assets_removed_on_reload")
        }
        Log.i(
            TAG,
            "HVS assets reloaded ok=$ok ready=$assetsReady active=${L2hcNative.hvsActive()} " +
                "fault=${L2hcNative.hvsFaultName()}",
        )
        broadcastStatus(context)
    }

    fun broadcastStatus(context: Context) {
        val ready = L2hcNative.hvsProbeExternal()
        assetsReady = ready
        // Native enabled means the renderer is initialized. It bypasses non-48 kHz PCM.
        val active = hvsEnabled && targetL2hcActive && L2hcNative.hvsActive() &&
            L2hcBluetoothHook.isHvsRateConfirmed(targetAddr)
        val fault = L2hcNative.hvsFault()
        val faultName = L2hcNative.hvsFaultName()
        val source = L2hcNative.hvsSource()
        val vendorSource = L2hcNative.vendorSource()
        val options = BroadcastOptions.makeBasic().apply { isShareIdentityEnabled = true }
        runCatching {
            val intent = Intent(HuaweiPodsAction.ACTION_HVS_STATUS_CHANGED)
                .setPackage(HuaweiPodsBroadcastTrustPolicy.PACKAGE_APP)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_ASSETS_READY, ready)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_ACTIVE, active)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_MODE, hvsMode)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_FAULT, fault)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_FAULT_NAME, faultName)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_SOURCE, source)
                .putExtra(HuaweiPodsAction.EXTRA_L2HC_VENDOR_SOURCE, vendorSource)
            context.sendBroadcast(intent, null, options.toBundle())
        }.onFailure {
            Log.w(TAG, "broadcast HVS status failed", it)
        }
    }

    private fun applySpatialMode(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
        mode: FreeClip2SpatialAudioMode,
        sendRfcomm: Boolean,
    ): Boolean {
        val wasEnabled = hvsEnabled
        val hvsCode = HvsActivationPolicy.toHvsMode(mode)
        val enable = hvsCode != 0
        val name = runCatching { device.name }.getOrNull()

        targetDevice = device
        targetRoute = route
        targetAddr = device.address.uppercase()
        // Both callers verified the connection and assets before routing here.
        targetL2hcActive = true
        hvsWearMode = HvsRoomMapper.wearingModeForRoute(route, name)
        hvsRoomIndex = HvsRoomMapper.mapRoomIndex(hvsUserRoom, hvsWearMode)
        if (enable) hvsMode = hvsCode
        hvsEnabled = enable

        L2hcNative.setHvsTargetAddr(HvsMbbPackets.macToBytes(targetAddr))
        L2hcNative.setHvsMode(hvsMode)
        if (enable) L2hcNative.setHvsRoom(hvsRoomIndex)
        L2hcNative.setHvsEnabled(enable)

        if (enable && !L2hcNative.hvsActive()) {
            disableFailClosed(context, device, "enable_failed")
            return false
        }

        persistState()
        if (enable) {
            val stopImu = hvsMode != 1 && imuPolicy.isFollowActiveOrPending()
            if (stopImu) {
                imuPolicy.onImuOff(expectAck = sendRfcomm)
            }
            if (sendRfcomm) {
                hvsDisabledIndependentSpatial = true
                lastLocalWriteElapsedMs = SystemClock.elapsedRealtime()
            } else {
                hvsDisabledIndependentSpatial = false
            }
            L2hcBluetoothHook.syncHvsRateGuard(device, hold48k = true)
            sendHiechoScene(device.address, HIECHO_SCENE_SPATIAL)
            startPlaybackMonitor()
            if (sendRfcomm) {
                val packet = (if (stopImu) HvsMbbPackets.imuReport(false) else byteArrayOf()) +
                    HvsMbbPackets.independentSpatialOff() +
                    HvsMbbPackets.spatialStatusSync(hvsMode)
                sendRfcommPacket(context, device, route, packet, "hvs-enable-sync")
            }
            if (hvsMode == 1 && imuPolicy.isStreamActive() && imuPolicy.canStartFollow()) {
                sendImuFollow(context, device, newSequence = true, reason = "mode_follow")
            }
        } else {
            stopPlaybackMonitor()
            hvsDisabledIndependentSpatial = false
            val shouldStopImu = imuPolicy.isFollowActiveOrPending()
            imuPolicy.onImuOff(expectAck = shouldStopImu && sendRfcomm)
            if (wasEnabled) {
                L2hcBluetoothHook.syncHvsRateGuard(device, hold48k = false)
                sendHiechoScene(device.address, HIECHO_SCENE_DEFAULT)
            }
            if (sendRfcomm) {
                lastLocalWriteElapsedMs = SystemClock.elapsedRealtime()
                val packet = (if (shouldStopImu) HvsMbbPackets.imuReport(false) else byteArrayOf()) +
                    HvsMbbPackets.independentSpatialOff() +
                    HvsMbbPackets.spatialStatusSync(0)
                sendRfcommPacket(context, device, route, packet, "hvs-disable-sync")
            }
        }
        broadcastStatus(context)
        Log.i(
            TAG,
            "HVS spatial applied mode=$mode enabled=$hvsEnabled hvsMode=$hvsMode " +
                "room=$hvsRoomIndex rfcomm=$sendRfcomm fault=${L2hcNative.hvsFaultName()}",
        )
        return true
    }

    private fun disableFailClosed(context: Context?, device: BluetoothDevice?, reason: String) {
        val wasEnabled = hvsEnabled
        hvsEnabled = false
        stopPlaybackMonitor()
        imuPolicy.onImuOff(expectAck = false)
        L2hcNative.setHvsEnabled(false)
        persistState()
        if (wasEnabled && device != null) {
            L2hcBluetoothHook.syncHvsRateGuard(device, hold48k = false)
            sendHiechoScene(device.address, HIECHO_SCENE_DEFAULT)
        }
        context?.let(::broadcastStatus)
        Log.w(TAG, "HVS fail-closed disabled reason=$reason fault=${L2hcNative.hvsFaultName()}")
    }

    private fun startPlaybackMonitor() {
        val handler = mainHandler ?: return
        if (monitorRunning.compareAndSet(false, true)) {
            handler.postDelayed(playbackMonitorTask, PLAYBACK_POLL_MS)
        }
    }

    private fun stopPlaybackMonitor() {
        if (monitorRunning.compareAndSet(true, false)) {
            mainHandler?.removeCallbacks(playbackMonitorTask)
        }
    }

    private fun pollPlaybackAndHid() {
        val ctx = hostContext ?: return
        val dev = targetDevice ?: return
        if (L2hcNative.takeHidImuAbnormal()) {
            Log.w(TAG, "HVS HID IMU abnormal (order=-1)")
            if (hvsMode == 1 && imuPolicy.isFollowActiveOrPending()) {
                imuPolicy.onImuOff(expectAck = true)
                sendRfcommPacket(
                    ctx,
                    dev,
                    targetRoute,
                    HvsMbbPackets.imuReport(false),
                    "hvs-imu-abnormal-stop",
                )
            }
        }
        val silenceMs = L2hcNative.msSinceLastAudible()
        val now = SystemClock.elapsedRealtime()
        val audible = silenceMs in 0..AUDIBLE_ACTIVE_MS
        L2hcBluetoothHook.checkHvsRate(dev, playbackStarted = audible && !imuPolicy.isStreamActive())
        if (audible) {
            val frameAt = (now - silenceMs).coerceAtLeast(0L)
            if (imuPolicy.setStreamActive(true, frameAt)) {
                if (hvsMode == 1 && imuPolicy.needsFollow(now) && imuPolicy.canStartFollow()) {
                    sendImuFollow(ctx, dev, newSequence = true, reason = "stream_start")
                }
            }
        } else if (silenceMs >= AUDIBLE_STOP_MS || silenceMs == Int.MAX_VALUE) {
            val stopAt = if (silenceMs == Int.MAX_VALUE) now else (now - silenceMs).coerceAtLeast(0L)
            if (imuPolicy.setStreamActive(false, stopAt)) {
                val gen = imuPolicy.streamGeneration()
                mainHandler?.postDelayed({
                    if (imuPolicy.isStopDebounceCurrent(gen)) {
                        Log.d(TAG, "HVS playback virtual stop debounced gen=$gen")
                    }
                }, HvsImuPolicy.STOP_DEBOUNCE_MS)
            }
        }
    }

    private fun sendImuFollow(
        context: Context,
        device: BluetoothDevice,
        newSequence: Boolean,
        reason: String,
    ) {
        val now = SystemClock.elapsedRealtime()
        imuPolicy.onFollowSent(now, newSequence)
        val gen = imuPolicy.actionGeneration()
        if (newSequence) {
            L2hcNative.hvsRecenter()
        }
        HuaweiL2capAncController.requestRawPacketOnce(
            context = context,
            device = device,
            route = targetRoute,
            packet = HvsMbbPackets.imuReport(true),
            description = "hvs-imu-follow-$reason",
            responseWindowMs = 800L,
            keepSocket = true,
            responseComplete = { HvsMbbPackets.parseImuFollowAck(it) != null },
            onResponse = { bytes ->
                val result = HvsMbbPackets.parseImuFollowAck(bytes) ?: return@requestRawPacketOnce
                when (imuPolicy.onFollowAck(result)) {
                    HvsImuPolicy.AckOutcome.CONFIRMED -> {
                        L2hcNative.hvsMarkFollowAck()
                        Log.i(TAG, "HVS IMU follow ACK confirmed reason=$reason")
                    }
                    HvsImuPolicy.AckOutcome.RETRY_UNBOUNDED -> {
                        Log.i(TAG, "HVS IMU follow ACK busy (result=2); retry unbounded")
                    }
                    else -> Log.d(TAG, "HVS IMU follow ACK result=$result reason=$reason")
                }
            },
        )
        mainHandler?.postDelayed({
            if (imuPolicy.actionGeneration() != gen) return@postDelayed
            if (!hvsEnabled || hvsMode != 1 || !targetL2hcActive || !imuPolicy.isStreamActive()) {
                return@postDelayed
            }
            val action = imuPolicy.nextFollowRetry(imuPolicy.canStartFollow())
            if (action == HvsImuPolicy.TimeoutAction.RETRY) {
                sendImuFollow(context, device, newSequence = false, reason = "retry_${imuPolicy.retryCount()}")
            } else if (action == HvsImuPolicy.TimeoutAction.EXHAUSTED) {
                Log.w(TAG, "HVS IMU follow retry exhausted reason=$reason")
            }
        }, HvsImuPolicy.ACK_TIMEOUT_MS)
    }

    private fun sendRfcommPacket(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
        packet: ByteArray,
        description: String,
    ) {
        if (!route.isSupported) return
        HuaweiL2capAncController.requestRawPacketOnce(
            context = context,
            device = device,
            route = route,
            packet = packet,
            description = description,
            responseWindowMs = 500L,
            keepSocket = true,
            onResponse = {},
        )
    }

    private fun sendHiechoScene(address: String?, scene: Int) {
        val raw = HvsMbbPackets.macToBytes(address) ?: return
        val ok = L2hcNative.sendHiechoAudioScene(raw, scene)
        Log.i(TAG, "HVS Hiecho audio scene=$scene ok=$ok addr=$address")
    }

    private fun isTargetAddress(address: String?): Boolean {
        val target = targetAddr ?: return false
        return address != null && target.equals(address, ignoreCase = true)
    }
}
