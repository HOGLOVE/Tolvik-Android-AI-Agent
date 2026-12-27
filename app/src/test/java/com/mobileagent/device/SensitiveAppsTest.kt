package com.mobileagent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [SensitiveApps] 纯逻辑单测：精确命中、规则命中、大小写、null/空、普通应用不误伤。 */
class SensitiveAppsTest {

    // ① 精确包名命中
    @Test
    fun exactBankPackagesAreSensitive() {
        val banks = listOf(
            "com.icbc",
            "com.chinamworld.main",
            "com.cmbchina.ccd.pluto.cmbActivity",
            "com.unionpay",
            "com.eg.android.AlipayGphone"
        )
        for (pkg in banks) {
            assertTrue("银行/支付包应命中：$pkg", SensitiveApps.isSensitive(pkg))
            assertEquals("命中方式应为精确匹配：$pkg", SensitiveApps.MATCH_EXACT, SensitiveApps.matchRule(pkg))
        }
    }

    @Test
    fun exactPasswordManagerAndAuthenticatorPackagesAreSensitive() {
        val secrets = listOf(
            "com.x8bit.bitwarden",
            "com.lastpass.lpandroid",
            "com.onepassword.android",
            "com.agilebits.onepassword",
            "com.keepersecurity.passwordmanager",
            "com.google.android.apps.authenticator2",
            "com.azure.authenticator",
            "com.microsoft.authenticator"
        )
        for (pkg in secrets) {
            assertTrue("密码管理器/验证器包应命中：$pkg", SensitiveApps.isSensitive(pkg))
        }
    }

    // ② 规则命中：包含 passwordmanager / authenticator，以 .bank / .banking 结尾
    @Test
    fun containsRuleHitsPasswordManager() {
        assertTrue(SensitiveApps.isSensitive("com.example.passwordmanager"))
        assertTrue(SensitiveApps.isSensitive("com.example.passwordmanager.pro"))
        assertEquals(
            SensitiveApps.MATCH_KEYWORD,
            SensitiveApps.matchRule("com.example.passwordmanager")
        )
    }

    @Test
    fun containsRuleHitsAuthenticator() {
        assertTrue(SensitiveApps.isSensitive("com.example.authenticator"))
        assertTrue(SensitiveApps.isSensitive("org.foo.authenticator.beta"))
        assertEquals(
            SensitiveApps.MATCH_KEYWORD,
            SensitiveApps.matchRule("com.example.authenticator")
        )
    }

    @Test
    fun suffixRuleHitsBankAndBanking() {
        assertTrue(SensitiveApps.isSensitive("com.example.bank"))
        assertTrue(SensitiveApps.isSensitive("com.example.banking"))
        assertEquals(SensitiveApps.MATCH_SUFFIX, SensitiveApps.matchRule("com.example.bank"))
        assertEquals(SensitiveApps.MATCH_SUFFIX, SensitiveApps.matchRule("com.example.banking"))
    }

    @Test
    fun suffixRuleIsSuffixNotSubstring() {
        // 后缀规则不应退化成「包含」：.bank 出现在中间不算命中
        assertFalse(SensitiveApps.isSensitive("com.example.bankofamerica.app"))
        assertFalse(SensitiveApps.isSensitive("com.example.mybankapp"))
        // .banking 不应被 .bank 规则误判（两者都在后缀表里，命中方式应为 suffix 而非其它）
        assertEquals(SensitiveApps.MATCH_SUFFIX, SensitiveApps.matchRule("com.example.banking"))
    }

    // ③ 大小写不敏感
    @Test
    fun matchingIsCaseInsensitive() {
        assertTrue(SensitiveApps.isSensitive("COM.ICBC"))
        assertTrue(SensitiveApps.isSensitive("Com.CMBChina.CCD.Pluto.CMBActivity"))
        assertTrue(SensitiveApps.isSensitive("com.eg.android.alipaygphone"))
        assertTrue(SensitiveApps.isSensitive("com.x8bit.BitWarden"))
        assertTrue(SensitiveApps.isSensitive("com.example.PasswordManager"))
        assertTrue(SensitiveApps.isSensitive("com.example.BANK"))
        assertTrue(SensitiveApps.isSensitive("com.example.Authenticator"))
    }

    // ④ null / 空串
    @Test
    fun nullAndBlankAreNotSensitive() {
        assertFalse(SensitiveApps.isSensitive(null))
        assertFalse(SensitiveApps.isSensitive(""))
        assertFalse(SensitiveApps.isSensitive("   "))
        assertNull(SensitiveApps.matchRule(null))
        assertNull(SensitiveApps.reasonKey(null))
    }

    // ⑤ 普通应用不误伤
    @Test
    fun commonAppsAreNotSensitive() {
        val normal = listOf(
            "com.tencent.mm",          // 微信（社交类不能误伤）
            "com.android.settings",    // 系统设置
            "com.mobileagent",         // 本应用
            "com.android.chrome",      // 浏览器
            "com.tencent.mobileqq",
            "com.android.systemui"
        )
        for (pkg in normal) {
            assertFalse("普通应用不应命中：$pkg", SensitiveApps.isSensitive(pkg))
            assertNull("普通应用不应有拦截文案：$pkg", SensitiveApps.reasonKey(pkg))
        }
    }

    @Test
    fun similarButNotMatchingPackagesAreNotSensitive() {
        // 前缀相似但不在精确表、也不满足规则
        assertFalse(SensitiveApps.isSensitive("com.icbcb"))
        assertFalse(SensitiveApps.isSensitive("com.unionpay.mobile")) // 精确匹配不做前缀匹配
        assertFalse(SensitiveApps.isSensitive("com.tencent.auth"))    // 只是近似词，不含完整规则词
        assertFalse(SensitiveApps.isSensitive("com.example.password"))
    }

    // 拦截文案：命中时给出资源键名，中文兜底文案存在
    @Test
    fun blockedReasonKeyAndChineseFallback() {
        assertEquals(
            SensitiveApps.BLOCKED_REASON_KEY,
            SensitiveApps.reasonKey("com.icbc")
        )
        assertEquals("accessibility_guard_blocked_sensitive", SensitiveApps.BLOCKED_REASON_KEY)
        assertNotNull(SensitiveApps.BLOCKED_REASON_ZH)
        assertTrue(SensitiveApps.BLOCKED_REASON_ZH.contains("敏感应用"))
    }
}
