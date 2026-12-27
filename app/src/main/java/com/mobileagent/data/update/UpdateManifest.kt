package com.mobileagent.data.update

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI

/**
 * 线上更新清单（由 `.github/workflows/release.yml` 随 Release 产出 `update.json`）。
 *
 * 字段均带默认值，确保老版本或无 `update.json` 时从 GitHub Releases API 回退解析也能兼容。
 */
@Serializable
data class UpdateManifest(
    val versionCode: Int = 0,
    val versionName: String = "",
    val minAndroidSdk: Int = 26,
    val apkName: String = "",
    val apkSize: Long = 0L,
    val sha256: String = "",
    val releaseNotes: String = "",
    val downloadUrls: List<String> = emptyList(),
    val forceUpdate: Boolean = false
)

/** GitHub Releases API 解析后的中间结构：同时保留 update.json 资产地址与 APK 兜底清单。 */
internal data class GitHubReleaseSnapshot(
    val manifestAssetUrl: String?,
    val fallbackManifest: UpdateManifest?
)

object UpdateVersionLogic {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * 判断远端清单是否比当前已安装版本更新。
     *
     * 优先按单调递增的 [UpdateManifest.versionCode] 比较；若远端未提供 versionCode
     * （例如回退到裸 GitHub Releases API），则按 SemVer 比较 [UpdateManifest.versionName]。
     */
    fun isNewerThan(
        manifest: UpdateManifest,
        currentVersionCode: Int,
        currentVersionName: String
    ): Boolean {
        if (manifest.versionCode > 0) {
            return manifest.versionCode > currentVersionCode
        }
        val remoteName = manifest.versionName.trim()
        if (remoteName.isEmpty()) return false
        return compareSemVer(remoteName, currentVersionName) > 0
    }

    /**
     * 宽松 SemVer 比较：支持 `v1.2.3`、`1.2.3-beta.1`、`1.2` 等格式。
     * 正式版 > 同主次修订号的预发布版（`1.0.1 > 1.0.1-rc.1`）。
     */
    fun compareSemVer(a: String, b: String): Int {
        val (aCore, aPre) = splitSemVer(a)
        val (bCore, bPre) = splitSemVer(b)
        val maxLen = maxOf(aCore.size, bCore.size)
        for (i in 0 until maxLen) {
            val av = aCore.getOrElse(i) { 0 }
            val bv = bCore.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return when {
            aPre.isEmpty() && bPre.isEmpty() -> 0
            aPre.isEmpty() -> 1
            bPre.isEmpty() -> -1
            else -> aPre.compareTo(bPre, ignoreCase = true)
        }
    }

    private fun splitSemVer(raw: String): Pair<List<Int>, String> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        val dashIdx = cleaned.indexOf('-')
        val corePart = if (dashIdx >= 0) cleaned.substring(0, dashIdx) else cleaned
        val prePart = if (dashIdx >= 0) cleaned.substring(dashIdx + 1) else ""
        val nums = corePart.split('.').map { seg ->
            seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
        return nums to prePart
    }

    /**
     * 生成按优先级排序的 HTTPS 下载候选列表。
     *
     * 安全约束：强制过滤非 `https://` 地址，杜绝明文 HTTP 劫持 APK。
     * 若用户配置了合法的 HTTPS 镜像前缀（如 `https://gh-proxy.com/`），优先尝试镜像地址，
     * 失败后自动回退到原始直连地址。
     */
    fun buildCandidateUrls(primaryUrls: List<String>, mirrorPrefix: String): List<String> {
        val validPrimary = primaryUrls
            .map { it.trim() }
            .filter { it.startsWith("https://", ignoreCase = true) }
            .distinct()
        if (validPrimary.isEmpty()) return emptyList()

        val prefix = normalizeMirrorPrefix(mirrorPrefix)
        if (prefix.isEmpty()) return validPrimary

        val mirrored = validPrimary.map { url ->
            if (url.startsWith(prefix, ignoreCase = true)) url else "$prefix$url"
        }
        return (mirrored + validPrimary).distinct()
    }

    /** 规范化镜像前缀：只接受合法的 `https://` 前缀并确保以 `/` 结尾，其余返回空串。 */
    fun normalizeMirrorPrefix(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return ""
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return ""
        if (!uri.scheme.equals("https", ignoreCase = true)) return ""
        if (uri.host.isNullOrBlank()) return ""
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }

    fun parseManifestJson(rawJson: String): UpdateManifest? = runCatching {
        json.decodeFromString(UpdateManifest.serializer(), rawJson)
    }.getOrNull()

    fun encodeManifestJson(manifest: UpdateManifest): String =
        json.encodeToString(UpdateManifest.serializer(), manifest)

    /**
     * 解析 `GET /repos/{owner}/{repo}/releases/latest` 响应。
     * - 若 Release 挂载了 `update.json` 资产，返回其下载地址供进一步拉取完整清单（含 versionCode 与 sha256）；
     * - 同时构造一个基于 `.apk` 资产的兜底 [UpdateManifest]，确保旧 Release 或 `update.json` 拉取失败时仍可工作。
     */
    internal fun parseGitHubRelease(rawJson: String): GitHubReleaseSnapshot? = runCatching {
        val root = json.parseToJsonElement(rawJson) as? JsonObject ?: return@runCatching null
        val tagName = (root["tag_name"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val body = (root["body"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val assets = root["assets"] as? JsonArray ?: JsonArray(emptyList())

        var manifestAssetUrl: String? = null
        var apkAsset: JsonObject? = null
        for (el in assets) {
            val obj = el as? JsonObject ?: continue
            val name = (obj["name"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val url = (obj["browser_download_url"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (name.equals("update.json", ignoreCase = true) && url.startsWith("https://")) {
                manifestAssetUrl = url
            } else if (name.endsWith(".apk", ignoreCase = true) && url.startsWith("https://")) {
                if (apkAsset == null || name.contains("release", ignoreCase = true)) {
                    apkAsset = obj
                }
            }
        }

        val fallback = apkAsset?.let { asset ->
            val apkName = (asset["name"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val apkUrl = (asset["browser_download_url"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val apkSize = (asset["size"] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull ?: 0L
            UpdateManifest(
                versionCode = 0,
                versionName = tagName.removePrefix("v").removePrefix("V"),
                apkName = apkName,
                apkSize = apkSize,
                releaseNotes = body,
                downloadUrls = listOf(apkUrl)
            )
        }
        GitHubReleaseSnapshot(manifestAssetUrl = manifestAssetUrl, fallbackManifest = fallback)
    }.getOrNull()
}
