package moe.chenxy.huaweipods.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseCheckerTest {
    @Test
    fun `parses HuaweiPods version code and version name tag`() {
        assertEquals(
            ReleaseTag(versionCode = 4L, versionName = "1.2.0"),
            GitHubReleaseChecker.parseTag("4-1.2.0"),
        )
        assertEquals(
            ReleaseTag(versionCode = 12L, versionName = "2.0.0-beta.1"),
            GitHubReleaseChecker.parseTag("12-2.0.0-beta.1"),
        )
    }

    @Test
    fun `rejects legacy and malformed release tags`() {
        listOf(
            "v1.2.0",
            "1.2.0",
            "0-1.0.0",
            "4-",
            "4-1.2.0 beta",
            "not-a-release",
        ).forEach { tag ->
            assertEquals(tag, null, GitHubReleaseChecker.parseTag(tag))
        }
    }

    @Test
    fun `uses Android version code as update ordering`() {
        val remote = ReleaseTag(versionCode = 4L, versionName = "1.2.0")

        assertTrue(GitHubReleaseChecker.isNewer(remote, currentVersionCode = 3L))
        assertFalse(GitHubReleaseChecker.isNewer(remote, currentVersionCode = 4L))
        assertFalse(GitHubReleaseChecker.isNewer(remote, currentVersionCode = 5L))
    }

    @Test
    fun `parses trusted latest release response`() {
        val result = GitHubReleaseChecker.parseReleaseResponse(
            """
            {
              "tag_name": "4-1.2.0",
              "html_url": "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/4-1.2.0",
              "body": "Battery fixes and model integration",
              "ignored": true
            }
            """.trimIndent(),
        )

        assertTrue(result.isSuccess)
        assertEquals(
            GitHubRelease(
                tag = "4-1.2.0",
                versionCode = 4L,
                versionName = "1.2.0",
                releaseUrl = "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/4-1.2.0",
                changelog = "Battery fixes and model integration",
            ),
            result.getOrNull(),
        )
    }

    @Test
    fun `accepts only HTTPS release pages from the HuaweiPods GitHub repository`() {
        assertTrue(
            GitHubReleaseChecker.isTrustedReleaseUrl(
                "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/4-1.2.0",
            ),
        )

        listOf(
            "http://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/4-1.2.0",
            "https://github.com.evil.example/ByteJuno/HuaweiPods-ColorOS/releases/tag/4-1.2.0",
            "https://github.com/other/HuaweiPods/releases/tag/4-1.2.0",
            "https://github.com/ByteJuno/HuaweiPods-ColorOS/issues",
            "https://user@github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/4-1.2.0",
            "https://github.com:444/ByteJuno/HuaweiPods-ColorOS/releases/tag/4-1.2.0",
        ).forEach { url ->
            assertFalse(url, GitHubReleaseChecker.isTrustedReleaseUrl(url))
        }
    }

    @Test
    fun `still trusts release pages under the previous account name`() {
        assertTrue(
            GitHubReleaseChecker.isTrustedReleaseUrl(
                "https://github.com/Artifical0/HuaweiPods-ColorOS/releases/tag/4-1.2.0",
            ),
        )
        assertEquals(
            "6-1.3.1",
            GitHubReleaseChecker.parseLatestReleaseRedirect(
                "https://github.com/Artifical0/HuaweiPods-ColorOS/releases/tag/6-1.3.1",
            ).getOrNull()?.tag,
        )
    }

    @Test
    fun `parses trusted latest release redirect without release notes`() {
        val result = GitHubReleaseChecker.parseLatestReleaseRedirect(
            "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/6-1.3.1",
        )

        assertEquals(
            GitHubRelease(
                tag = "6-1.3.1",
                versionCode = 6L,
                versionName = "1.3.1",
                releaseUrl = "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/6-1.3.1",
                changelog = "",
            ),
            result.getOrNull(),
        )
    }

    @Test
    fun `rejects malformed or untrusted latest release redirects`() {
        listOf(
            "https://github.com/other/HuaweiPods/releases/tag/6-1.3.1",
            "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/latest",
            "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/v1.3.1",
            "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/6-1.3.1/extra",
            "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/6-1.3.1?download=1",
            "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/6-1.3.1%20",
            "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/6-1.3.1%09",
        ).forEach { location ->
            assertTrue(location, GitHubReleaseChecker.parseLatestReleaseRedirect(location).isFailure)
        }
    }

    @Test
    fun `rejects a release response with an untrusted URL`() {
        val result = GitHubReleaseChecker.parseReleaseResponse(
            """
            {
              "tag_name": "4-1.2.0",
              "html_url": "https://example.com/HuaweiPods.apk",
              "body": ""
            }
            """.trimIndent(),
        )

        assertTrue(result.isFailure)
    }

    @Test
    fun `caps release notes before rendering`() {
        val longReleaseNotes = "x".repeat(GitHubReleaseChecker.MAX_CHANGELOG_CHARS + 1_000)
        val result = GitHubReleaseChecker.parseReleaseResponse(
            """
            {
              "tag_name": "4-1.2.0",
              "html_url": "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/4-1.2.0",
              "body": "$longReleaseNotes"
            }
            """.trimIndent(),
        )

        assertTrue(result.isSuccess)
        assertEquals(
            GitHubReleaseChecker.MAX_CHANGELOG_CHARS,
            result.getOrThrow().changelog.length,
        )
    }

    @Test
    fun `parses trusted release apk asset and prefers release apk`() {
        val result = GitHubReleaseChecker.parseReleaseResponse(
            """
            {
              "tag_name": "32-1.9.4.1-rc2",
              "html_url": "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/32-1.9.4.1-rc2",
              "prerelease": true,
              "published_at": "2026-12-14T07:50:00Z",
              "body": "L2HC update",
              "assets": [
                {
                  "name": "SHA256SUMS.txt",
                  "browser_download_url": "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/download/32-1.9.4.1-rc2/SHA256SUMS.txt",
                  "size": 120
                },
                {
                  "name": "HuaweiPods-ColorOS-1.9.4.1-rc2-debug.apk",
                  "browser_download_url": "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/download/32-1.9.4.1-rc2/HuaweiPods-ColorOS-1.9.4.1-rc2-debug.apk",
                  "size": 1000
                },
                {
                  "name": "HuaweiPods-ColorOS-1.9.4.1-rc2-release.apk",
                  "browser_download_url": "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/download/32-1.9.4.1-rc2/HuaweiPods-ColorOS-1.9.4.1-rc2-release.apk",
                  "size": 12345678
                },
                {
                  "name": "evil-release.apk",
                  "browser_download_url": "https://evil.example/evil-release.apk",
                  "size": 999
                }
              ]
            }
            """.trimIndent(),
        )

        val release = result.getOrThrow()
        assertEquals(
            "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/download/32-1.9.4.1-rc2/HuaweiPods-ColorOS-1.9.4.1-rc2-release.apk",
            release.apkDownloadUrl,
        )
        assertEquals("HuaweiPods-ColorOS-1.9.4.1-rc2-release.apk", release.apkAssetName)
        assertEquals(12345678L, release.apkSizeBytes)
        assertTrue(release.isPrerelease)
        assertEquals("2026-12-14T07:50:00Z", release.publishedAt)
    }

    @Test
    fun `parses release list response filtering drafts and ordering by version code`() {
        val result = GitHubReleaseChecker.parseReleaseListResponse(
            """
            [
              {
                "tag_name": "33-1.9.5.0-draft",
                "html_url": "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/33-1.9.5.0-draft",
                "draft": true,
                "body": "should be skipped"
              },
              {
                "tag_name": "30-1.9.4.0",
                "html_url": "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/30-1.9.4.0",
                "prerelease": false,
                "published_at": "2026-11-26T09:32:34Z",
                "body": "Stable"
              },
              {
                "tag_name": "32-1.9.4.1-rc2",
                "html_url": "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/tag/32-1.9.4.1-rc2",
                "prerelease": true,
                "published_at": "2026-12-14T07:50:00Z",
                "body": "L2HC"
              }
            ]
            """.trimIndent(),
        )

        val list = result.getOrThrow()
        assertEquals(listOf(32L, 30L), list.map { it.versionCode })
        assertTrue(list[0].isPrerelease)
        assertFalse(list[1].isPrerelease)
    }

    @Test
    fun `validates trusted APK download and redirect URLs`() {
        assertTrue(
            GitHubReleaseChecker.isTrustedApkDownloadUrl(
                "https://github.com/ByteJuno/HuaweiPods-ColorOS/releases/download/32-1.9.4.1-rc2/HuaweiPods-ColorOS-1.9.4.1-rc2-release.apk",
            ),
        )
        assertFalse(
            GitHubReleaseChecker.isTrustedApkDownloadUrl(
                "https://github.com/other/repo/releases/download/1-1.0/app.apk",
            ),
        )
        assertTrue(
            GitHubReleaseChecker.isTrustedApkRedirectUrl(
                "https://objects.githubusercontent.com/github-production-release-asset/foo.apk",
            ),
        )
        assertTrue(
            GitHubReleaseChecker.isTrustedApkRedirectUrl(
                "https://release-assets.githubusercontent.com/github-production-release-asset/foo.apk",
            ),
        )
        assertFalse(
            GitHubReleaseChecker.isTrustedApkRedirectUrl(
                "http://objects.githubusercontent.com/foo.apk",
            ),
        )
        assertFalse(
            GitHubReleaseChecker.isTrustedApkRedirectUrl(
                "https://evil.example/foo.apk",
            ),
        )
    }
}
