package com.mobileagent.data.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

sealed class IntegrityResult {
    data object Ok : IntegrityResult()
    data class Failed(val reason: String) : IntegrityResult()
}

sealed class SignatureResult {
    data object Match : SignatureResult()
    data object AlreadyInstalled : SignatureResult()
    data class Mismatch(val installedFingerprints: Set<String>, val apkFingerprints: Set<String>) : SignatureResult()
    data class Error(val reason: String) : SignatureResult()
}

/**
 * APK 完整性、包名、防降级与签名校验器。
 *
 * 1. SHA-256 与体积校验：防传输损坏与镜像篡改；
 * 2. 包名与版本号校验：防止跨包替换与旧版合法包降级重放；
 * 3. 签名指纹比对：提前拦截 debug/shared 签名与正式 release 签名不一致导致的系统安装失败。
 */
object UpdateVerifier {

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifyIntegrity(file: File, expectedSha256: String, expectedSize: Long = 0L): IntegrityResult {
        if (!file.exists() || !file.isFile) {
            return IntegrityResult.Failed("安装包文件不存在")
        }
        val actualSize = file.length()
        if (actualSize <= 0L) {
            return IntegrityResult.Failed("安装包文件为空")
        }
        if (expectedSize > 0L && actualSize != expectedSize) {
            return IntegrityResult.Failed("安装包大小不匹配（期望 $expectedSize 字节，实际 $actualSize 字节）")
        }
        val expected = expectedSha256.trim().lowercase()
        if (expected.isNotEmpty()) {
            val actual = sha256Hex(file)
            if (actual != expected) {
                return IntegrityResult.Failed("安装包 SHA-256 校验失败，文件可能已损坏或被篡改")
            }
        }
        return IntegrityResult.Ok
    }

    /** 拒绝镜像站常见的错误页 Content-Type（如 Cloudflare HTML 拦截页或 JSON 报错）。 */
    fun isDisallowedApkContentType(contentType: String?): Boolean {
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (ct.isEmpty()) return false
        return ct == "text/html" || ct == "text/plain" || ct == "application/json" || ct == "application/xml"
    }

    /** 校验 HTTP 206 断点续传的 Content-Range 起始偏移是否与请求一致（未返回该头时默认兼容）。 */
    fun isValidContentRangeForOffset(contentRange: String?, expectedStart: Long): Boolean {
        if (expectedStart <= 0L) return true
        val header = contentRange?.trim().orEmpty()
        if (header.isEmpty()) return true
        return header.startsWith("bytes $expectedStart-", ignoreCase = true)
    }

    @Suppress("DEPRECATION")
    fun verifySignatureMatch(
        context: Context,
        apkFile: File,
        currentVersionCode: Int = 0
    ): SignatureResult {
        return runCatching {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val installedInfo = pm.getPackageInfo(context.packageName, flags)
            val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
                ?: return SignatureResult.Error("无法解析 APK 安装包元数据")

            if (archiveInfo.packageName != context.packageName) {
                return SignatureResult.Error(
                    "安装包应用 ID 不匹配（期望 ${context.packageName}，实际 ${archiveInfo.packageName}）"
                )
            }
            val apkVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                archiveInfo.longVersionCode
            } else {
                archiveInfo.versionCode.toLong()
            }
            if (currentVersionCode > 0 && apkVersionCode == currentVersionCode.toLong()) {
                return SignatureResult.AlreadyInstalled
            }
            if (currentVersionCode > 0 && apkVersionCode < currentVersionCode.toLong()) {
                return SignatureResult.Error(
                    "检测到旧版本安装包（versionCode=$apkVersionCode < 当前 $currentVersionCode），已阻止降级安装"
                )
            }

            val installedCerts = extractCertSha256(installedInfo)
            val archiveCerts = extractCertSha256(archiveInfo)
            if (installedCerts.isEmpty() || archiveCerts.isEmpty()) {
                return SignatureResult.Error("无法读取签名证书指纹")
            }
            if (installedCerts.intersect(archiveCerts).isNotEmpty()) {
                SignatureResult.Match
            } else {
                SignatureResult.Mismatch(installedCerts, archiveCerts)
            }
        }.getOrElse { e ->
            SignatureResult.Error("签名校验异常：${e.message ?: e::class.java.simpleName}")
        }
    }

    @Suppress("DEPRECATION")
    private fun extractCertSha256(info: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.let { si ->
                if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
            }
        } else {
            info.signatures
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return sigs.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}
