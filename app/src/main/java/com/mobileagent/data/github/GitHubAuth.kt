package com.mobileagent.data.github

import com.mobileagent.net.ERROR_BODY_MAX_BYTES
import com.mobileagent.net.HttpClients
import com.mobileagent.net.invokeOnCancellation
import com.mobileagent.net.readBodyBounded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** 设备码流程默认申请的权限：只读基本资料（权限最小化）。 */
const val GITHUB_DEFAULT_SCOPE = "read:user"

private const val DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"

/** slow_down 响应未带 interval 时的加长步长（GitHub 要求至少 +5 秒）。 */
private const val SLOW_DOWN_STEP_SECONDS = 5

/**
 * 设备码申请失败时的重试次数。
 *
 * 理由：`github.com`（与 `api.github.com` 不是同一台前端）在国内网络下经常单次连不通，
 * 同一条请求隔一两秒重发往往就能成功；不重试时用户看到的是第一次超时就没下文。
 * 重发是安全的——每次都会新建一个 device code，旧的那份自然过期，不会串号。
 */
private const val DEVICE_CODE_ATTEMPTS = 3

/** 重试间隔（毫秒）：逐次拉长，别把一次瞬时抖动放大成三连失败。 */
private const val DEVICE_CODE_RETRY_DELAY_MS = 1200L

private val githubJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

/** 设备码申请表单：client_id + scope（由调用方编码为表单请求体）。 */
fun deviceCodeForm(clientId: String, scope: String = GITHUB_DEFAULT_SCOPE): List<Pair<String, String>> =
    listOf("client_id" to clientId, "scope" to scope)

/** 设备码轮询（换 token）表单：client_id + device_code + grant_type。 */
fun deviceTokenForm(clientId: String, deviceCode: String): List<Pair<String, String>> =
    listOf(
        "client_id" to clientId,
        "device_code" to deviceCode,
        "grant_type" to DEVICE_GRANT_TYPE
    )

/** 轮询一次之后的判定。 */
sealed interface PollDecision {
    /** 用户已授权，拿到 access_token。 */
    data class Success(val accessToken: String) : PollDecision

    /** authorization_pending：用户还没操作，按当前间隔继续。 */
    data object Pending : PollDecision

    /** slow_down：轮询太快，间隔至少再加 [addSeconds] 秒。 */
    data class SlowDown(val addSeconds: Int) : PollDecision

    /** 终止：expired_token / access_denied / 其它错误码。 */
    data class Terminated(val error: String) : PollDecision
}

/**
 * 解析轮询响应，决定下一步。无法解析的响应（限流页面、瞬时异常等）按
 * [PollDecision.Pending] 处理——已开始的授权不该被一次瞬时异常打断，由调用方按
 * expires_in 兜底超时。
 */
fun pollDecision(raw: String): PollDecision {
    val response = runCatching { githubJson.decodeFromString(TokenResponse.serializer(), raw) }
        .getOrNull() ?: return PollDecision.Pending
    if (response.accessToken.isNotBlank()) return PollDecision.Success(response.accessToken)
    return when (val error = response.error.orEmpty()) {
        "", "authorization_pending" -> PollDecision.Pending
        "slow_down" -> PollDecision.SlowDown(
            response.interval?.takeIf { it > 0 } ?: SLOW_DOWN_STEP_SECONDS
        )
        else -> PollDecision.Terminated(error)
    }
}

/** 令牌脱敏：保留前 4 与后 4 位、中间用 … 省略；过短（≤8 位）整体隐藏。 */
fun maskToken(token: String): String {
    val value = token.trim()
    return when {
        value.isEmpty() -> ""
        value.length <= 8 -> "…"
        else -> value.take(4) + "…" + value.takeLast(4)
    }
}

/** 从 /user 响应解析账号信息；缺 login 视为无效返回 null，name/avatar 缺省为空串。 */
fun parseAccount(raw: String): GitHubAccount? = runCatching {
    githubJson.decodeFromString(GitHubUserResponse.serializer(), raw).let { user ->
        user.login.takeIf { it.isNotBlank() }?.let { login ->
            GitHubAccount(
                login = login,
                name = user.name.orEmpty().trim(),
                avatarUrl = user.avatarUrl.orEmpty()
            )
        }
    }
}.getOrNull()

/** 从错误响应体里挑出可读描述（GitHub 用 message 或 error_description），取不到就截断原文。 */
fun errorDetail(raw: String, limit: Int = 200): String {
    val body = raw.trim()
    if (body.isEmpty()) return ""
    val message = runCatching {
        val obj = githubJson.parseToJsonElement(body) as? JsonObject ?: return@runCatching null
        val node = obj["message"] ?: obj["error_description"]
        (node as? JsonPrimitive)?.contentOrNull
    }.getOrNull()
    return (message ?: body).take(limit)
}

/**
 * 把网络异常翻译成用户能据此行动的一句话。
 *
 * 为什么要这一步：`github.com` 与 `api.github.com` 在国内网络下的可达性完全不同（前者常被
 * 单点阻断、后者基本可用）。之前界面直接显示 `failed to connect to github.com/…`，用户既看
 * 不出是网络问题，也不知道「改用访问令牌」这条备选路径。这里按异常类型给出可执行的提示。
 *
 * @param raw 原始异常描述，附加在末尾便于排查
 */
fun connectFailureHint(raw: String): String = when {
    raw.contains("timeout", ignoreCase = true) ||
        raw.contains("timed out", ignoreCase = true) ||
        // 部分 OkHttp/系统栈只抛裸的 "ETIMEDOUT"，没有空格也没有 "timeout" 子串
        raw.contains("ETIMEDOUT", ignoreCase = true) ||
        raw.contains("ConnectException", ignoreCase = true) ->
        "连不上 github.com（连接超时）。这条设备码通道经常被网络阻断；" +
            "可以改用上面的访问令牌（PAT）登录，它走的是 api.github.com，通常可用。"
    raw.contains("UnknownHost", ignoreCase = true) ||
        raw.contains("Unable to resolve host", ignoreCase = true) ->
        "域名解析失败，请检查当前网络或代理设置。"
    raw.contains("SSL", ignoreCase = true) ||
        raw.contains("certificate", ignoreCase = true) ->
        "HTTPS 握手失败（可能被网络中间设备拦截），请更换网络后重试。"
    else -> ""
}

/**
 * GitHub 帐号登录：PAT 校验 + OAuth 设备码流程（无需 client secret）。
 * 网络调用自己切 IO；协程取消会同步取消底层 HTTP 调用。
 */
class GitHubAuth(
    private val http: OkHttpClient = defaultClient()
) {

    /** GET /user：校验令牌并取账号信息；令牌无效/网络失败抛出 [IOException]。 */
    suspend fun fetchUser(token: String): GitHubAccount {
        val request = Request.Builder()
            .url("$API_BASE/user")
            .header("Authorization", "Bearer ${token.trim()}")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .build()
        return parseAccount(execute(request)) ?: throw IOException("响应缺少 login 字段")
    }

    /** POST /login/device/code：申请设备码与 user_code。 */
    suspend fun requestDeviceCode(clientId: String): DeviceCodeResponse {
        val request = Request.Builder()
            .url(DEVICE_CODE_URL)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(formBody(deviceCodeForm(clientId.trim())))
            .build()
        val body = executeWithRetry(request, DEVICE_CODE_ATTEMPTS)
        val response = runCatching {
            githubJson.decodeFromString(DeviceCodeResponse.serializer(), body)
        }.getOrNull() ?: throw IOException("无法解析设备码响应：${errorDetail(body)}")
        if (!response.error.isNullOrBlank()) {
            throw IOException(response.errorDescription ?: response.error)
        }
        if (response.deviceCode.isBlank() || response.userCode.isBlank()) {
            throw IOException("设备码响应缺少必要字段")
        }
        return response
    }

    /**
     * 只对「连不上」类失败重试：连接超时 / DNS / 握手。拿到 HTTP 响应（含 4xx）不重试——
     * 那是服务端明确答复（比如 client_id 无效），重发只会让用户多等。
     */
    private suspend fun executeWithRetry(request: Request, attempts: Int): String {
        var lastError: IOException? = null
        repeat(attempts.coerceAtLeast(1)) { index ->
            try {
                return execute(request)
            } catch (e: IOException) {
                if (!isTransientConnectFailure(e) || index == attempts - 1) throw e
                lastError = e
                delay(DEVICE_CODE_RETRY_DELAY_MS * (index + 1))
            }
        }
        throw lastError ?: IOException("设备码请求失败")
    }

    private fun isTransientConnectFailure(e: IOException): Boolean =
        e is SocketTimeoutException || e is UnknownHostException ||
            e.cause is SocketTimeoutException || e.cause is UnknownHostException ||
            (e.message?.contains("timeout", ignoreCase = true) == true) ||
            (e.message?.contains("Failed to connect", ignoreCase = true) == true) ||
            (e.message?.contains("Connection reset", ignoreCase = true) == true)

    /** POST /login/oauth/access_token：轮询一次，返回下一步判定。 */
    suspend fun pollToken(clientId: String, deviceCode: String): PollDecision =
        pollDecision(
            execute(
                Request.Builder()
                    .url(ACCESS_TOKEN_URL)
                    .header("Accept", "application/json")
                    .header("User-Agent", USER_AGENT)
                    .post(formBody(deviceTokenForm(clientId.trim(), deviceCode)))
                    .build()
            )
        )

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        val call = http.newCall(request)
        // 协程进入 Cancelling 时立即关闭底层 socket，避免普通 invokeOnCompletion 等到 execute() 返回才触发
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCancellation {
            call.cancel()
        }
        try {
            call.execute().use { response ->
                val body = readBodyBounded(response, ERROR_BODY_MAX_BYTES)
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}: ${errorDetail(body)}")
                }
                body
            }
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun formBody(pairs: List<Pair<String, String>>): FormBody =
        FormBody.Builder().apply {
            pairs.forEach { (name, value) -> add(name, value) }
        }.build()

    companion object {
        private const val API_BASE = "https://api.github.com"
        private const val DEVICE_CODE_URL = "https://github.com/login/device/code"
        private const val ACCESS_TOKEN_URL = "https://github.com/login/oauth/access_token"
        private const val USER_AGENT = "Tolvik"

        /** 与项目其它 HTTP 客户端一致：短超时，避免轮询被慢连接拖住。 */
        fun defaultClient(): OkHttpClient = HttpClients.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
