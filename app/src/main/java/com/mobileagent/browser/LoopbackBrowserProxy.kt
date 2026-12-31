package com.mobileagent.browser

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal const val BROWSER_PROXY_AUTH_REALM = "Tolvik Browser Proxy"

/**
 * Fail-closed loopback HTTP proxy used by [BrowserProxyController] for WebView traffic.
 *
 * It does not install itself into WebView. The controller configures the process proxy and the
 * BrowserEngine WebViewClient answers its proxy-auth challenge with [Endpoint.username] / [Endpoint.password].
 * HTTP is forwarded as a single request per connection; HTTPS is a byte-for-byte CONNECT tunnel,
 * so TLS SNI and certificate verification remain end-to-end (there is no TLS MITM).
 *
 * IMPORTANT: every outbound socket is connected to an InetAddress returned by
 * BrowserProxyTargetPolicy. The hostname is never resolved again after validation.
 */
internal class LoopbackBrowserProxy(
    private val resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val connector: (InetAddress, Int, Int) -> Socket = { address, port, timeoutMs ->
        Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(address, port), timeoutMs)
        }
    },
    private val allowedHttpPorts: Set<Int> = setOf(80, 8080),
    private val allowedConnectPorts: Set<Int> = setOf(443),
    private val connectTimeoutMs: Int = 8_000,
    private val clientReadTimeoutMs: Int = 20_000,
    private val tunnelIdleTimeoutMs: Int = 60_000,
    private val dnsTimeoutMs: Long = 5_000,
    private val maxHeaderBytes: Int = 32 * 1024,
    private val maxHeaderCount: Int = 100,
    private val maxBodyBytes: Long = 64L * 1024 * 1024,
    private val maxResponseBytes: Long = 128L * 1024 * 1024,
    private val workerCount: Int = 12,
    private val queueCapacity: Int = 8
) : Closeable {

    internal class Endpoint(
        val host: String,
        val port: Int,
        val username: String,
        val password: String
    ) {
        val authority: String get() = "$host:$port"
        override fun toString(): String = "Endpoint(host=$host, port=$port, username=$username, password=<redacted>)"
    }

    private data class Header(val name: String, val value: String)
    private data class Request(
        val method: String,
        val target: String,
        val version: String,
        val headers: List<Header>
    )
    private data class Destination(val host: String, val port: Int, val pathAndQuery: String)

    private class ProxyFailure(val status: Int, message: String) : IOException(message)

    init {
        require(workerCount in 1..64)
        require(queueCapacity in 1..128)
        require(connectTimeoutMs > 0 && clientReadTimeoutMs > 0 && tunnelIdleTimeoutMs > 0 && dnsTimeoutMs > 0)
        require(maxHeaderBytes in 1024..256 * 1024 && maxHeaderCount in 1..512)
        require(maxBodyBytes > 0 && maxResponseBytes > 0)
        require(allowedHttpPorts.all { it in 1..65535 } && allowedConnectPorts.all { it in 1..65535 })
    }

    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    // Resolver calls can block inside platform DNS code; isolate and bound them rather than
    // allowing all proxy workers to get stuck on an unreachable resolver.
    private val dnsExecutor = ThreadPoolExecutor(
        4, 4, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8), daemonFactory("TolvikProxyDns"),
        ThreadPoolExecutor.AbortPolicy()
    )
    private val random = SecureRandom()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var executor: ThreadPoolExecutor? = null
    @Volatile private var expectedCredential: ByteArray? = null

    @Synchronized
    fun start(): Endpoint {
        check(started.compareAndSet(false, true)) { "代理实例只能启动一次" }
        check(!closed.get()) { "代理已关闭" }
        val tokenBytes = ByteArray(32).also(random::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
        val credential = "tolvik:$token"
        expectedCredential = credential.toByteArray(StandardCharsets.US_ASCII)

        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val listener = ServerSocket()
        try {
            listener.reuseAddress = false
            listener.bind(InetSocketAddress(loopback, 0), queueCapacity)
            val pool = ThreadPoolExecutor(
                workerCount,
                workerCount,
                0L,
                TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(queueCapacity),
                daemonFactory("TolvikProxyWorker"),
                ThreadPoolExecutor.AbortPolicy()
            )
            server = listener
            executor = pool
            acceptThread = daemonFactory("TolvikProxyAccept").newThread { acceptLoop(listener, pool) }
                .also(Thread::start)
            return Endpoint("127.0.0.1", listener.localPort, "tolvik", token)
        } catch (error: Throwable) {
            runCatching { listener.close() }
            expectedCredential = null
            closed.set(true)
            throw error
        }
    }

    private fun acceptLoop(listener: ServerSocket, pool: ThreadPoolExecutor) {
        while (!closed.get()) {
            val client = try {
                listener.accept()
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (closed.get()) break else continue
            }
            try {
                client.tcpNoDelay = true
                client.soTimeout = clientReadTimeoutMs
                activeSockets.add(client)
                pool.execute { handleClient(client) }
            } catch (_: RejectedExecutionException) {
                activeSockets.remove(client)
                runCatching { client.close() }
            } catch (_: SocketException) {
                activeSockets.remove(client)
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(client: Socket) {
        val input = runCatching { BufferedInputStream(client.getInputStream()) }.getOrNull()
        val output = runCatching { BufferedOutputStream(client.getOutputStream()) }.getOrNull()
        if (input == null || output == null) {
            activeSockets.remove(client)
            runCatching { client.close() }
            return
        }
        try {
            val request = readRequest(input)
            if (!authorized(request.headers)) {
                writeEmptyResponse(output, 407, "Proxy Authentication Required", listOf(
                    "Proxy-Authenticate" to "Basic realm=\"$BROWSER_PROXY_AUTH_REALM\""
                ))
                return
            }
            if (request.method == "CONNECT") {
                handleConnect(request, client, input, output)
            } else {
                handleHttp(request, input, output)
            }
        } catch (failure: ProxyFailure) {
            runCatching { writeEmptyResponse(output, failure.status, reason(failure.status)) }
        } catch (_: java.net.SocketTimeoutException) {
            runCatching { writeEmptyResponse(output, 408, "Request Timeout") }
        } catch (_: Exception) {
            runCatching { writeEmptyResponse(output, 502, "Bad Gateway") }
        } finally {
            activeSockets.remove(client)
            runCatching { client.close() }
        }
    }

    private fun readRequest(input: BufferedInputStream): Request {
        val first = readCrlfLine(input, minOf(maxHeaderBytes, 8 * 1024)) ?: throw ProxyFailure(400, "empty request")
        val parts = first.split(' ')
        if (parts.size != 3 || parts.any { it.isEmpty() }) throw ProxyFailure(400, "bad request line")
        val method = parts[0]
        if (!METHOD_REGEX.matches(method)) {
            throw ProxyFailure(400, "bad method")
        }
        if (parts[2] != "HTTP/1.1" && parts[2] != "HTTP/1.0") throw ProxyFailure(400, "bad version")
        val headers = readHeaders(input)
        if (headers.count { it.name.equals("Proxy-Authorization", true) } > 1) {
            throw ProxyFailure(400, "duplicate proxy authorization")
        }
        if (headers.count { it.name.equals("Host", true) } > 1) throw ProxyFailure(400, "duplicate host")
        return Request(method, parts[1], parts[2], headers)
    }

    private fun readHeaders(input: BufferedInputStream): List<Header> {
        val result = ArrayList<Header>()
        var consumed = 0
        while (true) {
            val line = readCrlfLine(input, maxHeaderBytes - consumed) ?: throw ProxyFailure(400, "truncated headers")
            consumed += line.length + 2
            if (consumed > maxHeaderBytes) throw ProxyFailure(431, "headers too large")
            if (line.isEmpty()) return result
            if (result.size >= maxHeaderCount) throw ProxyFailure(431, "too many headers")
            if (line[0] == ' ' || line[0] == '\t') throw ProxyFailure(400, "folded header rejected")
            val colon = line.indexOf(':')
            if (colon <= 0) throw ProxyFailure(400, "malformed header")
            val name = line.substring(0, colon)
            if (!HEADER_NAME_REGEX.matches(name)) throw ProxyFailure(400, "bad header name")
            val value = line.substring(colon + 1).trim(' ', '\t')
            result += Header(name, value)
        }
    }

    private fun readCrlfLine(input: BufferedInputStream, limit: Int): String? {
        if (limit <= 0) throw ProxyFailure(431, "line too large")
        val bytes = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next < 0) {
                if (bytes.size() == 0) return null
                throw ProxyFailure(400, "truncated line")
            }
            if (next == 13) {
                if (input.read() != 10) throw ProxyFailure(400, "invalid line ending")
                return bytes.toString(StandardCharsets.ISO_8859_1.name())
            }
            if (next == 10 || next == 0 || (next < 32 && next != 9) || next == 127) {
                throw ProxyFailure(400, "control character in line")
            }
            if (bytes.size() >= limit) throw ProxyFailure(431, "line too large")
            bytes.write(next)
        }
        throw ProxyFailure(431, "line too large")
    }

    private fun authorized(headers: List<Header>): Boolean {
        val value = headers.firstOrNull { it.name.equals("Proxy-Authorization", true) }?.value ?: return false
        val space = value.indexOf(' ')
        if (space <= 0 || !value.substring(0, space).equals("Basic", true)) return false
        val decoded = runCatching { Base64.getDecoder().decode(value.substring(space + 1).trim()) }.getOrNull()
            ?: return false
        val expected = expectedCredential ?: return false
        return MessageDigest.isEqual(expected, decoded)
    }

    private fun handleHttp(request: Request, clientInput: BufferedInputStream, clientOutput: BufferedOutputStream) {
        if (request.method !in HTTP_METHODS) throw ProxyFailure(405, "method not allowed")
        if (request.headers.any { it.name.equals("Expect", true) }) throw ProxyFailure(417, "expectation unsupported")
        if (request.headers.any { it.name.equals("Upgrade", true) }) throw ProxyFailure(501, "upgrade unsupported")
        val transferEncoding = request.headers.filter { it.name.equals("Transfer-Encoding", true) }
        val contentLengths = request.headers.filter { it.name.equals("Content-Length", true) }
        if (transferEncoding.size > 1 || contentLengths.size > 1 || (transferEncoding.isNotEmpty() && contentLengths.isNotEmpty())) {
            throw ProxyFailure(400, "ambiguous request body framing")
        }
        val contentLengthText = contentLengths.singleOrNull()?.value
        val contentLength = contentLengthText?.takeIf { it.matches(Regex("[0-9]{1,19}")) }?.toLongOrNull()
        if (contentLengths.isNotEmpty() && (contentLength == null || contentLength < 0)) throw ProxyFailure(400, "invalid content length")
        if (contentLength != null && contentLength > maxBodyBytes) throw ProxyFailure(413, "request body too large")
        val chunked = transferEncoding.singleOrNull()?.value?.equals("chunked", true) == true
        if (transferEncoding.isNotEmpty() && !chunked) throw ProxyFailure(501, "transfer coding unsupported")

        val connectionTokens = request.headers
            .filter { it.name.equals("Connection", true) }
            .flatMap { it.value.split(',') }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        if (connectionTokens.any { it in FRAMING_OR_ROUTING_HEADERS } ||
            connectionTokens.any { !it.matches(Regex("[a-z0-9!#$%&'*+.^_`|~-]+")) }) {
            throw ProxyFailure(400, "unsafe Connection header token")
        }

        val destination = parseHttpDestination(request.target)
        if (destination.port !in allowedHttpPorts) throw ProxyFailure(403, "HTTP port denied")
        val target = resolveTarget(destination.host, destination.port)

        val upstream = connect(target)
        activeSockets.add(upstream)
        upstream.soTimeout = tunnelIdleTimeoutMs
        try {
            upstream.use { socket ->
                val output = BufferedOutputStream(socket.getOutputStream())
                output.write("${request.method} ${destination.pathAndQuery} ${request.version}\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                request.headers.forEach { header ->
                    val lower = header.name.lowercase()
                    if (lower !in connectionTokens && lower !in HOP_BY_HOP_HEADERS &&
                        lower != "host" && lower != "proxy-authorization" && lower != "proxy-connection") {
                        output.write("${header.name}: ${header.value}\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                    }
                }
                output.write("Host: ${formatHost(destination.host, destination.port, 80)}\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                if (chunked) output.write("Transfer-Encoding: chunked\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                output.write("Connection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                output.flush()
                when {
                    chunked -> copyChunkedBody(clientInput, output)
                    contentLength != null && contentLength > 0 -> copyFixedBody(clientInput, output, contentLength)
                }
                output.flush()
                val upstreamInput = BufferedInputStream(socket.getInputStream())
                copyResponseBounded(upstreamInput, clientOutput)
                clientOutput.flush()
            }
        } finally {
            activeSockets.remove(upstream)
        }
    }

    private fun handleConnect(
        request: Request,
        client: Socket,
        clientInput: BufferedInputStream,
        clientOutput: BufferedOutputStream
    ) {
        if (request.headers.any { it.name.equals("Content-Length", true) && it.value != "0" } ||
            request.headers.any { it.name.equals("Transfer-Encoding", true) }) {
            throw ProxyFailure(400, "CONNECT body rejected")
        }
        val (host, port) = parseConnectAuthority(request.target)
        if (port !in allowedConnectPorts) throw ProxyFailure(403, "CONNECT port denied")
        val target = resolveTarget(host, port)
        val upstream = connect(target)
        activeSockets.add(upstream)
        try {
            upstream.soTimeout = tunnelIdleTimeoutMs
            client.soTimeout = tunnelIdleTimeoutMs
            clientOutput.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: Tolvik\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            clientOutput.flush()
            tunnel(client, clientInput, clientOutput, upstream)
        } finally {
            activeSockets.remove(upstream)
            runCatching { upstream.close() }
        }
    }

    private data class ValidatedTarget(val host: String, val port: Int, val addresses: List<InetAddress>)

    private val inFlightDns = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.Future<Array<InetAddress>>>()

    private fun resolveWithTimeout(host: String): Array<InetAddress> {
        val key = host.lowercase()
        val future = inFlightDns.computeIfAbsent(key) {
            try {
                dnsExecutor.submit<Array<InetAddress>> { resolver(host) }
            } catch (error: RejectedExecutionException) {
                throw IOException("DNS worker limit reached", error)
            }
        }
        return try {
            future.get(dnsTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            throw IOException("DNS lookup timed out", error)
        } catch (error: ExecutionException) {
            throw IOException("DNS lookup failed", error.cause)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("DNS lookup interrupted", error)
        } finally {
            if (future.isDone) inFlightDns.remove(key, future)
        }
    }

    private fun resolveTarget(host: String, port: Int): ValidatedTarget {
        val decision = BrowserProxyTargetPolicy.resolvePublic(host, ::resolveWithTimeout)
        if (!decision.allowed || decision.addresses.isEmpty()) throw ProxyFailure(403, "target address denied")
        return ValidatedTarget(host, port, decision.addresses.toList())
    }

    /** Connects only to the exact validated InetAddress objects; hostname resolution is not repeated. */
    private fun connect(target: ValidatedTarget): Socket {
        var lastError: Exception? = null
        for (address in target.addresses) {
            var socket: Socket? = null
            try {
                socket = connector(address, target.port, connectTimeoutMs)
                if (!socket.isConnected || socket.isClosed) throw IOException("connector returned an unconnected socket")
                return socket
            } catch (error: Exception) {
                runCatching { socket?.close() }
                lastError = error
            }
        }
        throw ProxyFailure(502, "all validated target addresses failed to connect: ${lastError?.javaClass?.simpleName ?: "unknown"}")
    }

    private fun parseHttpDestination(raw: String): Destination {
        val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: throw ProxyFailure(400, "invalid absolute URL")
        if (!uri.isAbsolute || !uri.scheme.equals("http", true) || uri.rawAuthority == null || uri.host.isNullOrBlank() ||
            uri.rawUserInfo != null || uri.rawFragment != null) throw ProxyFailure(400, "only absolute-form HTTP URLs are accepted")
        val port = if (uri.port == -1) 80 else uri.port
        if (port !in 1..65535) throw ProxyFailure(400, "invalid destination port")
        val host = uri.host.removePrefix("[").removeSuffix("]")
        if (host.isBlank()) throw ProxyFailure(400, "invalid destination host")
        val path = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val pathAndQuery = path + (uri.rawQuery?.let { "?$it" } ?: "")
        if (!pathAndQuery.startsWith('/') || pathAndQuery.any { it == '\r' || it == '\n' }) throw ProxyFailure(400, "invalid request target")
        return Destination(host, port, pathAndQuery)
    }

    private fun parseConnectAuthority(raw: String): Pair<String, Int> {
        val host: String
        val portText: String
        if (raw.startsWith('[')) {
            val end = raw.indexOf(']')
            if (end <= 1 || end + 1 >= raw.length || raw[end + 1] != ':') throw ProxyFailure(400, "invalid CONNECT authority")
            host = raw.substring(1, end)
            portText = raw.substring(end + 2)
        } else {
            val colon = raw.lastIndexOf(':')
            if (colon <= 0 || raw.indexOf(':') != colon) throw ProxyFailure(400, "invalid CONNECT authority")
            host = raw.substring(0, colon)
            portText = raw.substring(colon + 1)
        }
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: throw ProxyFailure(400, "invalid CONNECT port")
        if (host.isBlank() || host.any { it.isWhitespace() || it == '/' || it == '@' }) throw ProxyFailure(400, "invalid CONNECT host")
        return host to port
    }

    private fun formatHost(host: String, port: Int, defaultPort: Int): String {
        val rendered = if (host.contains(':')) "[$host]" else host
        return if (port == defaultPort) rendered else "$rendered:$port"
    }

    private fun copyFixedBody(input: BufferedInputStream, output: BufferedOutputStream, length: Long) {
        var remaining = length
        val buffer = ByteArray(8192)
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw ProxyFailure(400, "truncated request body")
            output.write(buffer, 0, count)
            remaining -= count
        }
    }

    private fun copyChunkedBody(input: BufferedInputStream, output: BufferedOutputStream) {
        var total = 0L
        var trailerCount = 0
        var chunkCount = 0
        while (true) {
            chunkCount++
            if (chunkCount > MAX_CHUNK_COUNT) throw ProxyFailure(413, "too many request chunks")
            val line = readCrlfLine(input, 1024) ?: throw ProxyFailure(400, "truncated chunk")
            val sizeToken = line.substringBefore(';').trim()
            if (!CHUNK_SIZE_REGEX.matches(sizeToken)) throw ProxyFailure(400, "invalid chunk size")
            val size = sizeToken.toLongOrNull(16)?.takeIf { it >= 0 } ?: throw ProxyFailure(400, "invalid chunk size")
            if (size > maxBodyBytes - total) throw ProxyFailure(413, "chunked request body too large")
            output.write("$line\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            if (size == 0L) {
                while (true) {
                    val trailer = readCrlfLine(input, maxHeaderBytes) ?: throw ProxyFailure(400, "truncated trailer")
                    trailerCount += trailer.length + 2
                    if (trailerCount > maxHeaderBytes) throw ProxyFailure(431, "trailers too large")
                    if (trailer.isEmpty()) {
                        output.write("\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                        return
                    }
                    val colon = trailer.indexOf(':')
                    if (trailer[0] == ' ' || trailer[0] == '\t' || colon <= 0) throw ProxyFailure(400, "invalid trailer")
                    val trailerName = trailer.substring(0, colon)
                    if (!HEADER_NAME_REGEX.matches(trailerName) ||
                        trailerName.lowercase() in FORBIDDEN_TRAILERS) throw ProxyFailure(400, "forbidden trailer field")
                    output.write("$trailer\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                }
            }
            copyFixedBody(input, output, size)
            total += size
            if (input.read() != 13 || input.read() != 10) throw ProxyFailure(400, "invalid chunk terminator")
            output.write("\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        }
    }

    private fun copyResponseBounded(input: BufferedInputStream, output: BufferedOutputStream) {
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            if (count.toLong() > maxResponseBytes - total) {
                throw ProxyFailure(502, "upstream response exceeded size limit")
            }
            output.write(buffer, 0, count)
            output.flush()
            total += count
        }
    }

    private fun tunnel(client: Socket, clientInput: BufferedInputStream, clientOutput: BufferedOutputStream, upstream: Socket) {
        val done = CountDownLatch(2)
        val upstreamOutput = upstream.getOutputStream()
        val upstreamInput = BufferedInputStream(upstream.getInputStream())
        val toUpstream = daemonFactory("TolvikProxyTunnelUp").newThread {
            try {
                copyUntilEof(clientInput, upstreamOutput)
            } catch (_: IOException) {
            } finally {
                runCatching { upstream.shutdownOutput() }
                done.countDown()
            }
        }
        val toClient = daemonFactory("TolvikProxyTunnelDown").newThread {
            try {
                copyUntilEof(upstreamInput, clientOutput)
            } catch (_: IOException) {
            } finally {
                runCatching { client.shutdownOutput() }
                done.countDown()
            }
        }
        toUpstream.start()
        toClient.start()
        // 两侧 socket 已设 soTimeout = tunnelIdleTimeoutMs，空闲时会自动超时退出；不强杀持续传输的活跃长连接。
        try {
            done.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun copyUntilEof(input: java.io.InputStream, output: java.io.OutputStream) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
            output.flush()
        }
    }

    private fun writeEmptyResponse(output: BufferedOutputStream, status: Int, phrase: String, headers: List<Pair<String, String>> = emptyList()) {
        output.write("HTTP/1.1 $status $phrase\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        headers.forEach { (name, value) -> output.write("$name: $value\r\n".toByteArray(StandardCharsets.ISO_8859_1)) }
        output.write("Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.flush()
    }

    private fun reason(status: Int): String = when (status) {
        400 -> "Bad Request"
        403 -> "Forbidden"
        405 -> "Method Not Allowed"
        408 -> "Request Timeout"
        413 -> "Payload Too Large"
        417 -> "Expectation Failed"
        431 -> "Request Header Fields Too Large"
        501 -> "Not Implemented"
        502 -> "Bad Gateway"
        else -> "Proxy Error"
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { server?.close() }
        // 不能先 toList() 再 close：KeySetView 只有 1 个元素时 Kotlin 走 single()+迭代器，
        // 此时断连线程并发 remove 会让迭代器抛 NoSuchElementException（close 本身失败，
        // 连接泄漏）。CHM 的 forEach 是弱一致遍历，允许并发修改。
        activeSockets.forEach { runCatching { it.close() } }
        executor?.shutdownNow()
        dnsExecutor.shutdownNow()
        runCatching { acceptThread?.join(1_000) }
        expectedCredential = null
    }

    private fun daemonFactory(prefix: String): ThreadFactory {
        val id = java.util.concurrent.atomic.AtomicInteger(0)
        return ThreadFactory { task -> Thread(task, "$prefix-${id.incrementAndGet()}").apply { isDaemon = true } }
    }

    private companion object {
        val HTTP_METHODS = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
        val HOP_BY_HOP_HEADERS = setOf(
            "connection", "proxy-connection", "keep-alive", "te", "trailer", "transfer-encoding", "upgrade", "proxy-authorization"
        )
        val FORBIDDEN_TRAILERS = setOf(
            "authorization", "connection", "content-length", "host", "proxy-authorization", "trailer", "transfer-encoding"
        )
        val FRAMING_OR_ROUTING_HEADERS = setOf("content-length", "host", "proxy-authorization", "transfer-encoding")
        const val MAX_CHUNK_COUNT = 65_536
        val METHOD_REGEX = Regex("[A-Z!#$%&'*+.^_`|~0-9-]{1,16}")
        val HEADER_NAME_REGEX = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]+")
        val CHUNK_SIZE_REGEX = Regex("[0-9A-Fa-f]{1,16}")
    }
}
