package moe.chenxy.huaweipods.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

sealed interface UpdateDownloadState {
    data object Idle : UpdateDownloadState

    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : UpdateDownloadState

    data class Downloaded(
        val file: File,
        val needsPermission: Boolean = false,
    ) : UpdateDownloadState

    data class Failed(val message: String) : UpdateDownloadState
}

enum class InstallLaunchResult {
    LAUNCHED,
    NEEDS_INSTALL_PERMISSION,
    FAILED,
}

object AppUpdateInstaller {
    private const val UPDATES_DIR_NAME = "updates"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_APK_BYTES = 128L * 1024L * 1024L
    private const val PROGRESS_MIN_BYTES = 64L * 1024L
    private const val PROGRESS_MIN_INTERVAL_MS = 100L

    private val SAFE_FILE_NAME_REGEX = Regex("[^A-Za-z0-9._-]")
    private val REDIRECT_STATUS_CODES = setOf(
        HttpURLConnection.HTTP_MOVED_PERM,
        HttpURLConnection.HTTP_MOVED_TEMP,
        HttpURLConnection.HTTP_SEE_OTHER,
        307,
        308,
    )

    suspend fun downloadReleaseApk(
        context: Context,
        release: GitHubRelease,
        currentVersionName: String,
        onProgress: (Long, Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val initialUrl = release.apkDownloadUrl?.trim().orEmpty()
            require(GitHubReleaseChecker.isTrustedApkDownloadUrl(initialUrl)) {
                "Untrusted APK download URL"
            }

            val updatesDir = File(context.cacheDir, UPDATES_DIR_NAME).apply {
                if (!exists()) mkdirs()
                listFiles()?.forEach { existing ->
                    if (existing.isFile) existing.delete()
                }
            }
            val safeName = sanitizeApkFileName(
                release.apkAssetName ?: "HuaweiPods-ColorOS-${release.versionName}-release.apk",
            )
            val targetFile = File(updatesDir, safeName)
            val partFile = File(updatesDir, "$safeName.part")
            if (partFile.exists()) partFile.delete()

            val userAgent = "HuaweiPods/${currentVersionName.ifBlank { "unknown" }}"
            val connection = openTrustedApkConnection(initialUrl, userAgent)
            try {
                val contentLength = connection.contentLengthLong.takeIf { it > 0L }
                    ?: release.apkSizeBytes.takeIf { it > 0L }
                    ?: -1L
                if (contentLength > MAX_APK_BYTES) {
                    throw IOException("APK exceeds maximum size limit")
                }

                withContext(Dispatchers.Main) {
                    onProgress(0L, contentLength)
                }
                var downloaded = 0L
                var lastReportBytes = 0L
                var lastReportAtMs = SystemClock.elapsedRealtime()

                connection.inputStream.use { input ->
                    partFile.outputStream().buffered().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            downloaded += count
                            if (downloaded > MAX_APK_BYTES) {
                                throw IOException("APK download exceeded size limit")
                            }
                            output.write(buffer, 0, count)

                            val nowMs = SystemClock.elapsedRealtime()
                            if (downloaded - lastReportBytes >= PROGRESS_MIN_BYTES ||
                                nowMs - lastReportAtMs >= PROGRESS_MIN_INTERVAL_MS
                            ) {
                                lastReportBytes = downloaded
                                lastReportAtMs = nowMs
                                withContext(Dispatchers.Main) {
                                    onProgress(downloaded, contentLength)
                                }
                            }
                        }
                        output.flush()
                    }
                }

                withContext(Dispatchers.Main) {
                    onProgress(downloaded, contentLength.takeIf { it > 0L } ?: downloaded)
                }
                validateDownloadedApk(context, partFile)
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    throw IOException("Failed to finalize downloaded APK")
                }
                targetFile
            } catch (error: Throwable) {
                partFile.delete()
                throw error
            } finally {
                connection.disconnect()
            }
        }
    }

    fun installDownloadedApk(
        context: Context,
        apkFile: File,
    ): InstallLaunchResult {
        if (!apkFile.isFile) return InstallLaunchResult.FAILED
        if (!context.packageManager.canRequestPackageInstalls()) {
            val permissionIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.fromParts("package", context.packageName, null),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return if (runCatching { context.startActivity(permissionIntent) }.isSuccess) {
                InstallLaunchResult.NEEDS_INSTALL_PERMISSION
            } else {
                InstallLaunchResult.FAILED
            }
        }

        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
            InstallLaunchResult.LAUNCHED
        }.getOrElse {
            InstallLaunchResult.FAILED
        }
    }

    private fun openTrustedApkConnection(
        initialUrl: String,
        userAgent: String,
    ): HttpURLConnection {
        var currentUrl = initialUrl
        for (attempt in 0..MAX_REDIRECTS) {
            val connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream")
            }
            val statusCode = connection.responseCode
            if (statusCode == HttpURLConnection.HTTP_OK) {
                return connection
            }
            if (statusCode in REDIRECT_STATUS_CODES && attempt < MAX_REDIRECTS) {
                val location = connection.getHeaderField("Location")?.trim().orEmpty()
                connection.disconnect()
                val resolved = runCatching { URI(currentUrl).resolve(location).toString() }
                    .getOrElse { throw IOException("Invalid APK redirect URI") }
                if (!GitHubReleaseChecker.isTrustedApkRedirectUrl(resolved)) {
                    throw IOException("Untrusted APK redirect target")
                }
                currentUrl = resolved
                continue
            }
            connection.disconnect()
            throw IOException("APK download failed with HTTP $statusCode")
        }
        throw IOException("Too many redirects while downloading APK")
    }

    private fun validateDownloadedApk(context: Context, apkFile: File) {
        if (!apkFile.isFile || apkFile.length() < 4L) {
            throw IOException("Downloaded APK is empty")
        }
        val header = ByteArray(4)
        apkFile.inputStream().use { input ->
            if (input.read(header) != 4 ||
                header[0] != 0x50.toByte() ||
                header[1] != 0x4B.toByte() ||
                header[2] != 0x03.toByte() ||
                header[3] != 0x04.toByte()
            ) {
                throw IOException("Downloaded file is not a valid APK archive")
            }
        }
        val archiveInfo = context.packageManager.getPackageArchiveInfo(
            apkFile.absolutePath,
            PackageManager.PackageInfoFlags.of(0),
        ) ?: throw IOException("Unable to parse downloaded APK package metadata")
        if (archiveInfo.packageName != context.packageName) {
            throw IOException("Downloaded APK package mismatch: ${archiveInfo.packageName}")
        }
    }

    private fun sanitizeApkFileName(rawName: String): String {
        val cleaned = rawName.substringAfterLast('/').substringAfterLast('\\')
            .replace(SAFE_FILE_NAME_REGEX, "_")
            .ifBlank { "HuaweiPods-ColorOS-update.apk" }
        return if (cleaned.endsWith(".apk", ignoreCase = true)) cleaned else "$cleaned.apk"
    }
}
