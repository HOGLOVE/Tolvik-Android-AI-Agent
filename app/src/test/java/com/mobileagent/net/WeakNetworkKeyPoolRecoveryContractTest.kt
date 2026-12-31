package com.mobileagent.net

import com.mobileagent.agent.isRetryableStreamInterruption
import com.mobileagent.agent.isTransientNetworkDrop
import com.mobileagent.model.ApiKeyEntry
import com.mobileagent.model.KeyPoolStrategy
import com.mobileagent.model.ProviderKeyPool
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.SocketException
import javax.net.ssl.SSLException

class WeakNetworkKeyPoolRecoveryContractTest {

    @Test
    fun transientBackgroundDropsAreClassifiedAndEvictIdleConnectionsSafely() {
        val brokenPipe = SocketException("Broken pipe")
        val sslReset = SSLException("Connection reset by peer")
        val sslHandshake = javax.net.ssl.SSLHandshakeException("CertPathValidatorException")
        val eof = EOFException("unexpected end of stream")

        assertTrue(isTransientNetworkDrop(brokenPipe))
        assertTrue(isTransientNetworkDrop(sslReset))
        assertFalse(isTransientNetworkDrop(sslHandshake))
        assertTrue(isRetryableStreamInterruption(sslReset))
        assertTrue(isRetryableStreamInterruption(eof))

        // Must be safe to call repeatedly from background resume / retry hooks.
        HttpClients.evictIdleConnections()
        HttpClients.evictIdleConnections()
    }

    @Test
    fun brokenPipeDoesNotMarkHealthyApiKeyInvalidOrCooldown() = runBlocking {
        val nowMs = 100_000L
        val poolManager = ApiKeyPoolManager(clock = { nowMs })
        poolManager.replacePool(
            ProviderKeyPool(
                providerId = "openai",
                strategy = KeyPoolStrategy.PRIORITY,
                entries = listOf(
                    ApiKeyEntry(id = "k1", label = "primary", secret = "sk-primary-1", enabled = true, priority = 0),
                    ApiKeyEntry(id = "k2", label = "backup", secret = "sk-backup-2", enabled = true, priority = 1)
                )
            )
        )

        val client = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://api.openai.com/v1",
            fallbackApiKey = "sk-primary-1",
            apiPath = "",
            headers = emptyMap(),
            poolManager = poolManager,
            delegateFactory = { key ->
                object : OpenAiClient(baseUrl = "https://api.openai.com/v1", apiKey = key) {
                    override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                        throw SocketException("Broken pipe")
                    }
                }
            },
            delayMs = {},
            delaySuspendMs = {}
        )

        val thrown = runCatching {
            client.stream(ChatRequest(model = "gpt-4.1", messages = emptyList())).collect()
        }.exceptionOrNull()

        assertTrue(thrown is SocketException)
        val health = poolManager.health("openai", "k1")
        assertFalse("Transient Broken pipe must not mark key invalid", health.invalid)
        assertTrue("Transient Broken pipe should at most apply short backoff, not long 401/429 cooldown", health.cooldownUntilEpochMs - nowMs <= 15_000L)
    }

    @Test
    fun http429CoolsDownPrimaryKeyAndFailsOverToHealthyBackupKey() = runBlocking {
        val nowMs = 200_000L
        val poolManager = ApiKeyPoolManager(clock = { nowMs })
        poolManager.replacePool(
            ProviderKeyPool(
                providerId = "openai",
                strategy = KeyPoolStrategy.PRIORITY,
                entries = listOf(
                    ApiKeyEntry(id = "k1", label = "primary", secret = "sk-primary-1", enabled = true, priority = 0),
                    ApiKeyEntry(id = "k2", label = "backup", secret = "sk-backup-2", enabled = true, priority = 1)
                )
            )
        )

        val attemptedKeys = mutableListOf<String>()
        val client = ApiKeyPoolClient(
            providerId = "openai",
            baseUrl = "https://api.openai.com/v1",
            fallbackApiKey = "sk-primary-1",
            apiPath = "",
            headers = emptyMap(),
            poolManager = poolManager,
            delegateFactory = { key ->
                object : OpenAiClient(baseUrl = "https://api.openai.com/v1", apiKey = key) {
                    override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                        attemptedKeys += key
                        if (key == "sk-primary-1") {
                            throw ApiHttpException(
                                statusCode = 429,
                                retryAfterMs = 45_000L,
                                message = "Rate limit reached"
                            )
                        }
                        emit(StreamEvent.Content("recovered-from-backup"))
                    }
                }
            },
            delayMs = {},
            delaySuspendMs = {}
        )

        val chunks = mutableListOf<String>()
        client.stream(ChatRequest(model = "gpt-4.1", messages = emptyList())).collect { ev ->
            if (ev is StreamEvent.Content) chunks += ev.text
        }

        assertEquals(listOf("sk-primary-1", "sk-backup-2"), attemptedKeys)
        assertEquals(listOf("recovered-from-backup"), chunks)
        val health = poolManager.health("openai", "k1")
        assertTrue("429 key should enter cooldown", health.cooldownUntilEpochMs > nowMs)
    }
}
