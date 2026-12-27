package com.mobileagent.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateSystemTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `isNewerThan prefers versionCode when present`() {
        val newer = UpdateManifest(versionCode = 284, versionName = "1.0.0")
        val same = UpdateManifest(versionCode = 283, versionName = "2.0.0")
        assertTrue(UpdateVersionLogic.isNewerThan(newer, currentVersionCode = 283, currentVersionName = "1.0.0"))
        assertFalse(UpdateVersionLogic.isNewerThan(same, currentVersionCode = 283, currentVersionName = "1.0.0"))
    }

    @Test
    fun `isNewerThan falls back to SemVer when versionCode is zero`() {
        assertTrue(
            UpdateVersionLogic.isNewerThan(
                UpdateManifest(versionCode = 0, versionName = "v1.0.1"),
                currentVersionCode = 283,
                currentVersionName = "1.0.0"
            )
        )
        assertTrue(
            UpdateVersionLogic.isNewerThan(
                UpdateManifest(versionCode = 0, versionName = "1.0.1"),
                currentVersionCode = 283,
                currentVersionName = "1.0.1-rc.1"
            )
        )
        assertFalse(
            UpdateVersionLogic.isNewerThan(
                UpdateManifest(versionCode = 0, versionName = "1.0.0"),
                currentVersionCode = 283,
                currentVersionName = "1.0.0"
            )
        )
    }

    @Test
    fun `buildCandidateUrls enforces HTTPS and orders mirror before direct fallback`() {
        val urls = UpdateVersionLogic.buildCandidateUrls(
            primaryUrls = listOf(
                "http://insecure.example.com/a.apk",
                "https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases/download/v1.0.1/Tolvik-1.0.1-release.apk"
            ),
            mirrorPrefix = "https://gh-proxy.com"
        )
        assertEquals(
            listOf(
                "https://gh-proxy.com/https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases/download/v1.0.1/Tolvik-1.0.1-release.apk",
                "https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases/download/v1.0.1/Tolvik-1.0.1-release.apk"
            ),
            urls
        )

        // 非 HTTPS 镜像前缀必须被忽略
        val directOnly = UpdateVersionLogic.buildCandidateUrls(
            primaryUrls = listOf("https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases/download/v1.0.1/Tolvik-1.0.1-release.apk"),
            mirrorPrefix = "http://bad-mirror.example.com/"
        )
        assertEquals(1, directOnly.size)
        assertTrue(directOnly.single().startsWith("https://github.com/"))
    }

    @Test
    fun `parseGitHubRelease extracts update json asset and release apk fallback`() {
        val raw = """
            {
              "tag_name": "v1.0.1",
              "body": "修复幽灵任务劫持与新增自动更新",
              "assets": [
                {
                  "name": "update.json",
                  "size": 512,
                  "browser_download_url": "https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases/download/v1.0.1/update.json"
                },
                {
                  "name": "Tolvik-1.0.1-release.apk",
                  "size": 17000000,
                  "browser_download_url": "https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases/download/v1.0.1/Tolvik-1.0.1-release.apk"
                }
              ]
            }
        """.trimIndent()
        val snap = UpdateVersionLogic.parseGitHubRelease(raw)
        assertNotNull(snap)
        assertEquals(
            "https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases/download/v1.0.1/update.json",
            snap!!.manifestAssetUrl
        )
        val fb = snap.fallbackManifest
        assertNotNull(fb)
        assertEquals("1.0.1", fb!!.versionName)
        assertEquals("Tolvik-1.0.1-release.apk", fb.apkName)
        assertEquals(17000000L, fb.apkSize)
        assertEquals("修复幽灵任务劫持与新增自动更新", fb.releaseNotes)
    }

    @Test
    fun `verifyIntegrity checks file size and SHA-256`() {
        val f = tmp.newFile("Tolvik-test.apk")
        f.writeText("fake-apk-payload-for-sha256-test")
        val sha = UpdateVerifier.sha256Hex(f)

        assertTrue(UpdateVerifier.verifyIntegrity(f, sha, f.length()) is IntegrityResult.Ok)
        assertTrue(UpdateVerifier.verifyIntegrity(f, sha.uppercase(), f.length()) is IntegrityResult.Ok)
        assertTrue(UpdateVerifier.verifyIntegrity(f, "0".repeat(64), f.length()) is IntegrityResult.Failed)
        assertTrue(UpdateVerifier.verifyIntegrity(f, sha, f.length() + 1) is IntegrityResult.Failed)
    }

    @Test
    fun `isDisallowedApkContentType blocks html and json error pages`() {
        assertTrue(UpdateVerifier.isDisallowedApkContentType("text/html; charset=utf-8"))
        assertTrue(UpdateVerifier.isDisallowedApkContentType("application/json"))
        assertTrue(UpdateVerifier.isDisallowedApkContentType("text/plain"))
        assertFalse(UpdateVerifier.isDisallowedApkContentType("application/vnd.android.package-archive"))
        assertFalse(UpdateVerifier.isDisallowedApkContentType("application/octet-stream"))
        assertFalse(UpdateVerifier.isDisallowedApkContentType(null))
    }

    @Test
    fun `encodeManifestJson and parseManifestJson round trip for ETag 304 cache`() {
        val original = UpdateManifest(
            versionCode = 1,
            versionName = "1.0.0",
            minAndroidSdk = 26,
            apkName = "Tolvik-1.0.0-release.apk",
            apkSize = 18000000L,
            sha256 = "a".repeat(64),
            releaseNotes = "支持 ETag 304 复用缓存",
            downloadUrls = listOf("https://github.com/HOGLOVE/Tolvik-Android-AI-Agent/releases/download/v1.0.0/Tolvik-1.0.0-release.apk"),
            forceUpdate = false
        )
        val encoded = UpdateVersionLogic.encodeManifestJson(original)
        val decoded = UpdateVersionLogic.parseManifestJson(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun `normalizeMirrorPrefix rejects hostless or malformed URIs`() {
        assertEquals("", UpdateVersionLogic.normalizeMirrorPrefix("https://"))
        assertEquals("", UpdateVersionLogic.normalizeMirrorPrefix("https:///"))
        assertEquals("", UpdateVersionLogic.normalizeMirrorPrefix("https://gh proxy.com"))
        assertEquals("", UpdateVersionLogic.normalizeMirrorPrefix("http://gh-proxy.com"))
        assertEquals("https://gh-proxy.com/", UpdateVersionLogic.normalizeMirrorPrefix("https://gh-proxy.com"))
        assertEquals("https://gh-proxy.com/p/", UpdateVersionLogic.normalizeMirrorPrefix("https://gh-proxy.com/p"))
    }

    @Test
    fun `isValidContentRangeForOffset validates 206 resume offset`() {
        assertTrue(UpdateVerifier.isValidContentRangeForOffset("bytes 1024-2047/2048", 1024L))
        assertFalse(UpdateVerifier.isValidContentRangeForOffset("bytes 0-2047/2048", 1024L))
        assertTrue(UpdateVerifier.isValidContentRangeForOffset(null, 1024L))
        assertTrue(UpdateVerifier.isValidContentRangeForOffset("", 1024L))
        assertTrue(UpdateVerifier.isValidContentRangeForOffset("bytes 0-100/101", 0L))
    }
}
