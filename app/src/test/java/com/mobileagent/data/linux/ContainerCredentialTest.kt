package com.mobileagent.data.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 通用凭据注入的纯逻辑测试。
 *
 * 只测「拼参数」与「过滤」这两段：真实注入要起 proot 进程，在单测环境里跑不起来
 * （同 [LinuxRunnerTest] 的既有约定）。
 */
class ContainerCredentialTest {

    @Test
    fun acceptsPlainEnvNames() {
        assertTrue(ContainerCredential("TOLVIK_GIT_TOKEN", "v").isValid())
        assertTrue(ContainerCredential("_X1", "v").isValid())
    }

    @Test
    fun rejectsIllegalEnvNames() {
        // 空格会被 env -i 当成「下一条命令」，必须挡掉
        assertFalse(ContainerCredential("A B", "v").isValid())
        // 以数字开头不是合法环境变量名
        assertFalse(ContainerCredential("1TOKEN", "v").isValid())
        // 等号会截断键值对
        assertFalse(ContainerCredential("A=B", "v").isValid())
        assertFalse(ContainerCredential("", "v").isValid())
    }

    @Test
    fun rejectsEmptyValue() {
        // 空值等于未配置：注入一个空变量会让容器内工具误判「已配置但为空」
        assertFalse(ContainerCredential("TOKEN", "").isValid())
    }

    @Test
    fun sanitizeKeepsOnlyValidEntries() {
        val kept = ContainerCredential.sanitize(
            listOf(
                ContainerCredential("GOOD", "v1"),
                ContainerCredential("BAD NAME", "v2"),
                ContainerCredential("EMPTY", ""),
                ContainerCredential("ALSO_GOOD", "v3")
            )
        )
        assertEquals(listOf("GOOD", "ALSO_GOOD"), kept.map { it.envVar })
    }

    @Test
    fun sanitizeOnEmptyListStaysEmpty() {
        assertTrue(ContainerCredential.sanitize(emptyList()).isEmpty())
    }
}
