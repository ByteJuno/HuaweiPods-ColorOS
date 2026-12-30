package moe.chenxy.huaweipods.l2hc

import android.annotation.SuppressLint
import android.app.BroadcastOptions
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.hook.HookContext
import moe.chenxy.huaweipods.hook.Log
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.addHuaweiPodsAction

@SuppressLint("MissingPermission")
object L2hcBluetoothHook : HookContext() {
    private const val TAG = "HuaweiPods-L2HC"
    private const val PACKAGE_BLUETOOTH = "com.android.bluetooth"
    private const val PACKAGE_SETTINGS = "com.android.settings"
    private const val PACKAGE_WIRELESS_SETTINGS = "com.oplus.wirelesssettings"

    private const val RATE_RENEGO_COOLDOWN_MS = 4000L
    private const val RECONNECT_QUIET_MS = 3000L
    private const val RECONFIG_OBSERVE_MS = 1800L
    private const val RECONFIG_POLL_MS = 150L
    private const val RECONFIG_FRAME_ALIVE_MS = 120

    private val mainHandler = Handler(Looper.getMainLooper())
    private val acceptingCallbacks = AtomicBoolean(false)

    private val lastSelectAt = ConcurrentHashMap<String, Long>()
    private val lastSeenRate = ConcurrentHashMap<String, Int>()
    private val rateRenegoAt = ConcurrentHashMap<String, Long>()
    private val reconnectQuietUntil = ConcurrentHashMap<String, Long>()
    private val rateCorrectAt = ConcurrentHashMap<String, Long>()
    private val rateCorrectTries = ConcurrentHashMap<String, Int>()
    private val reconfigObserving = ConcurrentHashMap.newKeySet<String>()
    private val pendingReconnect = ConcurrentHashMap.newKeySet<String>()
    private val activeL2hcDevices = ConcurrentHashMap<String, Int>()
    private val hvsRateGuard = HvsRateGuard()
    private val autoSelectPolicy = L2hcAutoSelectPolicy()
    private val internalSetCodecPreference = ThreadLocal.withInitial { false }

    @Volatile
    private var qualityMode = 0

    @Volatile
    private var lastAppliedSampleRate96k: Boolean? = null

    @Volatile
    private var lastAppliedEnabled: Boolean? = null

    @Volatile
    private var hostContext: Context? = null

    @Volatile
    private var cachedA2dpService: Any? = null

    override fun onHook() {
        if (!shouldLoadL2hcHooks(ConfigManager.l2hcEnabled())) {
            Log.i(TAG, "L2HC disabled in config; skipping native library load and Bluetooth codec hooks")
            return
        }
        acceptingCallbacks.set(true)

        if (!L2hcNative.ensureLoaded()) {
            Log.e(TAG, "L2HC native library unavailable; Java codec hooks skipped")
            return
        }
        if (!L2hcNative.prepareVendor()) {
            Log.e(TAG, "L2HC vendor encoder unavailable; native and Java codec hooks skipped")
            return
        }

        L2hcCodecTypes.installCreateFromType(module)
        L2hcCodecTypes.installCodecName(module)
        L2hcCodecTypes.installStatusEncoderFormat(module)

        applyConfig(triggerRenego = false)

        val configListener: () -> Unit = {
            mainHandler.post {
                if (acceptingCallbacks.get()) {
                    applyConfig(triggerRenego = true)
                }
            }
        }
        ConfigManager.addListener(configListener)
        registerCloseAction { ConfigManager.removeListener(configListener) }

        hookA2dpService()
        waitAndRegisterReceiver(attempts = 0)
        Log.i(TAG, "L2hcBluetoothHook installed (${L2hcNative.stats()})")
    }

    override fun onClose() {
        acceptingCallbacks.set(false)
        L2hcHvsController.close()
        mainHandler.removeCallbacksAndMessages(null)
        activeL2hcDevices.clear()
        hvsRateGuard.reset()
        autoSelectPolicy.clearAll()
        hostContext = null
        cachedA2dpService = null
    }

    internal fun isDeviceUsingL2hc(device: BluetoothDevice): Boolean {
        if (!acceptingCallbacks.get() || !ConfigManager.l2hcEnabled()) return false
        val address = device.address.uppercase()
        if (autoSelectPolicy.isSuppressed(address)) return false
        // The first mode change can arrive before codecConfigUpdated after a reconnect.
        val current = runCatching { codecStatus(device)?.codecConfig }.getOrNull()
            ?: return activeL2hcDevices.containsKey(address)
        if (!L2hcConstants.matches(current)) {
            activeL2hcDevices.remove(address)
            return false
        }
        activeL2hcDevices[address] = highestRateHz(current.sampleRate)
        return true
    }

    internal fun isHvsRateConfirmed(address: String?): Boolean = hvsRateGuard.isConfirmed(address)

    internal fun syncHvsRateGuard(device: BluetoothDevice, hold48k: Boolean) {
        hvsRateGuard.reset(if (hold48k) device.address else null)
        if (hold48k) {
            reconfigObserving.remove(device.address)
            checkHvsRate(device)
            return
        }
        val wantHz = configuredRateHz()
        L2hcNative.setRateHz(wantHz)
        runCatching {
            if (autoSelectPolicy.isSuppressed(device.address) || activeDevice() != device) return
            val status = codecStatus(device) ?: return
            val current = status.codecConfig ?: return
            if (!L2hcConstants.matches(current)) return
            val currentHz = highestRateHz(current.sampleRate)
            if (currentHz == wantHz) return
            rateRenegoAt[device.address] = System.currentTimeMillis()
            val playing = L2hcNative.msSinceLastFrame() in 0..RECONFIG_FRAME_ALIVE_MS
            if (forceRateHz(device, status, wantHz) && playing) {
                observeReconfigOrReconnect(device)
            }
        }.onFailure {
            Log.w(TAG, "syncHvsRateGuard failed hold48k=$hold48k", it)
        }
    }

    internal fun checkHvsRate(device: BluetoothDevice, playbackStarted: Boolean = false) {
        val addr = device.address
        val now = SystemClock.elapsedRealtime()
        if (!hvsRateGuard.shouldRead(addr, now, playbackStarted) || !acceptingCallbacks.get() ||
            !L2hcHvsController.isHvsControlling(addr) || !ConfigManager.l2hcEnabled()
        ) return

        val status = runCatching {
            if (autoSelectPolicy.isSuppressed(addr) || pendingReconnect.contains(addr) ||
                activeDevice() != device
            ) return@runCatching null
            codecStatus(device)?.takeIf { L2hcConstants.matches(it.codecConfig) }
        }.getOrNull()
        val rate = status?.codecConfig?.sampleRate
        if (rate != null) reportHvsRate(device, rate)
        if (rate == BluetoothCodecConfig.SAMPLE_RATE_48000) return
        when (hvsRateGuard.afterRead(addr, now, canRequest = status != null)) {
            HvsRateGuard.Action.WAIT -> return
            HvsRateGuard.Action.EXHAUSTED -> {
                Log.w(TAG, "HVS 48 kHz unconfirmed after retries addr=$addr rateBit=$rate")
                return
            }
            HvsRateGuard.Action.REQUEST -> {
                if (status == null || !L2hcHvsController.isHvsControlling(addr)) return
                L2hcNative.setRateHz(L2hcConstants.SAMPLE_RATE_48K)
                val sent = forceRateHz(device, status, L2hcConstants.SAMPLE_RATE_48K)
                Log.i(TAG, "HVS requested 48 kHz addr=$addr rateBit=$rate submitted=$sent")
            }
        }
    }

    private fun reportHvsRate(device: BluetoothDevice, rateBits: Int) {
        val rateHz = rateHzFromRequest(rateBits)
        if (hvsRateGuard.observe(device.address, rateHz)) {
            if (rateHz == L2hcConstants.SAMPLE_RATE_48K) L2hcNative.setRateHz(rateHz)
            Log.i(TAG, "HVS link rate=$rateHz addr=${device.address}")
            hostContext?.let(L2hcHvsController::broadcastStatus)
        }
    }

    private fun applyConfig(triggerRenego: Boolean) {
        val cfg = ConfigManager.current()
        L2hcNative.setTargetBitrateKbps(cfg.l2hcBitrateKbps)
        val activeAddr = runCatching { activeDevice()?.address }.getOrNull()
        val wantHz = configuredRateHzFor(activeAddr)
        L2hcNative.setRateHz(wantHz)
        L2hcNative.setEnabled(cfg.l2hcEnabled)

        val prevEnabled = lastAppliedEnabled
        lastAppliedEnabled = cfg.l2hcEnabled
        if (triggerRenego && cfg.l2hcEnabled && prevEnabled == false) {
            autoSelectPolicy.clearAll()
        }

        val prev96k = lastAppliedSampleRate96k
        lastAppliedSampleRate96k = cfg.l2hcSampleRate96k

        if (triggerRenego && cfg.l2hcEnabled && prev96k != null && prev96k != cfg.l2hcSampleRate96k) {
            renegotiateActiveDeviceRate(wantHz)
        }
        Log.d(
            TAG,
            "applied config enabled=${cfg.l2hcEnabled} kbps=${cfg.l2hcBitrateKbps} rate96k=${cfg.l2hcSampleRate96k}",
        )
    }

    private fun renegotiateActiveDeviceRate(wantHz: Int) {
        runCatching {
            val device = activeDevice() ?: return
            val status = codecStatus(device) ?: return
            val current = status.codecConfig ?: return
            if (!L2hcConstants.matches(current)) return
            val targetBit = sampleRateBit(wantHz)
            if (current.sampleRate == targetBit) return
            val addr = device.address
            rateRenegoAt[addr] = System.currentTimeMillis()
            if (forceRateHz(device, status, wantHz)) {
                observeReconfigOrReconnect(device)
            }
        }.onFailure {
            Log.w(TAG, "renegotiate active rate failed", it)
        }
    }

    private fun waitAndRegisterReceiver(attempts: Int) {
        if (!acceptingCallbacks.get()) return
        val app = currentApplicationOrNull()
        if (app != null) {
            hostContext = app
            L2hcHvsController.configure(app, mainHandler)
            registerReceivers(app)
            return
        }
        if (attempts < 80) {
            mainHandler.postDelayed({ waitAndRegisterReceiver(attempts + 1) }, 250L)
        }
    }

    private fun registerReceivers(context: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (!acceptingCallbacks.get() || intent == null) return
                val sender = runCatching { sentFromPackage }.getOrNull()
                val action = HuaweiPodsAction.canonical(intent.action)
                if (action == HuaweiPodsAction.ACTION_CONFIG_CHANGED) {
                    if (!HuaweiPodsBroadcastTrustPolicy.isTrustedAppControlSender(sender)) return
                    refreshConfig()
                    applyConfig(triggerRenego = true)
                    return
                }
                if (action == HuaweiPodsAction.ACTION_HVS_ASSETS_RELOAD) {
                    if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(action, sender)) return
                    L2hcHvsController.reloadAssetsAndBroadcast(ctx ?: context)
                    return
                }
                if (action == HuaweiPodsAction.ACTION_HVS_STATUS_QUERY) {
                    if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(action, sender)) return
                    L2hcHvsController.broadcastStatus(ctx ?: context)
                    return
                }
                if (action == L2hcConstants.ACTION_QUALITY_SET || action == L2hcConstants.ACTION_QUALITY_QUERY) {
                    if (sender != PACKAGE_SETTINGS && sender != PACKAGE_WIRELESS_SETTINGS) return
                    val mode = if (action == L2hcConstants.ACTION_QUALITY_SET) {
                        intent.getIntExtra(L2hcConstants.EXTRA_MODE, 0)
                    } else {
                        qualityMode
                    }
                    setQualityMode(ctx ?: context, mode)
                }
            }
        }
        val filter = IntentFilter().apply {
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_CONFIG_CHANGED)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HVS_ASSETS_RELOAD)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HVS_STATUS_QUERY)
            addAction(L2hcConstants.ACTION_QUALITY_SET)
            addAction(L2hcConstants.ACTION_QUALITY_QUERY)
        }
        runCatching {
            context.registerReceiver(receiver, filter, null, mainHandler, Context.RECEIVER_EXPORTED)
            registerCloseAction {
                runCatching { context.unregisterReceiver(receiver) }
            }
        }.onFailure {
            Log.w(TAG, "register L2HC receiver failed", it)
        }
    }

    private fun hookA2dpService() {
        runCatching {
            val serviceClass = findClass("com.android.bluetooth.a2dp.A2dpService")
            val connectionMethod = serviceClass.getDeclaredMethod(
                "onConnectionStateChangedFromNative",
                BluetoothDevice::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            val codecMethod = serviceClass.getDeclaredMethod(
                "codecConfigUpdated",
                BluetoothDevice::class.java,
                BluetoothCodecStatus::class.java,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }

            hookBefore(connectionMethod) {
                instance?.let { cachedA2dpService = it }
                val device = args.getOrNull(0) as? BluetoothDevice ?: return@hookBefore
                val state = (args.getOrNull(1) as? Int) ?: return@hookBefore
                onConnectionState(device, state)
            }
            hookAfter(codecMethod) {
                instance?.let { cachedA2dpService = it }
                val device = args.getOrNull(0) as? BluetoothDevice ?: return@hookAfter
                val status = args.getOrNull(1) as? BluetoothCodecStatus ?: return@hookAfter
                onCodecConfig(device, status)
            }
            runCatching {
                val setPrefMethod = serviceClass.getDeclaredMethod(
                    "setCodecConfigPreference",
                    BluetoothDevice::class.java,
                    BluetoothCodecConfig::class.java,
                ).apply { isAccessible = true }
                hookBefore(setPrefMethod) {
                    if (internalSetCodecPreference.get() == true) return@hookBefore
                    instance?.let { cachedA2dpService = it }
                    val device = (args.getOrNull(0) as? BluetoothDevice)
                        ?: runCatching { activeDevice() }.getOrNull()
                        ?: return@hookBefore
                    val config = args.getOrNull(1) as? BluetoothCodecConfig ?: return@hookBefore
                    val isL2hc = L2hcConstants.matches(config)
                    autoSelectPolicy.onExternalCodecPreference(
                        address = device.address,
                        codecType = config.codecType,
                        hasExtendedCodecType = L2hcConstants.extendedCodecType(config) != null,
                        isL2hc = isL2hc,
                    )
                    Log.i(
                        TAG,
                        "external codec preference addr=${device.address} codecType=${config.codecType} " +
                            "isL2hc=$isL2hc suppressed=${autoSelectPolicy.isSuppressed(device.address)}",
                    )
                }
            }.onFailure {
                Log.w(TAG, "hook setCodecConfigPreference failed", it)
            }
        }.onFailure {
            Log.e(TAG, "hook A2dpService failed", it)
        }
    }

    private fun onConnectionState(device: BluetoothDevice, state: Int) {
        val addr = device.address
        if (state == BluetoothProfile.STATE_DISCONNECTED) {
            lastSeenRate.remove(addr)
            reconfigObserving.remove(addr)
            rateCorrectTries.remove(addr)
            rateCorrectAt.remove(addr)
            activeL2hcDevices.remove(addr.uppercase())
            if (L2hcHvsController.isHvsControlling(addr)) hvsRateGuard.reset()
            L2hcHvsController.onDeviceDisconnected(addr)
            if (pendingReconnect.contains(addr)) {
                Log.i(TAG, "reconnecting A2DP after stalled rate switch addr=$addr")
                mainHandler.postDelayed({
                    runCatching {
                        val targetRate = sampleRateBit(configuredRateHzFor(addr))
                        lastSeenRate[addr] = targetRate
                        reconnectQuietUntil[addr] = System.currentTimeMillis() + RECONNECT_QUIET_MS
                        connectA2dp(device)
                    }.onFailure {
                        Log.w(TAG, "reconnectA2dp failed", it)
                    }.also {
                        pendingReconnect.remove(addr)
                    }
                }, 800L)
            } else {
                autoSelectPolicy.onDisconnected(addr)
            }
            return
        }
        if (state != BluetoothProfile.STATE_CONNECTED) return
        listOf(500L, 1500L, 3500L).forEach { delay ->
            mainHandler.postDelayed({
                if (acceptingCallbacks.get()) {
                    trySelectL2hc(device, "conn+$delay")
                }
            }, delay)
        }
        mainHandler.postDelayed({
            runCatching {
                val cfg = codecStatus(device)?.codecConfig ?: return@runCatching
                if (!L2hcConstants.matches(cfg) || lastSeenRate.containsKey(addr)) return@runCatching
                lastSeenRate[addr] = cfg.sampleRate
            }
        }, 2000L)
    }

    private fun onCodecConfig(device: BluetoothDevice, status: BluetoothCodecStatus) {
        trySelectL2hc(device, "codec_cb")
        val current = status.codecConfig ?: return
        val isL2hc = L2hcConstants.matches(current)
        val addrKey = device.address.uppercase()
        if (isL2hc) {
            activeL2hcDevices[addrKey] = highestRateHz(current.sampleRate)
        } else {
            activeL2hcDevices.remove(addrKey)
            if (L2hcHvsController.isHvsControlling(device.address)) hvsRateGuard.reset()
        }
        L2hcHvsController.onL2hcCodecState(device, isL2hc)
        if (!isL2hc) return

        hostContext?.let(::broadcastState)
        // A stale framework rate request must not overwrite the HVS preference, even
        // when the first or repeated callback reports the same 96 kHz configuration.
        if (L2hcHvsController.isHvsControlling(device.address)) {
            lastSeenRate[device.address] = current.sampleRate
            reportHvsRate(device, current.sampleRate)
            return
        }
        handleRateSwitchAndCorrection(device, status, current)
    }

    private fun handleRateSwitchAndCorrection(
        device: BluetoothDevice,
        status: BluetoothCodecStatus,
        current: BluetoothCodecConfig,
    ) {
        val addr = device.address
        if (pendingReconnect.contains(addr)) return
        val active = runCatching { activeDevice() }.getOrNull() ?: return
        if (addr != active.address) return

        val rate = current.sampleRate
        val prev = lastSeenRate[addr]
        if (prev == null) {
            lastSeenRate[addr] = rate
            return
        }
        if (prev == rate) return

        val now = System.currentTimeMillis()
        val request = L2hcNative.lastRateRequest()
        val explicit = request == 2 || request == 8 || request == 1 || request == 4
        val quiet = reconnectQuietUntil[addr]
        if (quiet != null && now < quiet && !explicit) {
            lastSeenRate[addr] = rate
            return
        }
        lastSeenRate[addr] = rate

        val last = rateRenegoAt[addr]
        if (!explicit && last != null && now - last < RATE_RENEGO_COOLDOWN_MS) return

        if (explicit) {
            val tries = rateCorrectTries[addr]
            if (tries != null && tries > 0) {
                rateCorrectTries.remove(addr)
                return
            }
            val wantHz = highestRateHz(rate).takeIf { it != 0 } ?: rateHzFromRequest(request)
            if (wantHz != 0) L2hcNative.setRateHz(wantHz)
            rateRenegoAt[addr] = now
            observeReconfigOrReconnect(device)
        } else {
            val preferHz = configuredRateHzFor(addr)
            val chosenHz = highestRateHz(rate)
            if (preferHz != 0 && chosenHz != preferHz) {
                val n = rateCorrectTries[addr] ?: 0
                val lastTry = rateCorrectAt[addr]
                if (n < 3 && (lastTry == null || now - lastTry > 8000L)) {
                    if (forceRateHz(device, status, preferHz)) {
                        rateCorrectAt[addr] = now
                        rateCorrectTries[addr] = n + 1
                    }
                }
            }
        }
    }

    private fun observeReconfigOrReconnect(device: BluetoothDevice) {
        val addr = device.address
        if (!reconfigObserving.add(addr)) return
        val maxPolls = (RECONFIG_OBSERVE_MS / RECONFIG_POLL_MS).toInt()
        var aliveStreak = 0
        var polls = 0
        val task = object : Runnable {
            override fun run() {
                if (!acceptingCallbacks.get() || !reconfigObserving.contains(addr)) return
                val since = L2hcNative.msSinceLastFrame()
                if (since <= RECONFIG_FRAME_ALIVE_MS) aliveStreak++ else aliveStreak = 0
                polls++
                if (aliveStreak >= 3) {
                    reconfigObserving.remove(addr)
                    reconnectQuietUntil[addr] = System.currentTimeMillis() + RECONNECT_QUIET_MS
                    Log.i(TAG, "L2HC rate switch self-recovered addr=$addr")
                    return
                }
                if (polls >= maxPolls) {
                    reconfigObserving.remove(addr)
                    Log.w(TAG, "L2HC rate switch stalled lastFrameMs=$since; reconnecting A2DP")
                    pendingReconnect.add(addr)
                    runCatching { disconnectA2dp(device) }
                        .onFailure {
                            pendingReconnect.remove(addr)
                            Log.w(TAG, "disconnectA2dp failed", it)
                        }
                    return
                }
                mainHandler.postDelayed(this, RECONFIG_POLL_MS)
            }
        }
        mainHandler.postDelayed(task, RECONFIG_POLL_MS)
    }

    private fun trySelectL2hc(device: BluetoothDevice, reason: String) {
        if (!ConfigManager.l2hcEnabled()) return
        if (autoSelectPolicy.isSuppressed(device.address)) return
        runCatching {
            val status = codecStatus(device) ?: return
            val selectable = status.codecsSelectableCapabilities
            val l2hcCandidate = selectable.firstOrNull { L2hcConstants.matches(it) } ?: return
            val hasSbc = selectable.any { it.codecType == BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC }
            if (!hasSbc) return
            val current = status.codecConfig
            if (L2hcConstants.matches(current)) return

            val addr = device.address
            val now = System.currentTimeMillis()
            val prev = lastSelectAt[addr]
            if (prev != null && now - prev < 1500L) return
            lastSelectAt[addr] = now

            mainHandler.post {
                runCatching {
                    if (autoSelectPolicy.isSuppressed(addr)) return@post
                    val selectedBit = sampleRateBit(configuredRateHzFor(addr))
                    setCodecConfigPreference(
                        device,
                        buildCodecConfig(l2hcCandidate, selectedBit, forAutoSelect = true),
                    )
                    Log.i(TAG, "auto-selected L2HC for $addr reason=$reason rateBit=$selectedBit")
                }.onFailure {
                    Log.w(TAG, "auto-select L2HC failed reason=$reason", it)
                }
            }
        }
    }

    private fun configuredRateHz(): Int =
        if (ConfigManager.l2hcSampleRate96k()) L2hcConstants.SAMPLE_RATE_96K else L2hcConstants.SAMPLE_RATE_48K

    private fun configuredRateHzFor(address: String?): Int =
        if (L2hcHvsController.isHolding48kFor(address)) {
            L2hcConstants.SAMPLE_RATE_48K
        } else {
            configuredRateHz()
        }

    private fun setQualityMode(context: Context, candidate: Int) {
        val pairs = L2hcNative.displayEntries()
        val count = (pairs.size / 2).coerceAtLeast(1)
        qualityMode = if (candidate in 0 until count) candidate else 0
        L2hcNative.setQualityMode(qualityMode)
        broadcastState(context)
    }

    private fun broadcastState(context: Context) {
        val entries = L2hcNative.displayEntries()
        val options = BroadcastOptions.makeBasic().apply { isShareIdentityEnabled = true }
        listOf(PACKAGE_SETTINGS, PACKAGE_WIRELESS_SETTINGS).forEach { targetPkg ->
            runCatching {
                val intent = Intent(L2hcConstants.ACTION_QUALITY_STATE)
                    .setPackage(targetPkg)
                    .putExtra(L2hcConstants.EXTRA_MODE, qualityMode)
                    .putExtra(L2hcConstants.EXTRA_LADDER, entries)
                context.sendBroadcast(intent, null, options.toBundle())
            }
        }
    }

    private fun a2dpService(): Any {
        cachedA2dpService?.let { return it }
        val adapterClass = findClass("com.android.bluetooth.btservice.AdapterService")
        val adapter = adapterClass.getMethod("deprecatedGetAdapterService").invoke(null)
        val raw = adapterClass.getMethod("getA2dpService").invoke(adapter)
        val service = when (raw) {
            is java.util.Optional<*> -> raw.orElseThrow()
            null -> throw IllegalStateException("AdapterService.getA2dpService() returned null")
            else -> raw
        }
        cachedA2dpService = service
        return service
    }

    private fun activeDevice(): BluetoothDevice? {
        val service = a2dpService()
        val method = service.javaClass.getDeclaredMethod("getActiveDevice").apply { isAccessible = true }
        return method.invoke(service) as? BluetoothDevice
    }

    private fun codecStatus(device: BluetoothDevice): BluetoothCodecStatus? {
        val service = a2dpService()
        val method = service.javaClass.getDeclaredMethod("getCodecStatus", BluetoothDevice::class.java)
            .apply { isAccessible = true }
        return method.invoke(service, device) as? BluetoothCodecStatus
    }

    private fun setCodecConfigPreference(device: BluetoothDevice, config: BluetoothCodecConfig) {
        val service = a2dpService()
        val method = service.javaClass.getDeclaredMethod(
            "setCodecConfigPreference",
            BluetoothDevice::class.java,
            BluetoothCodecConfig::class.java,
        ).apply { isAccessible = true }
        internalSetCodecPreference.set(true)
        try {
            method.invoke(service, device, config)
        } finally {
            internalSetCodecPreference.set(false)
        }
    }

    private fun disconnectA2dp(device: BluetoothDevice) {
        val service = a2dpService()
        val method = resolveA2dpMethod(service, "disconnect")
            ?: throw NoSuchMethodException("A2dpService.disconnect(BluetoothDevice)")
        method.invoke(service, device)
    }

    private fun connectA2dp(device: BluetoothDevice) {
        val service = a2dpService()
        val method = resolveA2dpMethod(service, "connect")
            ?: throw NoSuchMethodException("A2dpService.connect(BluetoothDevice)")
        method.invoke(service, device)
    }

    private fun resolveA2dpMethod(service: Any, wanted: String): Method? {
        var cls: Class<*>? = service.javaClass
        while (cls != null) {
            val found = cls.declaredMethods.firstOrNull { m ->
                m.name == wanted &&
                    (m.returnType == Void.TYPE || m.returnType == Boolean::class.javaPrimitiveType) &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == BluetoothDevice::class.java
            }
            if (found != null) {
                found.isAccessible = true
                return found
            }
            cls = cls.superclass
        }
        return null
    }

    private fun forceRateHz(device: BluetoothDevice, status: BluetoothCodecStatus, hz: Int): Boolean {
        return runCatching {
            val candidate = status.codecsSelectableCapabilities.firstOrNull { L2hcConstants.matches(it) }
                ?: status.codecConfig?.takeIf { L2hcConstants.matches(it) }
                ?: return false
            setCodecConfigPreference(
                device,
                buildCodecConfig(candidate, sampleRateBit(hz), forAutoSelect = false),
            )
            true
        }.getOrDefault(false)
    }

    private fun buildCodecConfig(
        source: BluetoothCodecConfig,
        sampleRateBit: Int,
        forAutoSelect: Boolean = true,
    ): BluetoothCodecConfig {
        val priority = l2hcTargetCodecPriority(forAutoSelect)
        val builder = BluetoothCodecConfig.Builder()
            .setExtendedCodecType(source.extendedCodecType)
            .setCodecPriority(priority)
            .setSampleRate(sampleRateBit)
            .setBitsPerSample(source.bitsPerSample)
            .setChannelMode(source.channelMode)
        runCatching {
            BluetoothCodecConfig.Builder::class.java
                .getMethod("setCodecType", Int::class.javaPrimitiveType)
                .invoke(builder, source.codecType)
        }
        return builder.build()
    }

    private fun sampleRateBit(hz: Int): Int = when (hz) {
        44100 -> BluetoothCodecConfig.SAMPLE_RATE_44100
        48000 -> BluetoothCodecConfig.SAMPLE_RATE_48000
        88200 -> BluetoothCodecConfig.SAMPLE_RATE_88200
        96000 -> BluetoothCodecConfig.SAMPLE_RATE_96000
        else -> BluetoothCodecConfig.SAMPLE_RATE_48000
    }

    private fun highestRateHz(rateBits: Int): Int = when {
        rateBits and BluetoothCodecConfig.SAMPLE_RATE_96000 != 0 -> 96000
        rateBits and BluetoothCodecConfig.SAMPLE_RATE_88200 != 0 -> 88200
        rateBits and BluetoothCodecConfig.SAMPLE_RATE_48000 != 0 -> 48000
        rateBits and BluetoothCodecConfig.SAMPLE_RATE_44100 != 0 -> 44100
        else -> 0
    }

    private fun rateHzFromRequest(request: Int): Int = when (request) {
        1 -> 44100
        2 -> 48000
        4 -> 88200
        8 -> 96000
        else -> 0
    }
}
