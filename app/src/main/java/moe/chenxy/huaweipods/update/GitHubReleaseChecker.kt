package moe.chenxy.huaweipods.update

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

data class GitHubRelease(
    val tag: String,
    val versionCode: Long,
    val versionName: String,
    val releaseUrl: String,
    val changelog: String,
    val apkDownloadUrl: String? = null,
    val apkAssetName: String? = null,
    val apkSizeBytes: Long = 0L,
    val isPrerelease: Boolean = false,
    val publishedAt: String = "",
)

sealed interface UpdateCheckResult {
    data class Available(val release: GitHubRelease) : UpdateCheckResult

    data class UpToDate(val latest: GitHubRelease) : UpdateCheckResult

    data class Failure(
        val message: String,
        val statusCode: Int? = null,
    ) : UpdateCheckResult
}

internal data class ReleaseTag(
    val versionCode: Long,
    val versionName: String,
)

object GitHubReleaseChecker {
    const val LATEST_RELEASE_API =
        "https://api.github.com/repos/ByteJuno/HuaweiPods-ColorOS/releases/latest"
    const val RELEASES_LIST_API =
        "https://api.github.com/repos/ByteJuno/HuaweiPods-ColorOS/releases?per_page=20"
    const val LATEST_RELEASE_PAGE =
        "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/latest"

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val MAX_RESPONSE_CHARS = 1_048_576
    internal const val MAX_CHANGELOG_CHARS = 32_768
    // 2026-10 账号由 Artifical0 改名为 ByteJuno；旧路径仍可能出现在缓存的待更新记录里。
    private val RELEASE_PATH_PREFIXES = listOf(
        "/ByteJuno/HuaweiPods-ColorOS/releases/",
        "/Artifical0/HuaweiPods-ColorOS/releases/",
    )
    private val RELEASE_DOWNLOAD_PATH_PREFIXES = listOf(
        "/ByteJuno/HuaweiPods-ColorOS/releases/download/",
        "/Artifical0/HuaweiPods-ColorOS/releases/download/",
    )
    private val TRUSTED_APK_REDIRECT_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun check(
        currentVersionCode: Long,
        currentVersionName: String,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        checkBlocking(currentVersionCode, currentVersionName)
    }

    suspend fun fetchReleaseHistory(
        currentVersionName: String,
    ): Result<List<GitHubRelease>> = withContext(Dispatchers.IO) {
        val userAgent = "HuaweiPods/${currentVersionName.ifBlank { "unknown" }}"
        requestReleaseHistoryFromApi(userAgent)
    }

    internal fun parseTag(tag: String): ReleaseTag? {
        val match = TAG_PATTERN.matchEntire(tag.trim()) ?: return null
        val versionCode = match.groupValues[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
        val versionName = match.groupValues[2].trim()
        if (!VERSION_NAME_PATTERN.matches(versionName)) return null
        return ReleaseTag(versionCode = versionCode, versionName = versionName)
    }

    internal fun isNewer(
        remote: ReleaseTag,
        currentVersionCode: Long,
    ): Boolean = remote.versionCode > currentVersionCode

    internal fun parseReleaseResponse(payload: String): Result<GitHubRelease> = runCatching {
        val response = json.decodeFromString(GitHubReleaseResponse.serializer(), payload)
        toGitHubRelease(response).getOrThrow()
    }

    internal fun parseReleaseListResponse(payload: String): Result<List<GitHubRelease>> = runCatching {
        val responses = json.decodeFromString(
            ListSerializer(GitHubReleaseResponse.serializer()),
            payload,
        )
        responses.asSequence()
            .filterNot { it.draft }
            .mapNotNull { toGitHubRelease(it).getOrNull() }
            .sortedByDescending { it.versionCode }
            .toList()
    }

    private fun toGitHubRelease(response: GitHubReleaseResponse): Result<GitHubRelease> = runCatching {
        val tag = response.tagName.trim()
        val releaseTag = requireNotNull(parseTag(tag)) { "Invalid release tag: $tag" }
        val releaseUrl = response.htmlUrl.trim()
        require(isTrustedReleaseUrl(releaseUrl)) { "Untrusted GitHub release URL" }

        val trustedApkAssets = response.assets.filter { asset ->
            asset.name.trim().endsWith(".apk", ignoreCase = true) &&
                isTrustedApkDownloadUrl(asset.browserDownloadUrl.trim())
        }
        val selectedAsset = trustedApkAssets.firstOrNull {
            it.name.trim().endsWith("-release.apk", ignoreCase = true)
        } ?: trustedApkAssets.firstOrNull()

        GitHubRelease(
            tag = tag,
            versionCode = releaseTag.versionCode,
            versionName = releaseTag.versionName,
            releaseUrl = releaseUrl,
            changelog = response.body.orEmpty().take(MAX_CHANGELOG_CHARS),
            apkDownloadUrl = selectedAsset?.browserDownloadUrl?.trim(),
            apkAssetName = selectedAsset?.name?.trim()?.takeIf { it.isNotEmpty() },
            apkSizeBytes = selectedAsset?.size?.coerceAtLeast(0L) ?: 0L,
            isPrerelease = response.prerelease,
            publishedAt = response.publishedAt.orEmpty().trim(),
        )
    }

    /**
     * GitHub's public /releases/latest page redirects to the latest release tag. This provides a
     * small fallback for networks where github.com works but api.github.com is unavailable.
     */
    internal fun parseLatestReleaseRedirect(location: String): Result<GitHubRelease> = runCatching {
        val releaseUrl = location.trim()
        require(isTrustedReleaseUrl(releaseUrl)) { "Untrusted GitHub release redirect" }

        val uri = URI(releaseUrl)
        require(uri.query == null && uri.fragment == null) { "Unexpected release redirect suffix" }
        val path = uri.path
        val tagPrefix = RELEASE_PATH_PREFIXES.map { "${it}tag/" }
            .firstOrNull { path.startsWith(it, ignoreCase = true) }
        require(tagPrefix != null) {
            "Invalid GitHub release redirect"
        }
        val tag = path.substring(tagPrefix.length)
        require(tag.isNotBlank() && tag == tag.trim() && '/' !in tag) {
            "Invalid GitHub release tag"
        }
        val releaseTag = requireNotNull(parseTag(tag)) { "Invalid release tag: $tag" }

        GitHubRelease(
            tag = tag,
            versionCode = releaseTag.versionCode,
            versionName = releaseTag.versionName,
            releaseUrl = releaseUrl,
            changelog = "",
        )
    }

    internal fun isTrustedReleaseUrl(value: String): Boolean {
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.host.equals("github.com", ignoreCase = true)) return false
        if (uri.port != -1 || uri.userInfo != null) return false
        return RELEASE_PATH_PREFIXES.any { uri.path.startsWith(it, ignoreCase = true) }
    }

    internal fun isTrustedApkDownloadUrl(value: String): Boolean {
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.host.equals("github.com", ignoreCase = true)) return false
        if (uri.port != -1 || uri.userInfo != null) return false
        val path = uri.path ?: return false
        return RELEASE_DOWNLOAD_PATH_PREFIXES.any { path.startsWith(it, ignoreCase = true) } &&
            path.endsWith(".apk", ignoreCase = true)
    }

    internal fun isTrustedApkRedirectUrl(value: String): Boolean {
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.port != -1 || uri.userInfo != null) return false
        val host = uri.host?.lowercase() ?: return false
        return host in TRUSTED_APK_REDIRECT_HOSTS
    }

    private fun checkBlocking(
        currentVersionCode: Long,
        currentVersionName: String,
    ): UpdateCheckResult {
        val userAgent = "HuaweiPods/${currentVersionName.ifBlank { "unknown" }}"
        val apiResult = requestLatestReleaseFromApi(userAgent)
        val release = apiResult.getOrElse { apiError ->
            return requestLatestReleaseFromPage(userAgent).fold(
                onSuccess = { fallbackRelease ->
                    classify(fallbackRelease, currentVersionCode)
                },
                onFailure = { pageError ->
                    UpdateCheckResult.Failure(
                        message = buildString {
                            append(apiError.safeMessage("GitHub API request failed"))
                            append("; ")
                            append(pageError.safeMessage("GitHub release page request failed"))
                        },
                        statusCode = (apiError as? GitHubHttpStatusException)?.statusCode
                            ?: (pageError as? GitHubHttpStatusException)?.statusCode,
                    )
                },
            )
        }
        return classify(release, currentVersionCode)
    }

    private fun requestLatestReleaseFromApi(userAgent: String): Result<GitHubRelease> = runCatching {
        val connection = openConnection(LATEST_RELEASE_API, userAgent).apply {
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val statusCode = connection.responseCode
            if (statusCode != HttpURLConnection.HTTP_OK) {
                throw GitHubHttpStatusException("GitHub API", statusCode)
            }
            parseReleaseResponse(readLimitedResponse(connection)).getOrThrow()
        } finally {
            connection.disconnect()
        }
    }

    private fun requestReleaseHistoryFromApi(userAgent: String): Result<List<GitHubRelease>> = runCatching {
        val connection = openConnection(RELEASES_LIST_API, userAgent).apply {
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val statusCode = connection.responseCode
            if (statusCode != HttpURLConnection.HTTP_OK) {
                throw GitHubHttpStatusException("GitHub API", statusCode)
            }
            parseReleaseListResponse(readLimitedResponse(connection)).getOrThrow()
        } finally {
            connection.disconnect()
        }
    }

    private fun requestLatestReleaseFromPage(userAgent: String): Result<GitHubRelease> = runCatching {
        val connection = openConnection(LATEST_RELEASE_PAGE, userAgent)
        try {
            val statusCode = connection.responseCode
            if (statusCode !in REDIRECT_STATUS_CODES) {
                throw GitHubHttpStatusException("GitHub release page", statusCode)
            }
            val location = connection.getHeaderField("Location").orEmpty()
            parseLatestReleaseRedirect(location).getOrThrow()
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String, userAgent: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", userAgent)
        }

    private fun readLimitedResponse(connection: HttpURLConnection): String =
        connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            buildString {
                val buffer = CharArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (length + count > MAX_RESPONSE_CHARS) {
                        throw IOException("GitHub release response is too large")
                    }
                    append(buffer, 0, count)
                }
            }
        }

    private fun classify(release: GitHubRelease, currentVersionCode: Long): UpdateCheckResult =
        if (isNewer(ReleaseTag(release.versionCode, release.versionName), currentVersionCode)) {
            UpdateCheckResult.Available(release)
        } else {
            UpdateCheckResult.UpToDate(release)
        }

    private fun Throwable.safeMessage(fallback: String): String =
        message?.takeIf { it.isNotBlank() } ?: fallback

    private val TAG_PATTERN = Regex("^(\\d+)-(.+)$")
    private val VERSION_NAME_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._+\\-]*$")
    private val REDIRECT_STATUS_CODES = setOf(
        HttpURLConnection.HTTP_MOVED_PERM,
        HttpURLConnection.HTTP_MOVED_TEMP,
        HttpURLConnection.HTTP_SEE_OTHER,
        307,
        308,
    )
}

private class GitHubHttpStatusException(
    endpoint: String,
    val statusCode: Int,
) : IOException("$endpoint returned HTTP $statusCode")

@Serializable
private data class GitHubReleaseAssetResponse(
    val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val size: Long = 0L,
)

@Serializable
private data class GitHubReleaseResponse(
    @SerialName("tag_name") val tagName: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    val body: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    @SerialName("published_at") val publishedAt: String? = null,
    val assets: List<GitHubReleaseAssetResponse> = emptyList(),
)
