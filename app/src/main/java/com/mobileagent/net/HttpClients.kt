package com.mobileagent.net

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 全进程共享的 OkHttp 基础设施。
 *
 * 背景：项目里原本分散着 8 个各自 `OkHttpClient.Builder().build()` 的客户端（对话、流式、
 * 插件、MCP、GitHub OAuth、网页读取、http_fetch、声明式插件工具）。每个 client 自带一套
 * 连接池与 [okhttp3.Dispatcher] 线程池——同一个 host 的 TLS 会话、HTTP/2 连接、DNS 结果
 * 都各存一份。慢网络上（弱网、跨境 API）每轮对话多付一次握手，线程池也按 client 数量翻倍。
 *
 * 收敛方式：所有客户端一律从 [base] `newBuilder()` 派生。OkHttp 的 `newBuilder()` 是浅拷贝，
 * 派生出的 client 与 [base] **共享**同一个 `ConnectionPool` 与 `Dispatcher`，因此连接与线程
 * 只此一份；各调用方在自己那条 builder 上覆写的超时、`dns(SafeDns())`、拦截器、重定向策略
 * 仍然只作用于自己，互不干扰。
 *
 * 刻意**不在这里设任何超时**（除 connect 的兜底 30s）：各处的 read/write/callTimeout 差异
 * 是带理由的（流式推理要 600s、网页读取要 20s 硬上限），统一成一套会改变既有行为。
 * 新代码若不关心超时，继承这里的 connect 兜底即可；没显式设置的项仍是 OkHttp 默认值
 * （read/write 10s、call 0 即不限），与拆分前逐字节一致。
 */
object HttpClients {

    /**
     * 共享地基。仅此一次 `build()`，其余客户端全部由它派生。
     *
     * connect 30s 是兜底而非限制：现有 8 处都显式设了自己的 connectTimeout，
     * 这条只对将来新增、未指定 connect 的调用方生效，不会改变任何现存路径的行为。
     */
    val base: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            // 缩短空闲连接保活至 45s（低于常见 5G NAT / 反向代理 60s 静默回收阈值），
            // 避免长工具执行后 HTTP/1.1 连接池残留半开 socket 触发 Broken pipe。
            .connectionPool(ConnectionPool(5, 45, TimeUnit.SECONDS))
            // HTTP/2 协议帧心跳：防止息屏/移动网络 NAT 静默回收空闲长连接导致复用瞬间报网络错误。
            .pingInterval(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** 清空共享连接池中的全部空闲连接（瞬时断网/Broken pipe 重试前调用，强制新握手）。 */
    fun evictIdleConnections() {
        base.connectionPool.evictAll()
    }

    /** 从共享地基派生一条 builder，调用方在其上覆写差异项后 `build()`。 */
    fun newBuilder(): OkHttpClient.Builder = base.newBuilder()
}
