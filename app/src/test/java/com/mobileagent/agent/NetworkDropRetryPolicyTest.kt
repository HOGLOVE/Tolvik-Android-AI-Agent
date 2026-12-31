package com.mobileagent.agent

import com.mobileagent.net.ApiHttpException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

class NetworkDropRetryPolicyTest {

    @Test
    fun `识别息屏切网导致的瞬时网络断连异常并排除 HTTP 状态错误`() {
        assertTrue(isTransientNetworkDrop(UnknownHostException("Unable to resolve host")))
        assertTrue(isTransientNetworkDrop(ConnectException("Failed to connect")))
        assertTrue(isTransientNetworkDrop(SocketException("Software caused connection abort")))
        assertTrue(isTransientNetworkDrop(SocketException("Broken pipe")))
        assertTrue(isTransientNetworkDrop(SocketTimeoutException("Read timed out")))
        assertTrue(isTransientNetworkDrop(IOException("wrapped", SocketException("reset"))))
        assertTrue(isTransientNetworkDrop(SSLException("Write error: Broken pipe")))

        assertFalse(isTransientNetworkDrop(SSLHandshakeException("Certificate pinning failure")))
        assertFalse(isTransientNetworkDrop(ApiHttpException(statusCode = 500, retryAfterMs = null, message = "Internal Server Error")))
        assertFalse(isTransientNetworkDrop(ApiHttpException(statusCode = 429, retryAfterMs = null, message = "Rate limited")))
        assertFalse(isTransientNetworkDrop(IllegalStateException("local bug")))
    }

    @Test
    fun `瞬时网络断连退避窗口高于普通错误退避`() {
        val netDelay = retryDelayForErrorMs(1, SocketException("Software caused connection abort"))
        assertTrue("netDelay=$netDelay should be >= 1200", netDelay >= 1_200L)
        assertTrue("netDelay=$netDelay should be < 1600", netDelay < 1_600L)

        val otherDelay = retryDelayForErrorMs(1, IOException("generic"))
        assertTrue("otherDelay=$otherDelay should be in [600, 900)", otherDelay in 600L until 900L)
    }
}
