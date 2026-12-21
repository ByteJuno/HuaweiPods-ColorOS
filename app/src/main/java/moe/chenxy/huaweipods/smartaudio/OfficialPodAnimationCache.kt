package moe.chenxy.huaweipods.smartaudio

import android.content.Context
import android.content.SharedPreferences
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.abs
import moe.chenxy.huaweipods.config.PodImagePrefs
import moe.chenxy.huaweipods.pods.HuaweiDeviceInfoRoutePolicy
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute

internal sealed interface PodAnimationMediaSource {
    data class LocalFile(val file: File) : PodAnimationMediaSource
    data class ContentUri(val uri: Uri) : PodAnimationMediaSource
}

internal data class PodAnimationPlaylist(
    val opening: PodAnimationMediaSource,
    val loop: PodAnimationMediaSource?,
    val transparent: Boolean,
    val contentBounds: RectF = RectF(0f, 0f, 1f, 1f),
)

internal data class PodAnimationDescriptor(
    val modelId: String,
    val subModelId: String,
    val openingSlot: String,
    val loopSlot: String?,
    val transparent: Boolean,
    val contentBounds: RectF,
)

/** 动画与图片共用官方 ZIP 下载；按机型和配色保存，不在每次连接时访问网络。 */
internal object OfficialPodAnimationCache {
    private const val MARKER = "complete-v3"
    private const val FORMAT_MARKER = "format-v1"
    private const val FORMAT_TRANSPARENT = "transparent"
    private const val FORMAT_OPAQUE = "opaque"
    private val MODEL_ID_REGEX = Regex("^[0-9A-F]{6}$")
    private val SUB_MODEL_ID_REGEX = Regex("^[0-9A-F]{2}$")

    fun resolveIdentityForRoute(
        prefs: SharedPreferences,
        address: String,
        route: HuaweiDeviceRoute,
    ): SmartAudioResourceIdentity? {
        val preference = PodImagePrefs.find(prefs, address)
        val latest = PodImagePrefs.latestCloudIdentities(prefs).firstOrNull {
            it.address.equals(address, ignoreCase = true)
        }
        return SmartAudioResourceIdentityPolicy.normalize(
            address,
            latest?.modelId ?: preference?.cloudModelId,
            latest?.subModelId ?: preference?.cloudSubModelId,
        )?.takeIf {
            if (route == HuaweiDeviceRoute.HUAWEI_FREEBUDS3) it.modelId == "000027"
            else HuaweiDeviceInfoRoutePolicy.isCompatible(route, it.modelId)
        }
    }

    fun isReady(context: Context, identity: SmartAudioResourceIdentity): Boolean =
        manifest(directory(context, identity)) != null

    fun load(context: Context, identity: SmartAudioResourceIdentity, dark: Boolean): PodAnimationPlaylist? {
        val directory = directory(context, identity)
        val descriptor = loadDescriptor(context, identity, dark) ?: return null
        val files = manifest(directory) ?: return null
        val openingFile = files[descriptor.openingSlot] ?: return null
        val loopFile = descriptor.loopSlot?.let { files[it] }
        return PodAnimationPlaylist(
            opening = PodAnimationMediaSource.LocalFile(openingFile),
            loop = loopFile?.let(PodAnimationMediaSource::LocalFile),
            transparent = descriptor.transparent,
            contentBounds = descriptor.contentBounds,
        )
    }

    internal fun selectConnectedSlot(
        availableSlots: Set<String>,
        transparent: Boolean,
        dark: Boolean,
    ): String? {
        // 普通视频带背景，深色模式缺少配套素材时保留静态图，避免卡片出现白块。
        val candidates = when {
            dark && !transparent -> listOf("loop_dark", "opening_dark")
            dark -> listOf("loop_dark", "loop", "opening_dark", "opening")
            else -> listOf("loop", "opening")
        }
        return candidates.firstOrNull { it in availableSlots }
    }

    fun loadDescriptor(
        context: Context,
        identity: SmartAudioResourceIdentity,
        dark: Boolean,
    ): PodAnimationDescriptor? {
        val directory = directory(context, identity)
        val files = manifest(directory) ?: return null
        val transparent = OfficialPodAnimationPolicy.isTransparent(identity.modelId)
            ?: readDetectedFormat(directory)
            ?: return null
        // 已连接弹窗直接循环播官方回连旋转动画，避免与首次发现开盖视频硬切并消除开头空白帧。
        val slot = selectConnectedSlot(files.keys, transparent, dark) ?: return null
        val videoFile = files[slot] ?: return null
        val bounds = if (transparent) contentBounds(directory, listOf(videoFile))
        else RectF(0f, 0f, 1f, 1f)
        return PodAnimationDescriptor(
            modelId = identity.modelId,
            subModelId = identity.subModelId,
            openingSlot = slot,
            loopSlot = null,
            transparent = transparent,
            contentBounds = bounds,
        )
    }

    fun openVerifiedVideoFile(
        context: Context,
        modelId: String,
        subModelId: String,
        slot: String,
    ): File? {
        if (!MODEL_ID_REGEX.matches(modelId) || !SUB_MODEL_ID_REGEX.matches(subModelId)) return null
        if (slot !in OfficialSmartAudioArchive.animationNames) return null
        val rootDir = File(context.filesDir, "pod_animations").canonicalFile
        val directory = File(rootDir, "${modelId}_${subModelId}").canonicalFile
        if (directory.parentFile != rootDir) return null
        val files = manifest(directory) ?: return null
        val candidate = files[slot]?.canonicalFile ?: return null
        if (candidate.parentFile != directory || !candidate.isFile) return null
        return candidate
    }

    fun install(context: Context, identity: SmartAudioResourceIdentity, sources: Map<String, File>) {
        val directory = directory(context, identity)
        check(directory.mkdirs() || directory.isDirectory)
        val policyTransparent = OfficialPodAnimationPolicy.isTransparent(identity.modelId)
        val transparent = if (policyTransparent != null) {
            policyTransparent
        } else if (sources.isNotEmpty()) {
            detectFormat(sources).also { detected ->
                replaceAtomically(
                    File(directory, FORMAT_MARKER),
                    (if (detected) FORMAT_TRANSPARENT else FORMAT_OPAQUE).toByteArray(),
                )
            }
        } else {
            null
        }
        val installed = sources.mapNotNull { (name, source) ->
            if (name !in OfficialSmartAudioArchive.animationNames) return@mapNotNull null
            val resolvedTransparent = transparent ?: return@mapNotNull null
            if (!isPlayableVideo(source, resolvedTransparent)) return@mapNotNull null
            val target = File(directory, "$name.mp4")
            replaceAtomically(target, source.readBytes())
            "$name:${target.length()}"
        }
        // 有候选视频却解码失败时不缓存“无动画”，下次连接仍可重试。
        check(sources.isEmpty() || transparent == null || installed.isNotEmpty()) {
            "官方动画校验失败 model=${identity.modelId}/${identity.subModelId}"
        }
        // 空清单表示该官方资源包没有连接动画，避免反复下载同一 ZIP。
        replaceAtomically(File(directory, MARKER), installed.joinToString("\n").toByteArray())
    }

    /** 合并入场与循环画面的透明度边界，防止入场动作或开盖底边被裁切。 */
    private fun contentBounds(directory: File, videos: List<File>): RectF = runCatching {
        val signature = videos.joinToString(";") { "${it.name}:${it.length()}:${it.lastModified()}" }
        val cache = File(directory, "content-bounds-v3")
        val saved = cache.takeIf { it.isFile && it.length() < 512 }?.readLines()
        if (saved?.firstOrNull() == signature) {
            val values = saved.getOrNull(1)?.split(',')?.map(String::toFloat).orEmpty()
            if (values.size == 4 && values.all { it.isFinite() && it in 0f..1f } &&
                values[0] < values[2] && values[1] < values[3]) {
                return@runCatching RectF(values[0], values[1], values[2], values[3])
            }
        }
        val bounds = RectF(1f, 1f, 0f, 0f)
        videos.forEach { video ->
            MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(video.absolutePath)
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
                for (percent in listOf(15L, 35L, 55L, 75L, 95L)) {
                    val timeUs = duration * 10L * percent
                    val frame = retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, 320, 320)
                        ?: continue
                    try {
                        val half = frame.width / 2
                        if (half == 0) continue
                        val row = IntArray(half)
                        for (y in 0 until frame.height) {
                            frame.getPixels(row, 0, half, half, y, half, 1)
                            for (x in row.indices) {
                                if (((row[x] shr 16) and 0xFF) <= 16) continue
                                bounds.left = minOf(bounds.left, x.toFloat() / half)
                                bounds.right = maxOf(bounds.right, (x + 1f) / half)
                                bounds.top = minOf(bounds.top, y.toFloat() / frame.height)
                                bounds.bottom = maxOf(bounds.bottom, (y + 1f) / frame.height)
                            }
                        }
                    } finally { frame.recycle() }
                }
            }
        }
        check(!bounds.isEmpty)
        // 给运动边缘留余量；旧缓存本地计算即可，无需重新下载资源包。
        bounds.inset(-bounds.width() * 0.05f, -bounds.height() * 0.05f)
        bounds.intersect(0f, 0f, 1f, 1f)
        replaceAtomically(cache, "$signature\n${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}".toByteArray())
        bounds
    }.onFailure {
        Log.w("HuaweiPods-animation", "Animation bounds unavailable; using full frame", it)
    }.getOrDefault(RectF(0f, 0f, 1f, 1f))

    private fun directory(context: Context, identity: SmartAudioResourceIdentity): File {
        require(identity.modelId.matches(Regex("^[0-9A-F]{6}$")))
        require(identity.subModelId.matches(Regex("^[0-9A-F]{2}$")))
        return File(context.filesDir, "pod_animations/${identity.modelId}_${identity.subModelId}")
    }

    private fun manifest(directory: File): Map<String, File>? = runCatching {
        val marker = File(directory, MARKER).takeIf(File::isFile)
            ?: File(directory, "complete-v2").takeIf { it.isFile && it.length() > 0 }
            ?: File(directory, "complete-v1").takeIf { it.isFile && it.length() > 0 }
            ?: return null
        if (!marker.isFile || marker.length() > 1024) return null
        marker.readLines().filter(String::isNotBlank).associate { line ->
            val parts = line.split(':')
            require(parts.size == 2 && parts[0] in OfficialSmartAudioArchive.animationNames)
            val file = File(directory, "${parts[0]}.mp4")
            require(file.isFile && file.length() == parts[1].toLong() && file.length() > 0)
            parts[0] to file
        }
    }.getOrNull()

    private fun readDetectedFormat(directory: File): Boolean? = runCatching {
        val file = File(directory, FORMAT_MARKER).takeIf { it.isFile && it.length() in 1..32 }
            ?: return@runCatching null
        when (file.readText().trim()) {
            FORMAT_TRANSPARENT -> true
            FORMAT_OPAQUE -> false
            else -> null
        }
    }.getOrNull()

    private fun detectFormat(sources: Map<String, File>): Boolean {
        if ("opening_dark" in sources || "loop_dark" in sources) return false
        val sample = sources["opening"] ?: sources["loop"] ?: sources.values.firstOrNull() ?: return false
        return runCatching {
            MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(sample.absolutePath)
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 0
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 0
                if (width <= 0 || height <= 0 || width % 2 != 0 || width * 2 < height * 3) {
                    return@runCatching false
                }
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
                val frame = retriever.getScaledFrameAtTime(duration * 500L, MediaMetadataRetriever.OPTION_CLOSEST, 320, 320)
                    ?: return@runCatching false
                try {
                    val half = frame.width / 2
                    if (half <= 0 || frame.height <= 0) return@runCatching false
                    val row = IntArray(half)
                    var grayPixels = 0L
                    var totalPixels = 0L
                    for (y in 0 until frame.height) {
                        frame.getPixels(row, 0, half, half, y, half, 1)
                        for (pixel in row) {
                            val r = (pixel shr 16) and 0xFF
                            val g = (pixel shr 8) and 0xFF
                            val b = pixel and 0xFF
                            if (abs(r - g) <= 24 && abs(g - b) <= 24) grayPixels++
                            totalPixels++
                        }
                    }
                    totalPixels > 0L && grayPixels * 10L >= totalPixels * 9L
                } finally {
                    frame.recycle()
                }
            }
        }.getOrDefault(false)
    }

    private fun isPlayableVideo(file: File, transparent: Boolean): Boolean = runCatching {
        MediaMetadataRetriever().use { retriever ->
            retriever.setDataSource(file.absolutePath)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 0
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0
            // overlap 视频左半为颜色、右半为透明度。
            width in 2..4096 && (!transparent || width % 2 == 0) && height in 1..2048 && duration in 1..30_000
        }
    }.getOrDefault(false)

    private fun replaceAtomically(target: File, bytes: ByteArray) {
        val temporary = Files.createTempFile(target.parentFile!!.toPath(), ".animation-", ".tmp")
        try {
            Files.write(temporary, bytes)
            Files.move(temporary, target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
