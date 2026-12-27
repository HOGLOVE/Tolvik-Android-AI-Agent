package com.mobileagent.browser

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopbackBrowserProxyTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val publicAddress = InetAddress.getByName("93.184.216.34")

    @Test fun httpRequestForwardsToPinnedAddressAndPreservesRequestTarget() {
        val origin = ServerSocket(0, 8, loopback)
        val observedAddresses = CopyOnWriteArrayList<InetAddress>()
        val originRequest = ByteArrayOutputStream()
        val originDone = CountDownLatch(1)
        val originError = AtomicReference<Throwable?>()
        val originThread = Thread {
            try {
                origin.accept().use { socket ->
                    val input = BufferedInputStream(socket.getInputStream())
                    readUntilHeaderEnd(input, originRequest)
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray())
                        flush()
                    }
                }
            } catch (t: Throwable) {
                originError.set(t)
            } finally {
                originDone.countDown()
            }
        }.apply { isDaemon = true; start() }
        val proxy = LoopbackBrowserProxy(
            resolver = { arrayOf(publicAddress) },
            connector = { address, _, timeout ->
                observedAddresses += address
                Socket().apply { connect(InetSocketAddress(loopback, origin.localPort), timeout) }
            }
        )
        try {
            val endpoint = proxy.start()
            val response = request(endpoint, "GET http://example.test/health?q=1 HTTP/1.1\r\nHost: example.test\r\nConnection: keep-alive\r\n\r\n")
            assertTrue("originThread timed out", originDone.await(5, TimeUnit.SECONDS))
            originThread.join(TimeUnit.SECONDS.toMillis(5))
            assertFalse("originThread still alive", originThread.isAlive)
            originError.get()?.let { throw AssertionError("originThread failed", it) }
            assertTrue("unexpected response: $response", response.contains("200 OK"))
            assertTrue("unexpected response: $response", response.endsWith("OK"))
            assertTrue(originRequest.toString("UTF-8").startsWith("GET /health?q=1 HTTP/1.1"))
            assertEquals(listOf(publicAddress), observedAddresses)
        } finally {
            proxy.close()
            origin.close()
        }
    }


    @Test fun postContentLengthBodyIsForwardedExactly() {
        val origin = ServerSocket(0, 8, loopback)
        val captured = ByteArrayOutputStream()
        val originDone = CountDownLatch(1)
        val originError = AtomicReference<Throwable?>()
        val originThread = Thread {
            try {
                origin.accept().use { socket ->
                    val input = BufferedInputStream(socket.getInputStream())
                    val headers = ByteArrayOutputStream()
                    readUntilHeaderEnd(input, headers)
                    captured.write(headers.toByteArray())
                    captured.write(input.readNBytes(4))
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray())
                        flush()
                    }
                }
            } catch (t: Throwable) {
                originError.set(t)
            } finally {
                originDone.countDown()
            }
        }.apply { isDaemon = true; start() }
        val proxy = LoopbackBrowserProxy(
            resolver = { arrayOf(publicAddress) },
            connector = { _, _, timeout -> Socket().apply { connect(InetSocketAddress(loopback, origin.localPort), timeout) } }
        )
        try {
            val endpoint = proxy.start()
            val wire = "POST http://example.test/upload HTTP/1.1\r\nHost: example.test\r\nContent-Length: 4\r\n\r\nDATA"
            val response = request(endpoint, wire)
            assertTrue("originThread timed out", originDone.await(5, TimeUnit.SECONDS))
            originThread.join(TimeUnit.SECONDS.toMillis(5))
            assertFalse("originThread still alive", originThread.isAlive)
            originError.get()?.let { throw AssertionError("originThread failed", it) }
            val received = captured.toString("UTF-8")
            assertTrue("unexpected response: $response", response.contains("200 OK"))
            assertTrue(received.startsWith("POST /upload HTTP/1.1"))
            assertTrue(received.endsWith("DATA"))
        } finally {
            proxy.close()
            origin.close()
        }
    }

    @Test fun chunkedBodyIsForwardedOnceAndTrailersAreBounded() {
        val origin = ServerSocket(0, 8, loopback)
        val captured = ByteArrayOutputStream()
        val originDone = CountDownLatch(1)
        val originError = AtomicReference<Throwable?>()
        val originThread = Thread {
            try {
                origin.accept().use { socket ->
                    val input = BufferedInputStream(socket.getInputStream())
                    val headers = ByteArrayOutputStream()
                    readUntilHeaderEnd(input, headers)
                    val chunkedBody = "4\r\nDATA\r\n0\r\nX-Checksum: ok\r\n\r\n".toByteArray()
                    captured.write(headers.toByteArray())
                    captured.write(input.readNBytes(chunkedBody.size))
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                        flush()
                    }
                }
            } catch (t: Throwable) {
                originError.set(t)
            } finally {
                originDone.countDown()
            }
        }.apply { isDaemon = true; start() }
        val proxy = LoopbackBrowserProxy(
            resolver = { arrayOf(publicAddress) },
            connector = { _, _, timeout -> Socket().apply { connect(InetSocketAddress(loopback, origin.localPort), timeout) } }
        )
        try {
            val endpoint = proxy.start()
            val body = "4\r\nDATA\r\n0\r\nX-Checksum: ok\r\n\r\n"
            val wire = "POST http://example.test/upload HTTP/1.1\r\nHost: example.test\r\nTransfer-Encoding: chunked\r\n\r\n$body"
            val response = request(endpoint, wire)
            assertTrue("originThread timed out", originDone.await(5, TimeUnit.SECONDS))
            originThread.join(TimeUnit.SECONDS.toMillis(5))
            assertFalse("originThread still alive", originThread.isAlive)
            originError.get()?.let { throw AssertionError("originThread failed", it) }
            val received = captured.toString("UTF-8")

            assertTrue("unexpected response: $response", response.contains("204 No Content"))
            assertEquals(1, Regex("(?i)Transfer-Encoding:").findAll(received).count())
            assertTrue(received.endsWith(body))
        } finally {
            proxy.close()
            origin.close()
        }
    }

    @Test fun proxyRequiresRandomBasicCredentialBeforeOpeningAnUpstreamSocket() {
        val attempted = CopyOnWriteArrayList<Boolean>()
        val proxy = LoopbackBrowserProxy(
            resolver = { arrayOf(publicAddress) },
            connector = { _, _, _ -> attempted += true; throw AssertionError("must not connect") }
        )
        try {
            val endpoint = proxy.start()
            val response = request(endpoint, "GET http://example.test/ HTTP/1.1\r\nHost: example.test\r\n\r\n", authenticate = false)
            assertTrue(response.contains("407 Proxy Authentication Required"))
            assertTrue(response.contains("Proxy-Authenticate: Basic"))
            assertTrue(attempted.isEmpty())
            assertEquals(43, endpoint.password.length)
            assertEquals("127.0.0.1", endpoint.host)
            assertFalse(endpoint.toString().contains(endpoint.password))
        } finally {
            proxy.close()
        }
    }

    @Test fun privateDnsAnswerIsDeniedBeforeConnectorIsCalled() {
        val attempted = CopyOnWriteArrayList<Boolean>()
        val proxy = LoopbackBrowserProxy(
            resolver = { arrayOf(loopback) },
            connector = { _, _, _ -> attempted += true; throw AssertionError("must not connect") }
        )
        try {
            val endpoint = proxy.start()
            val auth = basic(endpoint)
            val response = request(endpoint, "GET http://blocked.test/ HTTP/1.1\r\nHost: blocked.test\r\nProxy-Authorization: $auth\r\n\r\n")
            assertTrue(response.contains("403 Forbidden"))
            assertTrue(attempted.isEmpty())
        } finally {
            proxy.close()
        }
    }

    @Test fun connectTunnelRelaysBytesWithoutTlsInterception() {
        val echo = ServerSocket(0, 8, loopback)
        val echoDone = CountDownLatch(1)
        val echoError = AtomicReference<Throwable?>()
        val echoThread = Thread {
            try {
                echo.accept().use { socket ->
                    val buffer = ByteArray(4)
                    var offset = 0
                    while (offset < buffer.size) {
                        val count = socket.getInputStream().read(buffer, offset, buffer.size - offset)
                        if (count < 0) return@use
                        offset += count
                    }
                    assertEquals("PING", String(buffer, StandardCharsets.US_ASCII))
                    socket.getOutputStream().apply { write("PONG".toByteArray()); flush() }
                }
            } catch (t: Throwable) {
                echoError.set(t)
            } finally {
                echoDone.countDown()
            }
        }.apply { isDaemon = true; start() }
        val observed = CopyOnWriteArrayList<Pair<InetAddress, Int>>()
        val proxy = LoopbackBrowserProxy(
            resolver = { arrayOf(publicAddress) },
            connector = { address, port, timeout ->
                observed += address to port
                Socket().apply { connect(InetSocketAddress(loopback, echo.localPort), timeout) }
            }
        )
        try {
            val endpoint = proxy.start()
            Socket().use { client ->
                client.soTimeout = 10_000
                client.connect(InetSocketAddress(endpoint.host, endpoint.port), 5_000)
                val input = BufferedInputStream(client.getInputStream())
                val output = client.getOutputStream()
                val auth = basic(endpoint)
                output.write("CONNECT example.test:443 HTTP/1.1\r\nHost: example.test:443\r\nProxy-Authorization: $auth\r\n\r\n".toByteArray())
                output.flush()
                val headers = readHeaderBlock(input)
                assertTrue(headers.startsWith("HTTP/1.1 200 Connection Established"))
                output.write("PING".toByteArray())
                output.flush()
                val pong = ByteArray(4)
                var offset = 0
                while (offset < pong.size) {
                    val count = input.read(pong, offset, pong.size - offset)
                    if (count < 0) break
                    offset += count
                }
                assertEquals("PONG", String(pong, StandardCharsets.US_ASCII))
            }
            assertTrue("echoThread timed out", echoDone.await(5, TimeUnit.SECONDS))
            echoThread.join(TimeUnit.SECONDS.toMillis(5))
            assertFalse("echoThread still alive", echoThread.isAlive)
            echoError.get()?.let { throw AssertionError("echoThread failed", it) }
            assertEquals(listOf(publicAddress to 443), observed)
        } finally {
            proxy.close()
            echo.close()
        }
    }

    private fun basic(endpoint: LoopbackBrowserProxy.Endpoint): String = "Basic " + Base64.getEncoder()
        .encodeToString("${endpoint.username}:${endpoint.password}".toByteArray(StandardCharsets.US_ASCII))

    private fun request(endpoint: LoopbackBrowserProxy.Endpoint, request: String, authenticate: Boolean = true): String {
        Socket().use { socket ->
            socket.soTimeout = 10_000
            socket.connect(InetSocketAddress(endpoint.host, endpoint.port), 5_000)
            val wireRequest = if (authenticate && !request.contains("Proxy-Authorization:", ignoreCase = true)) {
                run {
                    val separator = request.indexOf("\r\n\r\n")
                    if (separator < 0) request else request.substring(0, separator) +
                        "\r\nProxy-Authorization: ${basic(endpoint)}\r\n\r\n" +
                        request.substring(separator + 4)
                }
            } else request
            socket.getOutputStream().apply { write(wireRequest.toByteArray()); flush() }
            val output = ByteArrayOutputStream()
            socket.getInputStream().copyTo(output)
            return output.toString("UTF-8")
        }
    }

    private fun readUntilHeaderEnd(input: BufferedInputStream, output: ByteArrayOutputStream) {
        var matched = 0
        val marker = byteArrayOf(13, 10, 13, 10)
        while (matched < marker.size) {
            val byte = input.read()
            if (byte < 0) return
            output.write(byte)
            matched = if (byte.toByte() == marker[matched]) matched + 1 else if (byte.toByte() == marker[0]) 1 else 0
        }
    }

    private fun readHeaderBlock(input: BufferedInputStream): String {
        val output = ByteArrayOutputStream()
        readUntilHeaderEnd(input, output)
        return output.toString("UTF-8")
    }
}
