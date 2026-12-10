package moe.chenxy.huaweipods.hook

import android.content.Context
import android.content.pm.PackageManager
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import moe.chenxy.huaweipods.config.EarphonePref
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.isSupported

internal object ColorOsWidgetIconSpec {
    const val HOST_IMAGE_DIR = "device_image"
    const val FILE_PREFIX = "huaweipods_card_"

    private val ADDRESS_PATTERN = Regex("(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
    private val FILE_PATTERN = Regex("^huaweipods_card_([0-9a-f]{12})_([a-z0-9_]+)_([0-9a-f]{8})\\.png$")
    private val HEX_8_PATTERN = Regex("^[0-9a-f]{8}$")

    data class ParsedFileName(
        val address: String,
        val route: HuaweiDeviceRoute,
        val revisionHex: String,
    )

    fun revisionTag(buildId: String, record: EarphonePref?): String {
        val payload = listOf(
            buildId,
            record?.imageRevision?.toString().orEmpty(),
            record?.boxImagePath.orEmpty(),
            record?.cloudBoxImagePath.orEmpty(),
            record?.cloudModelId.orEmpty(),
            record?.cloudSubModelId.orEmpty(),
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    fun fileName(address: String, route: HuaweiDeviceRoute, revisionTag: String): String {
        require(ADDRESS_PATTERN.matches(address)) { "Invalid Bluetooth address: $address" }
        require(route.isSupported) { "Unsupported route: $route" }
        val macHex = address.replace(":", "").lowercase(Locale.ROOT)
        val normalizedRev = normalizeRevisionHex(revisionTag)
        return "${FILE_PREFIX}${macHex}_${route.name.lowercase(Locale.ROOT)}_${normalizedRev}.png"
    }

    fun parseFileName(fileName: String?): ParsedFileName? {
        if (fileName.isNullOrBlank()) return null
        val match = FILE_PATTERN.matchEntire(fileName) ?: return null
        val macHex = match.groupValues[1]
        val routeRaw = match.groupValues[2]
        val revHex = match.groupValues[3]
        val route = HuaweiDeviceRoute.entries.firstOrNull {
            it.isSupported && it.name.lowercase(Locale.ROOT) == routeRaw
        } ?: return null
        val address = macHex.chunked(2).joinToString(":").uppercase(Locale.ROOT)
        return ParsedFileName(address = address, route = route, revisionHex = revHex)
    }

    fun isSeededFileName(fileName: String?): Boolean = parseFileName(fileName) != null

    fun buildHostQuickAppUri(authority: String, fileName: String): String =
        "content://$authority/$fileName"

    fun extractCandidateHostAuthority(uri: String?, moduleAuthority: String): String? {
        if (uri.isNullOrBlank()) return null
        val trimmed = uri.trim()
        if (!trimmed.startsWith("content://", ignoreCase = true)) return null
        val rest = trimmed.substring("content://".length)
        val slash = rest.indexOf('/')
        val authority = (if (slash >= 0) rest.substring(0, slash) else rest).trim()
        if (authority.isEmpty()) return null
        if (authority.equals(moduleAuthority, ignoreCase = true)) return null
        if (authority.contains("fileprovider", ignoreCase = true)) return null
        return authority
    }

    fun isModuleIconUri(uri: String?, moduleAuthority: String): Boolean {
        if (uri.isNullOrBlank()) return false
        val trimmed = uri.trim()
        if (trimmed.startsWith("content://$moduleAuthority/", ignoreCase = true)) return true
        val noQuery = trimmed.substringBefore('?').substringBefore('#')
        val lastSegment = noQuery.substringAfterLast('/', missingDelimiterValue = "")
        return isSeededFileName(lastSegment)
    }

    fun detectImageMimeType(header: ByteArray, length: Int): String {
        if (length >= 12 &&
            header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() &&
            header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() &&
            header[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }
        if (length >= 4 &&
            (header[0].toInt() and 0xFF) == 0x89 &&
            header[1] == 'P'.code.toByte() &&
            header[2] == 'N'.code.toByte() &&
            header[3] == 'G'.code.toByte()
        ) {
            return "image/png"
        }
        if (length >= 3 &&
            (header[0].toInt() and 0xFF) == 0xFF &&
            (header[1].toInt() and 0xFF) == 0xD8 &&
            (header[2].toInt() and 0xFF) == 0xFF
        ) {
            return "image/jpeg"
        }
        return "image/png"
    }

    internal fun macHex(address: String): String =
        address.replace(":", "").lowercase(Locale.ROOT)

    private fun normalizeRevisionHex(revisionTag: String): String {
        val lower = revisionTag.lowercase(Locale.ROOT)
        if (HEX_8_PATTERN.matches(lower)) return lower
        val digest = MessageDigest.getInstance("SHA-256").digest(revisionTag.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
}

internal class ColorOsWidgetIconCache {
    private val lock = Any()
    private val failureBackoffUntil = ConcurrentHashMap<String, Long>()
    private val fallbackRetryAt = ConcurrentHashMap<String, Long>()

    fun existingFile(cacheDir: File, fileName: String): File? {
        val file = File(File(cacheDir, ColorOsWidgetIconSpec.HOST_IMAGE_DIR), fileName)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    fun shouldUpgradeFallback(fileName: String, hasCustomOrCloudImage: Boolean, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!hasCustomOrCloudImage) return false
        val retryAt = fallbackRetryAt[fileName] ?: return false
        return nowMs >= retryAt
    }

    fun ensureSeeded(
        cacheDir: File,
        address: String,
        route: HuaweiDeviceRoute,
        fileName: String,
        hasCustomOrCloudImage: Boolean,
        openPrimary: () -> InputStream?,
        openFallback: () -> InputStream?,
        nowMs: Long = System.currentTimeMillis(),
    ): File? = synchronized(lock) {
        val parsed = ColorOsWidgetIconSpec.parseFileName(fileName)
        if (parsed == null || !parsed.address.equals(address, ignoreCase = true) || parsed.route != route) {
            return@synchronized null
        }
        val dir = File(cacheDir, ColorOsWidgetIconSpec.HOST_IMAGE_DIR)
        val target = File(dir, fileName)
        val exists = target.isFile && target.length() > 0L
        if (exists && !shouldUpgradeFallback(fileName, hasCustomOrCloudImage, nowMs)) {
            return@synchronized target
        }

        val backoffUntil = failureBackoffUntil[fileName] ?: 0L
        if (!exists && nowMs < backoffUntil) {
            return@synchronized null
        }

        var usedFallbackOnly = false
        var stream: InputStream? = runCatching { openPrimary() }.getOrNull()
        if (stream == null) {
            usedFallbackOnly = true
            stream = runCatching { openFallback() }.getOrNull()
        }
        if (stream == null) {
            if (!exists) {
                failureBackoffUntil[fileName] = nowMs + FAILURE_BACKOFF_MS
                return@synchronized null
            }
            if (hasCustomOrCloudImage) {
                fallbackRetryAt[fileName] = nowMs + FALLBACK_RETRY_MS
            }
            return@synchronized target
        }

        if (!dir.isDirectory && !dir.mkdirs()) {
            runCatching { stream.close() }
            if (!exists) failureBackoffUntil[fileName] = nowMs + FAILURE_BACKOFF_MS
            return@synchronized if (exists) target else null
        }

        val tmp = File(dir, "$fileName.tmp")
        var copiedBytes = 0L
        try {
            stream.use { input ->
                tmp.outputStream().use { output ->
                    copiedBytes = input.copyTo(output)
                }
            }
            if (copiedBytes <= 0L) {
                if (!exists) failureBackoffUntil[fileName] = nowMs + FAILURE_BACKOFF_MS
                return@synchronized if (exists) target else null
            }
            if (!tmp.renameTo(target)) {
                tmp.inputStream().use { input ->
                    target.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
            if (!target.isFile || target.length() <= 0L) {
                if (!exists) failureBackoffUntil[fileName] = nowMs + FAILURE_BACKOFF_MS
                return@synchronized null
            }
            failureBackoffUntil.remove(fileName)
            if (usedFallbackOnly && hasCustomOrCloudImage) {
                fallbackRetryAt[fileName] = nowMs + FALLBACK_RETRY_MS
            } else {
                fallbackRetryAt.remove(fileName)
            }
            cleanupOldRevisions(dir, address, fileName)
            return@synchronized target
        } catch (_: Throwable) {
            if (!exists) failureBackoffUntil[fileName] = nowMs + FAILURE_BACKOFF_MS
            return@synchronized if (exists) target else null
        } finally {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
        }
    }

    fun clear() {
        failureBackoffUntil.clear()
        fallbackRetryAt.clear()
    }

    private fun cleanupOldRevisions(dir: File, address: String, currentFileName: String) {
        val prefix = "${ColorOsWidgetIconSpec.FILE_PREFIX}${ColorOsWidgetIconSpec.macHex(address)}_"
        val files = dir.listFiles() ?: return
        files.forEach { file ->
            val name = file.name
            if (name != currentFileName && name.startsWith(prefix) && name.endsWith(".png")) {
                runCatching { file.delete() }
            }
        }
    }

    companion object {
        private const val FAILURE_BACKOFF_MS = 5_000L
        private const val FALLBACK_RETRY_MS = 30_000L
    }
}

internal class ColorOsHostQuickAppAuthorityResolver {
    private val lock = Any()
    private val cachedAuthority = AtomicReference<String?>(null)
    private val scannedPackage = AtomicBoolean(false)

    fun resolve(context: Context, observedHostUri: String?, moduleAuthority: String): String? {
        cachedAuthority.get()?.let { return it }
        val candidate = ColorOsWidgetIconSpec.extractCandidateHostAuthority(observedHostUri, moduleAuthority)
        if (candidate != null && isExportedHostProvider(context, candidate)) {
            cachedAuthority.compareAndSet(null, candidate)
            return candidate
        }
        if (scannedPackage.get()) return cachedAuthority.get()
        synchronized(lock) {
            cachedAuthority.get()?.let { return it }
            if (scannedPackage.get()) return cachedAuthority.get()
            scannedPackage.set(true)
            val discovered = discoverFromPackageProviders(context)
            if (discovered != null) {
                cachedAuthority.set(discovered)
            }
            return discovered
        }
    }

    fun clear() {
        cachedAuthority.set(null)
        scannedPackage.set(false)
    }

    private fun isExportedHostProvider(context: Context, authority: String): Boolean = runCatching {
        val info = context.packageManager.resolveContentProvider(authority, 0) ?: return@runCatching false
        info.exported && info.packageName == context.packageName
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun discoverFromPackageProviders(context: Context): String? = runCatching {
        val pkgInfo = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PROVIDERS)
        val providers = pkgInfo.providers ?: return@runCatching null
        for (provider in providers) {
            if (!provider.exported) continue
            val rawAuth = provider.authority ?: continue
            val nameMatches = provider.name?.let {
                it.contains("DeviceQuickAppCardWidgetProvider", ignoreCase = true) ||
                    it.contains("QuickAppCard", ignoreCase = true)
            } == true
            val authorities = rawAuth.split(';').map { it.trim() }.filter { it.isNotEmpty() }
            for (auth in authorities) {
                if (auth.contains("fileprovider", ignoreCase = true)) continue
                if (auth.contains("quickappcards", ignoreCase = true) || nameMatches) {
                    return@runCatching auth
                }
            }
        }
        null
    }.getOrNull()
}
