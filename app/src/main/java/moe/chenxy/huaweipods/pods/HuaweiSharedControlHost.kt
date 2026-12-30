package moe.chenxy.huaweipods.pods

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast

internal object HuaweiSharedControlHost {
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    fun handle(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
        intent: Intent,
        writeLowLatency: (Boolean, (Boolean) -> Unit) -> Unit,
        writeLowLatencyVerified: (Boolean, () -> Boolean, (FreeClip2LowLatencyResult) -> Unit) -> Unit =
            { _, _, complete -> complete(FreeClip2LowLatencyResult(null, false)) },
        write7iSpatial: (FreeClip2SpatialAudioMode, Long, (FreeClip2SpatialAudioMode?) -> Unit) -> Unit,
        onEqualizerConfirmed: (HuaweiEqualizerState) -> Unit = {},
        stillCurrent: () -> Boolean,
    ) {
        val nonce = intent.getStringExtra("nonce")
        if (!HuaweiSharedControlPolicy.validNonce(nonce)) return
        val operation = intent.getStringExtra("operation").orEmpty()
        val presetId = intent.getIntExtra("preset_id", -1)
        val enabled = intent.getBooleanExtra("enabled", false)
        val name = intent.getStringExtra("name").orEmpty()
        val gains = intent.getIntArrayExtra("gains")?.toList().orEmpty()
        val replied = AtomicBoolean(false)
        fun reply(response: ByteArray?) {
            if (!replied.compareAndSet(false, true)) return
            context.sendIdentitySharingBroadcast(Intent(HuaweiPodsAction.ACTION_SHARED_CONTROL_RESULT).apply {
                setPackage(BuildConfig.APPLICATION_ID)
                putExtra("nonce", nonce)
                putExtra("address", device.address)
                putExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE, encodeHuaweiDeviceRouteForBroadcast(route))
                if (stillCurrent() && response != null) putExtra("response", response)
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            })
        }
        if (operation == HuaweiSharedControlPolicy.CODEC_READ) {
            if (!route.isSupported || !stillCurrent()) return reply(null)
            return reply(currentA2dpCodec(context, device)?.encodeToByteArray())
        }
        val deadline = intent.getLongExtra("deadline_elapsed", -1L)
        val now = SystemClock.elapsedRealtime()
        val validDeadline = deadline > now && deadline - now <= 8_000L
        val pro = ProSetting.resolve(route, operation)
        if (pro != null) {
            if (!validDeadline || !stillCurrent()) return reply(null)
            val write = if (intent.hasExtra("pro_value")) {
                pro.write(intent.getIntExtra("pro_value", -1)) ?: return reply(null)
            } else null
            // Serialize the write and fresh readback with the system battery / ANC connection.
            HuaweiL2capAncController.requestRawPacketOnce(
                context, device, route, pro.query(), "original Pro $operation",
                keepSocket = true,
                discardBufferedInput = true,
                writeBeforeQuery = write,
                shouldWrite = { stillCurrent() && SystemClock.elapsedRealtime() < deadline },
                responseComplete = { pro.read(it) != null },
                onComplete = { if (!it) reply(null) },
                onResponse = { response -> reply(pro.read(response)?.let { byteArrayOf(it.toByte()) }) },
            )
            return
        }
        if (operation == HuaweiSharedControlPolicy.FREEBUDS7I_SPATIAL_SET) {
            val mode = FreeClip2SpatialAudioMode.fromExtraValue(
                intent.getStringExtra(HuaweiPodsAction.EXTRA_HUAWEI_SPATIAL_MODE),
            )
            if (route != HuaweiDeviceRoute.HUAWEI_FREEBUDS7I || mode == null || !validDeadline || !stillCurrent()) {
                return reply(null)
            }
            write7iSpatial(mode, deadline) { actual ->
                reply(actual?.let { byteArrayOf(it.protocolValue.toByte()) })
            }
            return
        }
        if (dispatchLowLatency(
                operation = operation,
                route = route,
                enabled = enabled.takeIf { intent.hasExtra("enabled") },
                writeLowLatency = writeLowLatency,
                writeLowLatencyVerified = writeLowLatencyVerified,
                stillCurrent = {
                    stillCurrent() &&
                        (operation != HuaweiSharedControlPolicy.LOW_LATENCY_SET_VERIFIED ||
                            (validDeadline && !replied.get() && SystemClock.elapsedRealtime() < deadline))
                },
                reply = ::reply,
            )
        ) return
        val query = HuaweiSharedControlPolicy.query(route, operation) ?: return reply(null)
        if (!stillCurrent()) return reply(null)
        fun readState() {
            if (!stillCurrent()) {
                reply(null)
                return
            }
            HuaweiL2capAncController.requestRawPacketOnce(
                context, device, route, query,
                description = "shared-control $operation",
                responseWindowMs = 1_500L,
                keepSocket = true,
                discardBufferedInput = route == HuaweiDeviceRoute.HUAWEI_FREEBUDS_NEO,
                shouldWrite = stillCurrent,
                responseComplete = {
                    HuaweiSharedControlPolicy.verifiedResponse(operation, it, presetId, enabled, name, gains)
                },
                onComplete = { if (!it) reply(null) },
                onResponse = { response ->
                    val confirmed = response.takeIf {
                        HuaweiSharedControlPolicy.verifiedResponse(operation, it, presetId, enabled, name, gains)
                    }
                    reply(confirmed)
                    if (confirmed != null && route == HuaweiDeviceRoute.HUAWEI_FREEBUDS6I &&
                        (operation == HuaweiSharedControlPolicy.EQ_PRESET ||
                            operation == HuaweiSharedControlPolicy.EQ_CUSTOM) && stillCurrent()
                    ) {
                        HuaweiEqualizerCodec.parseState(confirmed)?.let(onEqualizerConfirmed)
                    }
                },
            )
        }
        if (HuaweiSharedControlPolicy.isRead(operation)) {
            readState()
        } else {
            if (!stillCurrent() || ((operation == HuaweiSharedControlPolicy.QUALITY_SET ||
                    operation == HuaweiSharedControlPolicy.DUAL_SET) && !intent.hasExtra("enabled"))
            ) return reply(null)
            val packet = HuaweiSharedControlPolicy.write(route, operation, presetId, name, gains, enabled)
            if (packet == null) {
                reply(null)
                return
            }
            HuaweiL2capAncController.sendRawPacket(
                context, device, route, packet, "shared-control $operation", keepSocket = true,
                shouldWrite = stillCurrent,
            ) { success ->
                if (success) handler.postDelayed({ readState() }, 250L) else reply(null)
            }
        }
    }

    /** 与广播入口共用的操作分发；verified 操作绝不能落入写出即保存的旧 setter。 */
    internal fun dispatchLowLatency(
        operation: String,
        route: HuaweiDeviceRoute,
        enabled: Boolean?,
        writeLowLatency: (Boolean, (Boolean) -> Unit) -> Unit,
        writeLowLatencyVerified: (Boolean, () -> Boolean, (FreeClip2LowLatencyResult) -> Unit) -> Unit,
        stillCurrent: () -> Boolean,
        reply: (ByteArray?) -> Unit,
    ): Boolean {
        if (operation != HuaweiSharedControlPolicy.LOW_LATENCY_SET &&
            operation != HuaweiSharedControlPolicy.LOW_LATENCY_SET_VERIFIED
        ) return false
        if (enabled == null || !stillCurrent()) {
            reply(null)
            return true
        }
        if (operation == HuaweiSharedControlPolicy.LOW_LATENCY_SET_VERIFIED) {
            if (route != HuaweiDeviceRoute.HUAWEI_FREECLIP2) {
                reply(null)
            } else {
                writeLowLatencyVerified(enabled, stillCurrent) { result ->
                    if (!stillCurrent()) {
                        reply(null)
                    } else {
                        val state = when (result.state) {
                            false -> 0
                            true -> 1
                            null -> 2
                        }
                        // 两字节分别表示事务提交成功和耳机实际状态；未知状态不能成为成功。
                        reply(byteArrayOf(
                            (if (result.success && result.state == enabled) 1 else 0).toByte(),
                            state.toByte(),
                        ))
                    }
                }
            }
        } else if (!route.supportsLowLatencyControl) {
            reply(null)
        } else {
            writeLowLatency(enabled) { success ->
                reply(if (success && stillCurrent()) byteArrayOf(1) else null)
            }
        }
        return true
    }
}
