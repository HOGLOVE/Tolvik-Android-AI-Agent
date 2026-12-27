package com.mobileagent.security

import org.junit.Assert.assertEquals
import org.junit.Test

class KeySealingTest {

    private var encryptCalls = 0

    private val encrypt: (String) -> String = { plain ->
        encryptCalls++
        if (plain.isEmpty()) "" else "enc:new-$plain"
    }

    @Test
    fun `Key 没变时沿用已有密文且不重新加密`() {
        val result = KeySealing.seal("sk-1", "enc:old", decrypt = { "sk-1" }, encrypt = encrypt)
        assertEquals("enc:old", result)
        assertEquals(0, encryptCalls)
    }

    @Test
    fun `Key 变了就重新加密`() {
        val result = KeySealing.seal("sk-2", "enc:old", decrypt = { "sk-1" }, encrypt = encrypt)
        assertEquals("enc:new-sk-2", result)
        assertEquals(1, encryptCalls)
    }

    @Test
    fun `没有旧值时加密`() {
        assertEquals("enc:new-sk-1", KeySealing.seal("sk-1", null, decrypt = { error("不该解密") }, encrypt = encrypt))
        assertEquals(1, encryptCalls)
    }

    @Test
    fun `旧值是明文时走加密升级而不是沿用`() {
        val result = KeySealing.seal("sk-1", "sk-1", decrypt = { error("明文不该解密") }, encrypt = encrypt)
        assertEquals("enc:new-sk-1", result)
        assertEquals(1, encryptCalls)
    }

    @Test
    fun `旧密文解不出来时重新加密而不是沿用`() {
        // readApiKey 解密失败返回空串：绝不能把一条解不出来的旧密文当成「没变」沿用
        val result = KeySealing.seal("sk-1", "enc:broken", decrypt = { "" }, encrypt = encrypt)
        assertEquals("enc:new-sk-1", result)
        assertEquals(1, encryptCalls)
    }

    @Test
    fun `空明文走原有的加密入口`() {
        assertEquals("", KeySealing.seal("", "enc:old", decrypt = { "x" }, encrypt = encrypt))
        assertEquals(1, encryptCalls)
    }
    @Test
    fun `Keystore 暂时不可用且界面空值时保留旧密文`() {
        val result = KeySealing.seal("", "enc:old", decrypt = { "" }, encrypt = encrypt)
        assertEquals("enc:old", result)
        assertEquals(0, encryptCalls)
    }

    @Test
    fun `Keystore 正常时用户明确清空 Key 仍会清除旧密文`() {
        val result = KeySealing.seal("", "enc:old", decrypt = { "sk-1" }, encrypt = encrypt)
        assertEquals("", result)
        assertEquals(1, encryptCalls)
    }

}
