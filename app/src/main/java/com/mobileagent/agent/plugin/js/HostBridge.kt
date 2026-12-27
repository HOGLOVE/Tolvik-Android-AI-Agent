package com.mobileagent.agent.plugin.js

/**
 * JS 插件可用的宿主能力。实现由 App 提供（[AndroidHostBridge]），
 * 单测可用假实现（本接口不依赖 Android）。
 */
interface HostBridge {
    fun log(message: String)
    fun kvGet(key: String): String?
    fun kvSet(key: String, value: String)
    fun kvDel(key: String)

    /**
     * 用 Android Keystore 加密的插件私有 KV（保存 OAuth / API Key 等秘密）。
     * 默认实现必须失败关闭：旧宿主不支持加密时，绝不能静默回退到明文 kv.json。
     */
    fun secureKvGet(key: String): String? = null
    fun secureKvSet(key: String, value: String) {
        throw UnsupportedOperationException("宿主不支持 Android Keystore 加密 KV，拒绝明文保存插件凭证")
    }
    fun secureKvDel(key: String) {
        throw UnsupportedOperationException("宿主不支持 Android Keystore 加密 KV，无法安全删除插件凭证")
    }
    /** 插件卸载时清除加密文件与对应 Keystore 密钥；普通实现可忽略。 */
    fun secureKvClear() {}

    fun workspaceList(path: String): String
    fun workspaceRead(path: String): String
    fun workspaceWrite(path: String, content: String): String
    fun http(method: String, url: String, headers: String, body: String): String

    /**
     * 长超时 HTTP：给「插件供应商」的对话 / 模型目录请求用。
     *
     * 默认实现回落到 [http]：既有假实现与老插件不用改代码。
     * App 侧实现应放宽读超时（LLM 思考几十秒很常见）并提高响应体上限
     * （32KB 对一次对话回复远远不够）。
     */
    fun httpLong(method: String, url: String, headers: String, body: String, timeoutMs: Long): String =
        http(method, url, headers, body)

    /**
     * SSE/HTTP 流式响应。Android 实现逐行读取响应并同步回调 onLine；默认实现退化为
     * 一次性 httpLong，供老宿主/测试桥兼容。
     */
    fun httpStream(
        method: String,
        url: String,
        headers: String,
        body: String,
        timeoutMs: Long,
        onLine: (String) -> Unit
    ): String {
        val raw = httpLong(method, url, headers, body, timeoutMs)
        val newline = raw.indexOf('\n')
        if (newline >= 0) onLine(raw.substring(newline + 1))
        return if (newline >= 0) raw.substring(0, newline + 1) else raw
    }

    /**
     * 代理调用 GitHub API：由宿主拼 URL（`/path` 会自动补成 api.github.com，或传白名单内的完整 https 地址）
     * 并附加已登录的 GitHub token；未登录 / 域名不合法时返回 `{"error":"…"}` JSON，不抛异常。
     */
    fun github(pathOrUrl: String, method: String, headersJson: String, body: String): String

    /** Open a user-approved HTTPS authorization page in the system browser. */
    fun openUrl(url: String): String = "错误: 宿主不支持打开外部链接"

    /** Open an HTTPS authorization page inside Tolvik, in an isolated visible WebView. */
    fun openAuthBrowser(url: String): String = "错误: 宿主不支持内置授权浏览器"

    /**
     * 在内置授权浏览器里打开授权页，并声明回传用的 JS 桥别名。
     *
     * [aliasesJson] 是插件自己声明的桥别名 JSON 数组串（如 `["Foo"]`），宿主只在运行时
     * 把它透传给授权浏览器注入 `window.<别名>.postMessage`，**不感知也不特判任何具体插件**；
     * 传空串表示不注入桥（退化为普通的内置浏览器）。
     *
     * 默认实现回落到 [openAuthBrowser]：既有假实现与老插件不用改代码。
     */
    fun openAuthBrowser(url: String, aliasesJson: String): String = openAuthBrowser(url)

    /**
     * 读取授权浏览器回传的登录结果，契约见 `com.mobileagent.browser.AuthBridgeResults.take`。
     *
     * [authUrl] 是插件开始授权时的地址（含 `state` 查询参数），[aliasesJson] 同
     * [openAuthBrowser]。返回 JSON：`{"status":"pending|ok|failed","bridge":"…","payload":{…},"ageMs":n}`。
     *
     * 默认实现恒返回 pending：老宿主 / 假实现不用改代码，插件会一直轮询到超时。
     */
    fun authResultRead(authUrl: String, aliasesJson: String): String =
        "{\"status\":\"pending\",\"bridge\":\"\",\"payload\":{},\"ageMs\":0}"

    /**
     * 中止本桥接**所有当前在途**的 HTTP 调用（通常是被 [JsRuntime] 判定超时之后）。
     *
     * JS 调用是同步的：脚本在 Rhino 线程里阻塞在网络 IO 上时，既不会检查墙钟也不会响应
     * `Thread.interrupt`，只靠超时返回会让 OkHttp 连接和那个 daemon 线程一直挂着。
     * [JsRuntime] 在判定超时后回调本方法，实现方应 `call.cancel()` 掉在飞的请求。
     *
     * 默认空实现：避免所有假实现与老插件被迫改代码。
     */
    fun abortInFlight() {}
}
