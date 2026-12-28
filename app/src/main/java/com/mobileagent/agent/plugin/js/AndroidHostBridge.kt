package com.mobileagent.agent.plugin.js

import com.mobileagent.agent.currentForRunSync

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.mobileagent.agent.tools.UrlCheck
import com.mobileagent.agent.tools.checkOutboundHost
import com.mobileagent.agent.tools.cleartextGuardInterceptor
import com.mobileagent.agent.tools.currentCleartextHosts
import com.mobileagent.agent.tools.isSafeResponseHeader
import com.mobileagent.agent.tools.normalizeGitHubMethod
import com.mobileagent.agent.tools.parseGitHubHeaders
import com.mobileagent.agent.tools.readCappedBody
import com.mobileagent.agent.tools.renderCappedBody
import com.mobileagent.agent.tools.resolveGitHubUrl
import com.mobileagent.agent.web.SafeDns
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.net.HttpClients
import com.mobileagent.net.readUtf8LineCapped
import com.mobileagent.util.AppLog
import com.mobileagent.util.WireJson
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

/** [HostBridge] 的 Android 实现：日志、插件私有 KV、当前工作区读写、HTTP。 */
class AndroidHostBridge(
    private val context: Context,
    private val pluginId: String,
    pluginDir: String,
    private val workspaceProvider: WorkspaceProvider,
    /**
     * GitHub 已登录 token 的来源。默认空实现（= 未登录），由组合根
     * （ServiceLocator / PluginLoader 的调用方）注入真实来源。
     *
     * 用函数注入而非直接读 ServiceLocator：插件桥属于 agent 层，反向依赖宿主组合根会让
     * 初始化顺序更难推理，也没法在测试里替换（WP-2.2）。
     */
    private val githubTokenProvider: () -> String
) : HostBridge {

    private val json = WireJson.parsing
    private val kvFile: File = run {
        val dir = if (pluginDir.isNotBlank()) {
            val filesRoot = context.filesDir.canonicalFile
            val candidate = File(pluginDir).canonicalFile
            if (!candidate.path.startsWith(filesRoot.path + File.separator)) {
                throw SecurityException("插件目录越界：$pluginId")
            }
            candidate
        } else {
            val safeId = pluginId.trim()
            if (safeId.isEmpty() || safeId == "." || safeId == ".." || safeId.contains('/') || safeId.contains('\\')) {
                throw SecurityException("非法的插件 ID：$pluginId")
            }
            val baseDir = File(context.filesDir, "plugins").canonicalFile
            val candidate = File(baseDir, safeId).canonicalFile
            if (candidate.path != baseDir.path && !candidate.path.startsWith(baseDir.path + File.separator)) {
                throw SecurityException("插件目录越界：$pluginId")
            }
            candidate
        }
        dir.mkdirs()
        File(dir, "kv.json")
    }
    private val secureKvFile: File = File(kvFile.parentFile, "kv.secure")
    private val kvLock: Any = lockForFile(kvFile)
    private val secureKvLock: Any = lockForFile(secureKvFile)
    internal val http: OkHttpClient = HttpClients.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor(com.mobileagent.agent.tools.ssrfGuardInterceptor)
        // 明文收紧：插件同样只能访问用户显式放行过的 http:// 主机（默认只允许 HTTPS）。
        // 挂在 network interceptor 上，重定向的每一跳都会重新判定。
        .addNetworkInterceptor(cleartextGuardInterceptor { currentCleartextHosts() })
        // R-06：插件 HTTP 的目标地址由脚本决定，入口字面校验挡不住 DNS 重绑定，
        // 建连解析必须再判一次。放行 CGNAT（Tailscale/企业内网），元数据地址仍拒。
        .dns(SafeDns(allowCgnat = true))
        .build()

    /**
     * 插件供应商对话 / 目录用的长超时 client：LLM 首字节可能要几十秒。
     *
     * 同样挂载 SafeDns(allowCgnat = true)：httpLong / httpStream 直接暴露给 JS 插件，
     * 入口 checkOutboundHost 仅做字面校验，必须通过 SafeDns 封堵 DNS 重绑定旁路。
     */
    internal val longHttp: OkHttpClient = HttpClients.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(300, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor(com.mobileagent.agent.tools.ssrfGuardInterceptor)
        .addNetworkInterceptor(cleartextGuardInterceptor { currentCleartextHosts() })
        .dns(SafeDns(allowCgnat = true))
        .build()

    /**
     * 在途请求。JS 边界是同步的，脚本阻塞在 `host.http` 上时没有任何协作式取消点，
     * 所以这里登记全部在途 [Call]，由 [abortInFlight] 在取消/超时/卸载时逐一 `cancel()`。
     */
    /** 同一插件可能并发执行工具、模型目录和对话；不能只记录“最后一个”请求。 */
    private val inFlight = ConcurrentHashMap.newKeySet<Call>()

    override fun abortInFlight() {
        // 快照后逐个取消，避免并发增删时漏掉已登记的请求。
        inFlight.toList().forEach { call -> runCatching { call.cancel() } }
    }

    override fun log(message: String) {
        val line = "[$pluginId] $message"
        when {
            message.startsWith("[ERROR]") -> AppLog.error("JsPlugin", line)
            message.startsWith("[WARN]") -> AppLog.warn("JsPlugin", line)
            else -> AppLog.info("JsPlugin", line)
        }
    }

    override fun kvGet(key: String): String? = synchronized(kvLock) { loadKv()[key] }

    override fun kvSet(key: String, value: String) = synchronized(kvLock) {
        saveKv(loadKv().toMutableMap().apply { put(key, value) })
    }

    override fun kvDel(key: String) = synchronized(kvLock) {
        saveKv(loadKv().toMutableMap().apply { remove(key) })
    }

    override fun secureKvGet(key: String): String? = synchronized(secureKvLock) { loadSecureKv()[key] }

    override fun secureKvSet(key: String, value: String) = synchronized(secureKvLock) {
        saveSecureKv(loadSecureKv().toMutableMap().apply { put(key, value) })
    }

    override fun secureKvDel(key: String) = synchronized(secureKvLock) {
        saveSecureKv(loadSecureKv().toMutableMap().apply { remove(key) })
    }

    override fun secureKvClear() = synchronized(secureKvLock) {
        if (secureKvFile.exists() && !secureKvFile.delete()) {
            throw IOException("无法删除插件加密 KV 文件")
        }
        clearSecureKeyAliasOnly(pluginId)
    }

    override fun workspaceList(path: String): String =
        workspaceProvider.currentForRunSync().list(path).fold(
            onSuccess = { entries ->
                entries.joinToString("\n") { (if (it.isDirectory) "[D] " else "[F] ") + it.path }
            },
            onFailure = { "错误: ${it.message}" }
        )

    override fun workspaceRead(path: String): String =
        workspaceProvider.currentForRunSync().read(path).fold(
            // 二次完善 Batch 9：截断必须显式（与 http 桥的「…(已截断)」同一约定），
            // 不得让插件把截断文件误当完整内容。
            onSuccess = {
                if (it.length > MAX_CHARS) it.take(MAX_CHARS) + "\n…(文件超过 $MAX_CHARS 字符，已截断，后续内容未返回)"
                else it
            },
            onFailure = { "错误: ${it.message}" }
        )

    override fun workspaceWrite(path: String, content: String): String =
        workspaceProvider.currentForRunSync().write(path, content).fold(
            onSuccess = { "ok" },
            onFailure = { "错误: ${it.message}" }
        )

    override fun http(method: String, url: String, headers: String, body: String): String {
        // 与 http_fetch 同一套守卫：插件同样是「第三方代码决定访问哪里」
        when (val check = checkOutboundHost(url)) {
            is UrlCheck.Blocked -> return "错误: ${check.reason}"
            UrlCheck.Allowed -> Unit
        }
        return runCatching {
            val builder = Request.Builder().url(url)
            headers.lineSequence().forEach { line ->
                val index = line.indexOf(':')
                if (index > 0) builder.header(line.substring(0, index).trim(), line.substring(index + 1).trim())
            }
            val verb = method.uppercase().ifBlank { "GET" }
            if (verb == "GET" || verb == "HEAD") {
                builder.method(verb, null)
            } else {
                builder.method(verb, body.toRequestBody("application/json".toMediaType()))
            }
            val call = http.newCall(builder.build())
            inFlight.add(call)
            try {
                call.execute().use { response ->
                    "HTTP ${response.code}\n" + readCapped(response)
                }
            } finally {
                inFlight.remove(call)
            }
        }.getOrElse { "错误: ${it.message ?: it::class.simpleName}" }
    }

    /**
     * 长超时 HTTP：给插件供应商的对话与模型目录用。
     * 守卫与 [http] 同一套（SSRF + 明文白名单），只是超时与响应体上限放宽。
     */
    override fun httpLong(method: String, url: String, headers: String, body: String, timeoutMs: Long): String {
        when (val check = checkOutboundHost(url)) {
            is UrlCheck.Blocked -> return "错误: ${check.reason}"
            UrlCheck.Allowed -> Unit
        }
        val timeout = timeoutMs.coerceIn(5_000L, 300_000L)
        return runCatching {
            val builder = Request.Builder().url(url)
            headers.lineSequence().forEach { line ->
                val index = line.indexOf(':')
                if (index > 0) builder.header(line.substring(0, index).trim(), line.substring(index + 1).trim())
            }
            val verb = method.uppercase().ifBlank { "GET" }
            if (verb == "GET" || verb == "HEAD") {
                builder.method(verb, null)
            } else {
                builder.method(verb, body.toRequestBody("application/json".toMediaType()))
            }
            val client = if (timeout == 300_000L) longHttp else longHttp.newBuilder()
                .callTimeout(timeout, TimeUnit.MILLISECONDS)
                .readTimeout(timeout, TimeUnit.MILLISECONDS)
                .build()
            val call = client.newCall(builder.build())
            inFlight.add(call)
            try {
                call.execute().use { response ->
                    "HTTP ${response.code}\n" + renderCappedBody(
                        readCappedBody(response, PROVIDER_MAX_BYTES, PROVIDER_MAX_CHARS),
                        "…(已截断)"
                    )
                }
            } finally {
                inFlight.remove(call)
            }
        }.getOrElse { "错误: ${it.message ?: it::class.simpleName}" }
    }

    /** 长连接逐行转发 SSE；不会把整个模型回复缓存在内存里。 */
    override fun httpStream(
        method: String,
        url: String,
        headers: String,
        body: String,
        timeoutMs: Long,
        onLine: (String) -> Unit
    ): String {
        when (val check = checkOutboundHost(url)) {
            is UrlCheck.Blocked -> return "错误: ${check.reason}"
            UrlCheck.Allowed -> Unit
        }
        val timeout = timeoutMs.coerceIn(5_000L, 300_000L)
        return runCatching {
            val builder = Request.Builder().url(url)
            headers.lineSequence().forEach { line ->
                val index = line.indexOf(':')
                if (index > 0) builder.header(line.substring(0, index).trim(), line.substring(index + 1).trim())
            }
            val verb = method.uppercase().ifBlank { "GET" }
            if (verb == "GET" || verb == "HEAD") builder.method(verb, null)
            else builder.method(verb, body.toRequestBody("application/json".toMediaType()))
            val client = if (timeout == 300_000L) longHttp else longHttp.newBuilder()
                .callTimeout(timeout, TimeUnit.MILLISECONDS)
                .readTimeout(timeout, TimeUnit.MILLISECONDS)
                .build()
            val call = client.newCall(builder.build())
            inFlight.add(call)
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        return@use "HTTP ${response.code}\n" + renderCappedBody(
                            readCappedBody(response, MAX_BYTES, MAX_CHARS), "…(已截断)"
                        )
                    }
                    val source = response.body?.source()
                    if (source != null) {
                        var totalBytes = 0L
                        while (!source.exhausted()) {
                            // 先前总量检查在整行读完之后，单条超长数据照样会先把内存吃光；
                            // 单行上限取总量上限，超限即抛（1.23.15）
                            val remaining = MAX_STREAM_BYTES - totalBytes
                            if (remaining <= 0L) throw IOException("流式响应超过 ${MAX_STREAM_BYTES} 字节上限")
                            val line = source.readUtf8LineCapped(remaining) ?: break
                            val withNewline = line + "\n"
                            totalBytes += utf8ByteLength(withNewline)
                            if (totalBytes > MAX_STREAM_BYTES) throw IOException("流式响应超过 ${MAX_STREAM_BYTES} 字节上限")
                            onLine(withNewline)
                        }
                    }
                    "HTTP ${response.code}\n"
                }
            } finally {
                inFlight.remove(call)
            }
        }.getOrElse {
            if (it is Error) throw it
            "错误: ${it.message ?: it::class.simpleName}"
        }
    }

    /** Open a user-approved HTTPS page in Tolvik's isolated, visible plugin authorization browser. */
    override fun openAuthBrowser(url: String): String = openAuthBrowser(url, "")

    /**
     * 同 [openAuthBrowser]，额外把插件声明的桥别名透传给授权浏览器注入 `window.<别名>.postMessage`。
     *
     * 宿主不理解也别特判任何别名：这里只做「是不是一串合法标识符」的白名单校验，
     * 不合法的别名整体降级为空串（不注入桥），但授权页仍然允许打开。
     */
    override fun openAuthBrowser(url: String, aliasesJson: String): String {
        val uri = runCatching { Uri.parse(url) }.getOrNull()
            ?: return "错误: 授权链接无效"
        if (uri.scheme != "https" || uri.host.isNullOrBlank()) return "错误: 只允许打开 HTTPS 授权链接"
        val bridges = sanitizeBridges(aliasesJson)
        AppLog.info(
            LOG_TAG,
            "插件 $pluginId 打开内置授权浏览器：host=${uri.host} 声明桥=${bridges.ifEmpty { "无" }}"
        )
        return runCatching {
            val intent = Intent(context, com.mobileagent.browser.PluginAuthBrowserActivity::class.java)
                .putExtra(com.mobileagent.browser.PluginAuthBrowserActivity.EXTRA_URL, uri.toString())
                .putExtra(com.mobileagent.browser.PluginAuthBrowserActivity.EXTRA_BRIDGES, bridges)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "ok"
        }.getOrElse {
            AppLog.error(LOG_TAG, "插件 $pluginId 无法打开内置授权浏览器", it)
            "错误: 无法打开 Tolvik 内置授权浏览器: ${it.message ?: it::class.simpleName}"
        }
    }

    /** 读取授权浏览器回传的登录结果（契约见 AuthBridgeResults.take）；任何异常都退化为 pending。 */
    override fun authResultRead(authUrl: String, aliasesJson: String): String = runCatching {
        val result = com.mobileagent.browser.AuthBridgeResults.take(authUrl, aliasesJson)
        val status = runCatching {
            (json.parseToJsonElement(result) as? kotlinx.serialization.json.JsonObject)
                ?.get("status")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        }.getOrNull()
        AppLog.info(LOG_TAG, "插件 $pluginId 读取授权结果：status=${status ?: "?"}")
        result
    }.getOrElse {
        AppLog.error(LOG_TAG, "插件 $pluginId 读取授权结果失败", it)
        AUTH_PENDING
    }

    /**
     * 校验插件声明的桥别名：必须是 JSON 数组，元素为 `[A-Za-z_][A-Za-z0-9_]{0,63}` 的字符串。
     * 任一元素不合法或整体解析失败就返回空串——宁可不注入桥，也不把可疑名字塞进 WebView。
     */
    private fun sanitizeBridges(aliasesJson: String): String {
        val raw = aliasesJson.trim()
        if (raw.isEmpty() || raw == "undefined" || raw == "null") return ""
        val array = runCatching { json.parseToJsonElement(raw) }
            .getOrNull() as? kotlinx.serialization.json.JsonArray ?: return ""
        val names = array.mapNotNull { element ->
            (element as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }?.content?.trim()
        }
        // 任一元素不是字符串或不匹配标识符规则 → 整体不注入。
        if (names.size != array.size || names.any { !com.mobileagent.browser.AuthBridgeResults.isValidBridgeName(it) }) return ""
        return names.distinct().joinToString(prefix = "[\"", separator = "\",\"", postfix = "\"]")
    }

    /** Open only HTTPS URLs in the external browser; the plugin cannot launch arbitrary intents. */
    override fun openUrl(url: String): String {
        val uri = runCatching { Uri.parse(url) }.getOrNull()
            ?: return "错误: 授权链接无效"
        if (uri.scheme != "https" || uri.host.isNullOrBlank()) return "错误: 只允许打开 HTTPS 授权链接"
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "ok"
        }.getOrElse { "错误: 无法打开浏览器: ${it.message ?: it::class.simpleName}" }
    }

    /**
     * 代插件调用 GitHub API：宿主拼 URL 并附加已登录的 token，只接受白名单域名；
     * 一切错误都返回 `{"error":"…"}` JSON（不向 JS 抛异常）。
     */
    override fun github(pathOrUrl: String, method: String, headersJson: String, body: String): String {
        val url = resolveGitHubUrl(pathOrUrl)
            ?: return githubError("host.github 只支持 GitHub 官方域名（如 /user 或 https://api.github.com/…）")
        val verb = normalizeGitHubMethod(method)
            ?: return githubError("host.github 不支持的方法: ${method.trim().uppercase()}")
        val token = githubTokenProvider().trim()
        if (token.isEmpty()) return githubError("尚未登录 GitHub，请到 设置 → GitHub 帐号 登录")
        val extraHeaders = parseGitHubHeaders(headersJson)
            ?: return githubError("headersJson 需要是 JSON 对象")

        return runCatching {
            val payload = body.takeUnless { it.isEmpty() || it == "undefined" || it == "null" }
            val contentType = extraHeaders.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value?.toMediaTypeOrNull() ?: "application/json".toMediaType()
            val builder = Request.Builder()
                .url(url)
            extraHeaders.forEach { (key, value) -> builder.header(key, value) }
            // 最后设置 Authorization，保证宿主 token 不被 headersJson 里的同名头覆盖
            builder.header("Authorization", "Bearer $token")
            builder.method(verb, if (verb == "GET") null else (payload ?: "").toRequestBody(contentType))
            val call = http.newCall(builder.build())
            inFlight.add(call)
            try {
                call.execute().use { response ->
                    buildJsonObject {
                        put("status", response.code)
                        putJsonObject("headers") {
                            response.headers.names().take(MAX_HEADERS).forEach { name ->
                                if (isSafeResponseHeader(name)) {
                                    response.headers[name]?.let { headerValue ->
                                        put(name, headerValue.take(MAX_HEADER_CHARS))
                                    }
                                }
                            }
                        }
                        put("body", readCapped(response))
                    }.toString()
                }
            } finally {
                inFlight.remove(call)
            }
        }.getOrElse { githubError("请求失败: ${it.message ?: it::class.simpleName}") }
    }

    /** 只读取响应上限字节，避免大响应/流式响应把内存撑爆（与 HttpFetchTool 共用截断逻辑）。 */
    private fun readCapped(response: Response): String =
        renderCappedBody(readCappedBody(response, MAX_BYTES, MAX_CHARS), "…(已截断)")

    private fun githubError(message: String): String =
        buildJsonObject { put("error", message) }.toString()

    /** Android Keystore AES-256-GCM：密钥不可导出，密文文件位于插件私有目录。 */
    private fun secureKvAlias(): String {
        return secureKvAliasFor(pluginId)
    }

    private fun secureKvKey(): SecretKey {
        val alias = secureKvAlias()
        cachedSecureKeys[alias]?.let { return it }
        synchronized(secureKvLock) {
            cachedSecureKeys[alias]?.let { return it }
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keyStore.getKey(alias, null) as? SecretKey)?.let {
                cachedSecureKeys[alias] = it
                return it
            }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .setKeySize(256)
                    .build()
            )
            return generator.generateKey().also { cachedSecureKeys[alias] = it }
        }
    }

    private fun loadSecureKv(): Map<String, String> {
        if (!secureKvFile.isFile) return emptyMap()
        return runCatching {
            if (secureKvFile.length() > MAX_KV_FILE_BYTES) {
                throw IOException("加密 KV 文件超过上限（${MAX_KV_FILE_BYTES / 1024 / 1024} MB）")
            }
            val packed = secureKvFile.readBytes()
            if (packed.size < 14) throw IOException("加密 KV 文件长度异常")
            val ivSize = packed[0].toInt() and 0xff
            if (ivSize !in 12..16 || packed.size < 1 + ivSize + 16) throw IOException("加密 KV IV 无效")
            val iv = packed.copyOfRange(1, 1 + ivSize)
            val cipherText = packed.copyOfRange(1 + ivSize, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secureKvKey(), javax.crypto.spec.GCMParameterSpec(128, iv))
            val plain = cipher.doFinal(cipherText).toString(Charsets.UTF_8)
            json.decodeFromString(mapSerializer, plain)
        }.getOrElse { error ->
            // 密文存在却无法解密时必须失败关闭；返回空 Map 会让后续 secureKvSet 覆盖唯一的旧凭证。
            AppLog.error(LOG_TAG, "插件 $pluginId 的加密 KV 解密失败；保留原密文并拒绝回退读取明文", error)
            throw IOException("插件加密凭证无法解密；原文件已保留，请勿卸载或覆盖插件数据", error)
        }
    }

    private fun saveSecureKv(map: Map<String, String>) {
        try {
            val plainBytes = json.encodeToString(mapSerializer, map).toByteArray(Charsets.UTF_8)
            if (plainBytes.size + 64L > MAX_KV_FILE_BYTES) {
                throw IOException("加密 KV 写入超过上限（${MAX_KV_FILE_BYTES / 1024 / 1024} MB）")
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secureKvKey())
            val cipherText = cipher.doFinal(plainBytes)
            val iv = cipher.iv ?: throw IOException("Keystore 未返回 GCM IV")
            val packed = byteArrayOf(iv.size.toByte()) + iv + cipherText
            if (packed.size.toLong() > MAX_KV_FILE_BYTES) {
                throw IOException("加密 KV 写入超过上限（${MAX_KV_FILE_BYTES / 1024 / 1024} MB）")
            }
            atomicWriteBytes(secureKvFile, packed)
        } catch (error: Exception) {
            AppLog.error(LOG_TAG, "插件 $pluginId 的加密 KV 写入失败", error)
            throw IOException("插件凭证加密保存失败；原有明文数据未清理", error)
        }
    }

    private fun loadKv(): Map<String, String> =
        readKvOrQuarantine(kvFile, { json.decodeFromString(mapSerializer, it) }) { bad, error ->
            AppLog.error(LOG_TAG, "插件 $pluginId 的 kv.json 解析失败，原文件已另存为 ${bad?.name}", error)
        }

    private fun saveKv(map: Map<String, String>) {
        val encoded = json.encodeToString(mapSerializer, map)
        if (encoded.toByteArray(Charsets.UTF_8).size.toLong() > MAX_KV_FILE_BYTES) {
            throw IOException("插件 KV 写入超过上限（${MAX_KV_FILE_BYTES / 1024 / 1024} MB）")
        }
        try {
            atomicWriteText(kvFile, encoded)
        } catch (e: Exception) {
            AppLog.error(LOG_TAG, "插件 $pluginId 的 kv.json 写入失败", e)
            throw (e as? IOException ?: IOException("插件 KV 写入失败: ${e.message}", e))
        }
    }

    companion object {
        private const val LOG_TAG = "JsPlugin"

        internal fun utf8ByteLength(text: String): Long {
            var bytes = 0L
            var i = 0
            val len = text.length
            while (i < len) {
                val c = text[i].code
                when {
                    c < 0x80 -> bytes += 1L
                    c < 0x800 -> bytes += 2L
                    c in 0xD800..0xDBFF && i + 1 < len && text[i + 1].code in 0xDC00..0xDFFF -> {
                        bytes += 4L
                        i++
                    }
                    else -> bytes += 3L
                }
                i++
            }
            return bytes
        }
        private val cachedSecureKeys = java.util.concurrent.ConcurrentHashMap<String, SecretKey>()

        internal fun secureKvAliasFor(pluginId: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(pluginId.toByteArray(Charsets.UTF_8))
                .take(12)
                .joinToString("") { "%02x".format(it) }
            return "tolvik-plugin-kv-$digest"
        }

        /** 仅清理 AndroidKeyStore 别名与内存缓存，不触碰磁盘目录（用于越界 dir 的安全卸载）。 */
        internal fun clearSecureKeyAliasOnly(pluginId: String) {
            val alias = secureKvAliasFor(pluginId)
            cachedSecureKeys.remove(alias)
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        }
        const val MAX_CHARS = 8000
        const val MAX_BYTES = 32_000L
        const val MAX_HEADERS = 50
        const val MAX_HEADER_CHARS = 2048

        /** 插件供应商对话用：一次回复轻松超过 32KB，这里放宽到 1MB / 256K 字符。 */
        const val PROVIDER_MAX_CHARS = 256 * 1024
        const val PROVIDER_MAX_BYTES = 1024 * 1024L
        const val MAX_STREAM_BYTES = 8 * 1024 * 1024L

        /** 授权结果读取失败 / 未就绪时返回的占位 JSON，与 HostBridge.authResultRead 默认值一致。 */
        const val AUTH_PENDING = "{\"status\":\"pending\",\"bridge\":\"\",\"payload\":{},\"ageMs\":0}"

        private const val MAX_KV_FILE_BYTES = 8L * 1024L * 1024L
        private val fileLocks = java.util.concurrent.ConcurrentHashMap<String, java.lang.ref.WeakReference<Any>>()

        private fun lockForFile(file: File): Any {
            val key = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            while (true) {
                val existingRef = fileLocks[key]
                val existing = existingRef?.get()
                if (existing != null) return existing
                val fresh = Any()
                val freshRef = java.lang.ref.WeakReference(fresh)
                if (existingRef == null) {
                    if (fileLocks.putIfAbsent(key, freshRef) == null) return fresh
                } else {
                    if (fileLocks.replace(key, existingRef, freshRef)) return fresh
                }
            }
        }

        val mapSerializer = MapSerializer(String.serializer(), String.serializer())
    }
}

/**
 * 原子覆盖写：先写同目录 `.tmp` 并 fsync，再 rename 覆盖目标。
 * 写到一半进程被杀时，目标文件仍是上一次的完整内容，不会留下半截 JSON。
 */
internal fun atomicWriteText(target: File, text: String) {
    val tmp = File.createTempFile(target.name + ".", ".tmp", target.parentFile)
    try {
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            throw IOException("rename ${tmp.name} -> ${target.name} 失败")
        }
    } finally {
        if (tmp.exists()) tmp.delete()
    }
}

/**
 * 读 KV 文件；读取或解析失败时把原文件改名为 `<name>.bad-<时间戳>` 隔离并回调 [onCorrupt]，再返回空表。
 * 原文件已移走，所以后续 save 写入空表也不会覆盖掉可能还能人工抢救的旧数据。
 * [onCorrupt] 的第一个参数是隔离后的文件；改名失败时为 null。
 */
internal fun readKvOrQuarantine(
    file: File,
    decode: (String) -> Map<String, String>,
    onCorrupt: (File?, Throwable) -> Unit
): Map<String, String> {
    if (!file.isFile) return emptyMap()
    if (file.length() > 8L * 1024L * 1024L) {
        throw IOException("KV 文件超过 8 MB 上限")
    }
    val raw = file.readText(Charsets.UTF_8)
    return try {
        decode(raw)
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        val bad = File(file.parentFile, file.name + ".bad-" + System.currentTimeMillis())
        onCorrupt(bad.takeIf { file.renameTo(it) }, e)
        emptyMap()
    }
}


/** 二进制原子写入：加密 KV 不以明文字符串经过文件系统。 */
internal fun atomicWriteBytes(target: File, bytes: ByteArray) {
    val tmp = File.createTempFile(target.name + ".", ".tmp", target.parentFile)
    try {
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            throw IOException("rename ${tmp.name} -> ${target.name} 失败")
        }
    } finally {
        if (tmp.exists()) tmp.delete()
    }
}
