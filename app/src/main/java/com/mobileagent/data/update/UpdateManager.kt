package com.mobileagent.data.update

import android.content.Context
import android.os.Build
import com.mobileagent.BuildConfig
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed class UpdateUiState {
    data object Idle : UpdateUiState()
    data class Checking(val manual: Boolean) : UpdateUiState()
    data class UpToDate(val currentVersion: String, val manual: Boolean) : UpdateUiState()
    data class Available(val manifest: UpdateManifest, val manual: Boolean) : UpdateUiState()
    data class Downloading(
        val manifest: UpdateManifest,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : UpdateUiState()
    data class Verifying(val manifest: UpdateManifest) : UpdateUiState()
    data class ReadyToInstall(val manifest: UpdateManifest, val apkFile: File) : UpdateUiState()
    data class SignatureMismatch(val manifest: UpdateManifest, val reason: String) : UpdateUiState()
    data class Error(val message: String, val manual: Boolean) : UpdateUiState()
}

/**
 * 应用自动更新管理器（单例挂在 ServiceLocator）。
 *
 * - 元数据优先从 GitHub Releases API 拉取最新 Release（静默检查带 ETag / 304 省配额），
 *   若挂载了 `update.json` 则优先读取其中的 `versionCode` / `sha256` / `downloadUrls`，
 *   并自动优先采纳 GitHub Release 网页上的实时 `body` 作为更新说明；
 * - 强制 HTTPS-only（含所有重定向跳），拒绝 `text/html` 等镜像错误页；
 * - 下载到 `cacheDir/updates/`，取消时立刻中断底层 OkHttp Call，切换镜像源前清理脏 `.part`；
 * - 安装前强制完成 SHA-256、体积、包名、防降级与签名证书指纹自检。
 */
class UpdateManager(
    private val context: Context,
    private val prefs: UpdatePrefsStore = SharedPrefsUpdateStore(context),
    private val githubTokenProvider: () -> String = { "" },
    private val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    private val currentVersionName: String = BuildConfig.VERSION_NAME,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val client: OkHttpClient = defaultHttpsOnlyClient()
) {
    private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    private val _autoCheckEnabled = MutableStateFlow(prefs.autoCheckEnabled)
    val autoCheckEnabled: StateFlow<Boolean> = _autoCheckEnabled.asStateFlow()

    private val _mirrorPrefix = MutableStateFlow(prefs.mirrorPrefix)
    val mirrorPrefix: StateFlow<String> = _mirrorPrefix.asStateFlow()

    @Volatile
    private var checkJob: Job? = null

    @Volatile
    private var downloadJob: Job? = null

    fun setAutoCheckEnabled(enabled: Boolean) {
        prefs.autoCheckEnabled = enabled
        _autoCheckEnabled.value = enabled
    }

    fun setMirrorPrefix(raw: String) {
        val normalized = UpdateVersionLogic.normalizeMirrorPrefix(raw)
        prefs.mirrorPrefix = normalized
        _mirrorPrefix.value = normalized
    }

    fun ignoreVersion(manifest: UpdateManifest) {
        if (manifest.versionCode > 0) {
            prefs.ignoredVersionCode = manifest.versionCode
        }
        prefs.ignoredVersionName = manifest.versionName
        _state.value = UpdateUiState.Idle
    }

    fun dismiss() {
        val cur = _state.value
        if (cur !is UpdateUiState.Downloading && cur !is UpdateUiState.Verifying) {
            _state.value = UpdateUiState.Idle
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _state.value = UpdateUiState.Idle
    }

    /** 记录待装 APK 路径，防止 Android 11+ 授予未知来源权限触发进程重建后丢失安装上下文。 */
    fun markPendingInstall(manifest: UpdateManifest, apkFile: File) {
        prefs.pendingInstallApkPath = apkFile.absolutePath
        prefs.pendingInstallVersionName = manifest.versionName
    }

    fun clearPendingInstall() {
        prefs.pendingInstallApkPath = ""
        prefs.pendingInstallVersionName = ""
    }

    /** App 启动/重建后检查升级后清理旧缓存，并恢复因授权未知来源权限而挂起的已校验 APK。 */
    fun resumePendingInstallIfReady() {
        scope.launch {
            cleanupCacheAfterUpgradeIfNeeded()
            val path = prefs.pendingInstallApkPath
            if (path.isBlank()) return@launch
            val versionName = prefs.pendingInstallVersionName
            val file = File(path)
            val inUpdatesDir = runCatching {
                file.canonicalFile.parentFile == updatesDir().canonicalFile
            }.getOrDefault(false)
            if (!inUpdatesDir || !file.exists() || !file.isFile) {
                clearPendingInstall()
                return@launch
            }
            if (!UpdateInstaller.canRequestPackageInstalls(context)) {
                return@launch
            }
            clearPendingInstall()
            val manifest = UpdateManifest(versionName = versionName.ifBlank { file.nameWithoutExtension })
            verifySignatureAndEmit(manifest, file, silentIfAlreadyInstalled = true)
        }
    }

    /**
     * 检查更新。
     * @param manual true = 用户在「关于」页主动触发（忽略 24h 节流、ETag 缓存与忽略版本标记）；
     *               false = 启动静默检查（尊重开关、24h 节流、ETag/304 与忽略版本，失败不打扰用户）。
     */
    fun checkForUpdate(manual: Boolean) {
        val cur = _state.value
        if (cur is UpdateUiState.Downloading || cur is UpdateUiState.Verifying) {
            return
        }
        if (!manual) {
            // 当前已有待处理弹窗（如 ReadyToInstall / Available）时，静默检查不得覆盖顶掉用户界面
            if (cur !is UpdateUiState.Idle) return
            if (!prefs.autoCheckEnabled) return
            val elapsed = clock() - prefs.lastCheckAtMs
            if (prefs.lastCheckAtMs > 0L && elapsed in 0 until CHECK_INTERVAL_MS) return
        }
        checkJob?.cancel()
        checkJob = scope.launch {
            _state.value = UpdateUiState.Checking(manual)
            cleanupCacheAfterUpgradeIfNeeded()
            cleanupOldApks()
            val result = runCatching { fetchLatestManifest(manual) }
            result.onFailure { e ->
                if (e is CancellationException) throw e
                currentCoroutineContext().ensureActive()
                AppLog.warn(TAG, "检查更新失败（manual=$manual）：${e.message}")
                _state.value = if (manual) {
                    UpdateUiState.Error(humanizeNetworkError(e), manual = true)
                } else {
                    UpdateUiState.Idle
                }
            }.onSuccess { fetchOutcome ->
                currentCoroutineContext().ensureActive()
                prefs.lastCheckAtMs = clock()
                val manifest = when (fetchOutcome) {
                    FetchOutcome.NotModified -> {
                        // 304 复用上次缓存的 manifest，既省 GitHub 配额又不吞「稍后提醒」
                        prefs.lastCachedManifestJson
                            .takeIf { it.isNotBlank() }
                            ?.let { UpdateVersionLogic.parseManifestJson(it) }
                    }
                    is FetchOutcome.Loaded -> {
                        fetchOutcome.manifest?.let {
                            prefs.lastCachedManifestJson = UpdateVersionLogic.encodeManifestJson(it)
                        }
                        fetchOutcome.etagToSave?.let { prefs.lastReleaseEtag = it }
                        fetchOutcome.manifest
                    }
                }
                if (manifest == null) {
                    _state.value = if (manual) {
                        UpdateUiState.UpToDate(currentVersionName, manual = true)
                    } else {
                        UpdateUiState.Idle
                    }
                    return@onSuccess
                }
                if (manifest.minAndroidSdk > Build.VERSION.SDK_INT) {
                    _state.value = if (manual) {
                        UpdateUiState.UpToDate(currentVersionName, manual = true)
                    } else {
                        UpdateUiState.Idle
                    }
                    return@onSuccess
                }
                val newer = UpdateVersionLogic.isNewerThan(manifest, currentVersionCode, currentVersionName)
                if (!newer) {
                    _state.value = if (manual) {
                        UpdateUiState.UpToDate(currentVersionName, manual = true)
                    } else {
                        UpdateUiState.Idle
                    }
                    return@onSuccess
                }
                if (!manual && !manifest.forceUpdate && isIgnored(manifest)) {
                    _state.value = UpdateUiState.Idle
                    return@onSuccess
                }
                _state.value = UpdateUiState.Available(manifest, manual)
            }
        }
    }

    fun startDownload(manifest: UpdateManifest) {
        if (_state.value is UpdateUiState.Downloading || _state.value is UpdateUiState.Verifying) {
            return
        }
        val candidates = UpdateVersionLogic.buildCandidateUrls(manifest.downloadUrls, prefs.mirrorPrefix)
        if (candidates.isEmpty()) {
            _state.value = UpdateUiState.Error("未找到可用的 HTTPS 安装包下载地址", manual = true)
            return
        }
        downloadJob?.cancel()
        downloadJob = scope.launch {
            val dir = updatesDir()
            val safeName = sanitizeApkName(manifest.apkName.ifBlank { "Tolvik-${manifest.versionName}.apk" })
            val finalFile = File(dir, safeName)
            val partFile = File(dir, "$safeName.part")

            // 已完整下载且校验通过的缓存包直接复用
            if (finalFile.exists() &&
                UpdateVerifier.verifyIntegrity(finalFile, manifest.sha256, manifest.apkSize) is IntegrityResult.Ok
            ) {
                verifySignatureAndEmit(manifest, finalFile)
                return@launch
            }

            if (!hasEnoughUpdateSpace(dir.usableSpace, manifest.apkSize)) {
                _state.value = UpdateUiState.Error("存储空间不足，无法下载更新包", manual = true)
                return@launch
            }

            _state.value = UpdateUiState.Downloading(manifest, 0L, manifest.apkSize)
            var lastError: Throwable? = null
            var verifiedFile: File? = null

            for ((index, url) in candidates.withIndex()) {
                // 切换到下一个候选源前清掉旧 .part，避免失败镜像的脏前缀污染直连源的 Range 续传
                if (index > 0 && partFile.exists()) {
                    partFile.delete()
                }
                try {
                    downloadSingleUrlWith416Retry(url, partFile, manifest)
                    if (finalFile.exists()) finalFile.delete()
                    if (!partFile.renameTo(finalFile)) {
                        throw IOException("重命名安装包失败")
                    }
                    // 在候选源循环内做完整性校验：若镜像返回损坏/篡改包，删包后自动回退直连 GitHub
                    _state.value = UpdateUiState.Verifying(manifest)
                    when (val integrity = UpdateVerifier.verifyIntegrity(finalFile, manifest.sha256, manifest.apkSize)) {
                        is IntegrityResult.Failed -> {
                            finalFile.delete()
                            partFile.delete()
                            throw IOException(integrity.reason)
                        }
                        IntegrityResult.Ok -> {
                            verifiedFile = finalFile
                            break
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // OkHttp 被 cancel() 中断时会抛 IOException("Canceled")，必须先检查协程是否已取消
                    currentCoroutineContext().ensureActive()
                    AppLog.warn(TAG, "下载或校验源失败（${com.mobileagent.util.redact(url)}）：${e.message}")
                    lastError = e
                    if (index < candidates.lastIndex && currentCoroutineContext().isActive) {
                        _state.value = UpdateUiState.Downloading(manifest, 0L, manifest.apkSize)
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            val readyApk = verifiedFile
            if (readyApk == null) {
                _state.value = UpdateUiState.Error(
                    humanizeNetworkError(lastError ?: IOException("下载失败")),
                    manual = true
                )
                return@launch
            }

            verifySignatureAndEmit(manifest, readyApk)
        }
    }

    private fun verifySignatureAndEmit(
        manifest: UpdateManifest,
        apkFile: File,
        silentIfAlreadyInstalled: Boolean = false
    ) {
        when (val sig = UpdateVerifier.verifySignatureMatch(context, apkFile, currentVersionCode)) {
            SignatureResult.Match -> {
                _state.value = UpdateUiState.ReadyToInstall(manifest, apkFile)
            }
            SignatureResult.AlreadyInstalled -> {
                apkFile.delete()
                _state.value = if (silentIfAlreadyInstalled) {
                    UpdateUiState.Idle
                } else {
                    UpdateUiState.UpToDate(currentVersionName, manual = true)
                }
            }
            is SignatureResult.Mismatch -> {
                apkFile.delete()
                _state.value = UpdateUiState.SignatureMismatch(
                    manifest = manifest,
                    reason = "新版本 APK 签名与当前安装版本不一致（例如本地测试签名与正式发布签名不同），系统不允许直接覆盖安装。请先通过「设置 → 备份与恢复」导出数据，卸载当前版本后再安装新版。"
                )
            }
            is SignatureResult.Error -> {
                apkFile.delete()
                _state.value = UpdateUiState.Error(sig.reason, manual = true)
            }
        }
    }

    private sealed class FetchOutcome {
        data object NotModified : FetchOutcome()
        data class Loaded(val manifest: UpdateManifest?, val etagToSave: String? = null) : FetchOutcome()
    }

    private suspend fun executeReleaseApiCall(
        token: String,
        etag: String?
    ): Pair<Int, Pair<String?, String>> {
        val reqBuilder = Request.Builder()
            .url(RELEASES_API_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Tolvik/$currentVersionName")
        if (token.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $token")
        }
        if (!etag.isNullOrBlank()) {
            reqBuilder.header("If-None-Match", etag)
        }
        val call = client.newCall(reqBuilder.build())
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) call.cancel()
        }
        return try {
            call.execute().use { resp ->
                val respEtag = resp.header("ETag")?.takeIf { it.isNotBlank() }
                val body = if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                resp.code to (respEtag to body)
            }
        } finally {
            cancelHandle?.dispose()
        }
    }

    private suspend fun fetchLatestManifest(manual: Boolean): FetchOutcome = withContext(Dispatchers.IO) {
        val token = githubTokenProvider().trim()
        val etagToSend = if (!manual) prefs.lastReleaseEtag.takeIf { it.isNotBlank() } else null

        var (code, payload) = executeReleaseApiCall(token = token, etag = etagToSend)
        // 公开仓库在已登录 token 过期/被吊销时（401/403），自动去掉 Authorization 匿名重试一次
        if (token.isNotEmpty() && (code == 401 || code == 403)) {
            AppLog.warn(TAG, "GitHub Token 鉴权失败（HTTP $code），改用匿名访问公开仓库")
            val retry = executeReleaseApiCall(token = "", etag = etagToSend)
            code = retry.first
            payload = retry.second
        }

        if (code == 304) return@withContext FetchOutcome.NotModified
        if (code == 404) return@withContext FetchOutcome.Loaded(null)
        if (code !in 200..299) {
            throw IOException("GitHub Releases 查询失败（HTTP $code）")
        }
        val (respEtag, bodyStr) = payload

        val snapshot = UpdateVersionLogic.parseGitHubRelease(bodyStr)
            ?: return@withContext FetchOutcome.Loaded(null, etagToSave = respEtag)
        val liveNotes = snapshot.fallbackManifest?.releaseNotes?.trim().orEmpty()
        val manifestUrl = snapshot.manifestAssetUrl
        if (manifestUrl != null) {
            val candidates = UpdateVersionLogic.buildCandidateUrls(listOf(manifestUrl), prefs.mirrorPrefix)
            for (url in candidates) {
                currentCoroutineContext().ensureActive()
                val parsed = runCatching {
                    val mReq = Request.Builder()
                        .url(url)
                        .header("User-Agent", "Tolvik/$currentVersionName")
                        .build()
                    val mCall = client.newCall(mReq)
                    val mHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                        if (cause is CancellationException) mCall.cancel()
                    }
                    try {
                        mCall.execute().use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val ct = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                            if (ct == "text/html") return@use null
                            val body = resp.body ?: return@use null
                            val len = body.contentLength()
                            if (len > MAX_MANIFEST_BYTES) return@use null
                            val raw = readBoundedUtf8(body.byteStream(), MAX_MANIFEST_BYTES) ?: return@use null
                            UpdateVersionLogic.parseManifestJson(raw)
                        }
                    } finally {
                        mHandle?.dispose()
                    }
                }.getOrNull()
                if (parsed != null && parsed.downloadUrls.isNotEmpty()) {
                    // 若 GitHub Release 网页编辑了实时更新说明，优先采用实时 body 而非静态占位文案
                    val merged = if (liveNotes.isNotEmpty()) {
                        parsed.copy(releaseNotes = liveNotes)
                    } else {
                        parsed
                    }
                    return@withContext FetchOutcome.Loaded(merged, etagToSave = respEtag)
                }
            }
            // update.json 存在但本次拉取全部失败：不落盘 ETag，确保下次检查会重试拉取含 sha256 的完整清单
            return@withContext FetchOutcome.Loaded(snapshot.fallbackManifest, etagToSave = null)
        }
        FetchOutcome.Loaded(snapshot.fallbackManifest, etagToSave = respEtag)
    }

    private suspend fun downloadSingleUrlWith416Retry(
        url: String,
        partFile: File,
        manifest: UpdateManifest
    ) {
        try {
            downloadSingleUrl(url, partFile, manifest, allowRange = true)
        } catch (e: RangeNotSatisfiableException) {
            partFile.delete()
            downloadSingleUrl(url, partFile, manifest, allowRange = false)
        }
    }

    private class RangeNotSatisfiableException : IOException("HTTP 416 Range Not Satisfiable")

    private suspend fun downloadSingleUrl(
        url: String,
        partFile: File,
        manifest: UpdateManifest,
        allowRange: Boolean
    ) = withContext(Dispatchers.IO) {
        val existingBytes = if (allowRange && partFile.exists()) partFile.length() else 0L
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "Tolvik/$currentVersionName")
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        val call = client.newCall(reqBuilder.build())
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) call.cancel()
        }
        try {
            call.execute().use { resp ->
                if (resp.code == 416) {
                    throw RangeNotSatisfiableException()
                }
                if (!resp.isSuccessful) {
                    throw IOException("下载失败（HTTP ${resp.code}）")
                }
                val contentType = resp.header("Content-Type")
                if (UpdateVerifier.isDisallowedApkContentType(contentType)) {
                    throw IOException("下载源返回了非安装包内容（$contentType）")
                }
                val isResume = resp.code == 206 && existingBytes > 0L
                if (isResume && !UpdateVerifier.isValidContentRangeForOffset(resp.header("Content-Range"), existingBytes)) {
                    throw RangeNotSatisfiableException()
                }
                val startOffset = if (isResume) existingBytes else 0L
                val contentLength = resp.body?.contentLength() ?: -1L
                val totalBytes = when {
                    contentLength > 0L -> startOffset + contentLength
                    manifest.apkSize > 0L -> manifest.apkSize
                    else -> -1L
                }
                val body = resp.body ?: throw IOException("响应体为空")

                var downloaded = startOffset
                var lastEmitAt = 0L
                FileOutputStream(partFile, isResume).use { out ->
                    val buf = ByteArray(32 * 1024)
                    body.byteStream().use { input ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            downloaded += read
                            val now = clock()
                            if (now - lastEmitAt >= 120L && currentCoroutineContext().isActive) {
                                lastEmitAt = now
                                _state.value = UpdateUiState.Downloading(manifest, downloaded, totalBytes)
                            }
                        }
                    }
                    out.flush()
                }
                if (currentCoroutineContext().isActive) {
                    _state.value = UpdateUiState.Downloading(manifest, downloaded, totalBytes)
                }
            }
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun isIgnored(manifest: UpdateManifest): Boolean {
        if (manifest.versionCode > 0 && prefs.ignoredVersionCode == manifest.versionCode) return true
        return manifest.versionName.isNotBlank() && prefs.ignoredVersionName == manifest.versionName
    }

    private fun updatesDir(): File = File(context.cacheDir, "updates").apply { mkdirs() }

    /** 检测到当前版本比上次记录的 versionCode 更高（说明刚完成升级），立即清空旧安装包缓存。 */
    private fun cleanupCacheAfterUpgradeIfNeeded() {
        val prev = prefs.lastInstalledVersionCode
        if (prev in 1 until currentVersionCode) {
            updatesDir().listFiles()?.forEach { if (it.isFile) it.delete() }
            clearPendingInstall()
        }
        if (prev != currentVersionCode && currentVersionCode > 0) {
            prefs.lastInstalledVersionCode = currentVersionCode
        }
    }

    private fun cleanupOldApks() {
        val cutoff = clock() - 7L * 24 * 60 * 60 * 1000
        updatesDir().listFiles()?.forEach { f ->
            if (f.isFile && f.lastModified() < cutoff) {
                f.delete()
            }
        }
    }

    private fun readBoundedUtf8(input: java.io.InputStream, maxBytes: Int): String? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        input.use { stream ->
            while (true) {
                val read = stream.read(buf)
                if (read <= 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun sanitizeApkName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        return if (base.endsWith(".apk", ignoreCase = true)) base else "$base.apk"
    }

    private fun humanizeNetworkError(e: Throwable): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("timeout", ignoreCase = true) || msg.contains("timed out", ignoreCase = true) ->
                "连接 GitHub 超时，可在「关于 → 下载镜像加速」配置 HTTPS 镜像后重试"
            msg.contains("Unable to resolve host", ignoreCase = true) ->
                "无法解析更新服务器域名，请检查网络连接"
            msg.isNotBlank() -> msg
            else -> "网络异常，请稍后重试"
        }
    }

    companion object {
        private const val TAG = "UpdateManager"
        const val REPO = "HOGLOVE/tolvik"
        const val RELEASES_API_URL = "https://api.github.com/repos/$REPO/releases/latest"
        const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000
        private const val MAX_MANIFEST_BYTES = 256 * 1024

        /** 磁盘空间预留校验（防 `apkSize * 2` 长整型溢出绕过）。 */
        internal fun hasEnoughUpdateSpace(usableBytes: Long, apkSizeBytes: Long): Boolean =
            apkSizeBytes <= 0L || (usableBytes >= 0L && usableBytes / 2L >= apkSizeBytes)

        /** 强制 HTTPS-only 客户端（网络拦截器逐跳拒绝任何明文 HTTP 重定向）。 */
        fun defaultHttpsOnlyClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                if (!req.url.isHttps) {
                    throw IOException("安全策略禁止通过明文 HTTP 下载更新：${req.url.host}")
                }
                chain.proceed(req)
            }
            .build()
    }
}
