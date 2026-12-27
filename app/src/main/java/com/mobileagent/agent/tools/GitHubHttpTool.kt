package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolTrust
import com.mobileagent.util.asTextOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.mobileagent.model.ToolResult

/** auth=github 与插件桥 host.github 允许访问的 GitHub 官方域名（严格 host 相等，防 api.github.com.evil.com）。 */
internal val GITHUB_OFFICIAL_HOSTS = setOf(
    "api.github.com",
    "github.com",
    "raw.githubusercontent.com",
    "uploads.github.com"
)

/** 插件桥 host.github 允许的方法。 */
internal val GITHUB_METHODS = setOf("GET", "POST", "PATCH", "PUT", "DELETE")

/**
 * 完整 URL 是否为白名单内的 https 地址。
 * 用 OkHttp 自己的解析器取 host（而不是另写一套解析），保证校验与真正发请求时看到的是同一个地址。
 */
internal fun isGitHubHttpsUrl(url: String): Boolean {
    val parsed = url.trim().toHttpUrlOrNull() ?: return false
    return parsed.scheme == "https" && parsed.host.lowercase() in GITHUB_OFFICIAL_HOSTS
}

/** 把 `/path` 或完整 GitHub URL 解析成白名单内的地址；不合法返回 null（不接受其它域名）。 */
internal fun resolveGitHubUrl(pathOrUrl: String): String? {
    val value = pathOrUrl.trim()
    if (value.isEmpty()) return null
    val candidate = if (value.startsWith("/")) "https://api.github.com$value" else value
    return candidate.takeIf { isGitHubHttpsUrl(it) }
}

/** 规范化 host.github 的方法参数：空 / undefined / null → GET；不在允许集内返回 null。 */
internal fun normalizeGitHubMethod(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty() || value == "undefined" || value == "null") return "GET"
    return value.uppercase().takeIf { it in GITHUB_METHODS }
}

/** 解析 host.github 的 headersJson：空 / undefined / null → 空表；非法 JSON 返回 null。 */
internal fun parseGitHubHeaders(raw: String?): Map<String, String>? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty() || value == "undefined" || value == "null") return emptyMap()
    return runCatching {
        Json.parseToJsonElement(value).jsonObject
            .mapNotNull { (key, element) -> (element as? JsonPrimitive)?.contentOrNull?.let { key to it } }
            .toMap()
    }.getOrNull()
}

/** 返回给插件的响应头过滤：Cookie 类属于敏感头，不暴露给脚本。 */
internal fun isSafeResponseHeader(name: String): Boolean =
    !name.equals("set-cookie", ignoreCase = true) && !name.equals("set-cookie2", ignoreCase = true)

/** 在请求头文本末尾追加 Authorization（HttpFetchTool 逐行解析并用 header() 覆盖同名头，最后一行生效）。 */
internal fun injectGitHubAuthorization(headers: String, token: String): String {
    val base = headers.trimEnd('\n')
    val line = "Authorization: Bearer $token"
    return if (base.isEmpty()) line else base + "\n" + line
}

/**
 * 给 http_fetch 附加 auth=github：把已登录的 GitHub token 作为 Authorization 头注入，
 * 且只对 GitHub 官方域名生效；不传 auth 时行为与原来完全一致。
 */
class GitHubAuthHttpFetchTool(
    private val delegate: AgentTool,
    private val tokenProvider: () -> String
) : AgentTool {

    override val name = delegate.name
    override val description = delegate.description +
        "；auth 传 \"github\" 时自动携带已登录的 GitHub token，只对 GitHub 官方域名生效"
    override val requiredArgs = delegate.requiredArgs
    override val isReadOnly = delegate.isReadOnly

    /** 转发给同一个人 http_fetch，响应正文同样来自外部（1.23.44）。 */
    override val trust: ToolTrust = ToolTrust.UNTRUSTED

    override fun properties(): JsonObject = buildJsonObject {
        delegate.properties().forEach { (key, value) -> put(key, value) }
        putJsonObject("auth") {
            put("type", "string")
            put(
                "description",
                "设为 github 时自动携带已登录的 GitHub token；只对 GitHub 官方域名" +
                    "（api.github.com / github.com / raw.githubusercontent.com / uploads.github.com）的 https 地址生效"
            )
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        val auth = args["auth"].asTextOrNull()?.trim().orEmpty()
        if (auth.isEmpty()) return delegate.invoke(args)
        if (auth != "github") return ToolResult.error("auth 只支持 \"github\"")

        val url = args["url"].asTextOrNull()?.trim().orEmpty()
        if (!isGitHubHttpsUrl(url)) return ToolResult.error("auth=github 只能用于 GitHub 官方域名")

        val token = tokenProvider().trim()
        if (token.isEmpty()) return ToolResult.error("尚未登录 GitHub，请到 设置 → GitHub 帐号 登录")

        val headers = injectGitHubAuthorization(args["headers"].asTextOrNull().orEmpty(), token)
        val forwarded = JsonObject(
            args.toMutableMap().apply {
                remove("auth")
                put("headers", JsonPrimitive(headers))
            }
        )
        return delegate.invoke(forwarded)
    }
}
