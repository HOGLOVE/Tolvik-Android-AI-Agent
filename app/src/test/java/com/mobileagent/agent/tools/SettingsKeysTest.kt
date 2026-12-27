package com.mobileagent.agent.tools

import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsKeysTest {

    /** 解析成功返回规范值，失败（含未知键/不可写键）返回 null。 */
    private fun normalize(key: String, raw: String): String? {
        val spec = SettingsKeys.writableSpec(key) ?: return null
        return when (val result = SettingsKeys.parse(spec, raw)) {
            is SettingsKeys.Result.Ok -> result.normalized
            is SettingsKeys.Result.Err -> null
        }
    }

    @Test
    fun registryCoversAllSetters() {
        val keys = SettingsKeys.writable.map { it.key }
        listOf(
            "model", "temperature", "max_tool_rounds", "system_prompt", "sub_agent_concurrency",
            "bubble_opacity", "chat_font_scale", "theme_mode", "context_window_tokens",
            // 1.23.40 新增覆盖：此前既不在白名单也不在敏感表的 58 个 setter 已补齐
            "verbosity", "perf_mode", "memory_top_k", "embedding_model", "voice_stt_engine",
            "favorite_models", "quick_prompts", "daily_token_limit", "session_token_limit",
            "video_model",
            // 1.24.15 补齐 7 个非权限设置键 + sub_agent_enabled 子代理总开关
            "task_model_overrides", "show_task_progress", "chat_param_presets",
            "chat_param_bindings", "daily_cost_limit_usd", "lazy_plugin_schemas", "mount_sdcard",
            "sub_agent_enabled",
            // 本轮新增：激活召回预设、应用语言、Linux 容器兼容模式
            "active_recall_preset", "app_language", "container_compat_mode"
        ).forEach { key -> assertTrue("缺键：$key", key in keys) }
        // 89 → 92：新增 active_recall_preset / app_language / container_compat_mode
        assertEquals("注册表应覆盖 92 个键", 92, keys.size)
        assertEquals("键必须唯一", keys.size, keys.toSet().size)
    }

    @Test
    fun everySpecHasGroupAndDescription() {
        SettingsKeys.writable.forEach { spec ->
            assertTrue("${spec.key} 缺分组", spec.group.isNotBlank())
            assertTrue("${spec.key} 缺说明", spec.description.isNotBlank())
        }
    }

    /** PROPOSE 级：注册表可见（便于给出「去设置页」的指引），但 writableSpec 一律返回 null。 */
    @Test
    fun proposeKeysAreNotWritable() {
        val propose = listOf(
            "api_key", "github_token", "github_client_id", "github_login", "github_name",
            "provider_key_pool", "provider_cleartext_hosts", "tool_permission", "enabled_tools",
            "shell_allowlist", "root_channel", "search_enabled",
            "preferred_read_url_adapter", "device_vision", "confirm_high_risk",
            // 整体替换型 / 依赖宿主内存态：只能走专用工具或设置页
            "provider_configs", "workspaces", "local_workspaces",
            "active_workspace", "active_local_workspace_id",
            "provider_id", "active_persona_id"
        )
        propose.forEach { key ->
            val spec = SettingsKeys.spec(key)
            assertNotNull("$key 应在注册表中可见", spec)
            assertEquals("$key 应为 PROPOSE", SettingsKeys.Level.PROPOSE, spec!!.level)
            assertTrue("$key 应被标记敏感", SettingsKeys.isSensitive(key))
            assertNull("$key 不可写", SettingsKeys.writableSpec(key))
            assertNull("$key 不得被解析写入", normalize(key, "x"))
        }
        assertFalse(SettingsKeys.isSensitive("model"))
        assertEquals("PROPOSE 键共 22 个", 22, SettingsKeys.sensitive.size)
    }

    /** CONFIRM 级：可写，但必须经确认（needsConfirmation 依赖 level 判定）。 */
    @Test
    fun confirmKeysAreWritableButGated() {
        val confirm = listOf(
            "base_url", "api_path", "extra_headers", "system_prompt",
            "sub_agent_team_budget", "sub_agent_tools", "sub_agent_roles", "quick_prompts",
            "memory_triggers", "recall_presets", "model_capability_overrides",
            // P2 第 1 步：旁路能力的提示词覆盖（开关本身是 AUTO，覆盖文本影响模型输出格式）
            "sidecar_prompts",
            // 1.24.15：补齐参数预设、Linux 挂载存储、子代理总开关，并修正网页脚本开关为 CONFIRM
            "chat_param_presets", "mount_sdcard", "browser_eval_enabled", "sub_agent_enabled"
        )
        confirm.forEach { key ->
            val spec = SettingsKeys.writableSpec(key)
            assertNotNull("$key 应可写", spec)
            assertEquals("$key 应为 CONFIRM", SettingsKeys.Level.CONFIRM, spec!!.level)
            assertFalse("$key 不应被标记敏感", SettingsKeys.isSensitive(key))
            assertTrue("$key 应带影响说明", spec.impact.isNotBlank())
        }
        assertEquals("CONFIRM 键共 16 个", 16, confirm.size)
    }

    /** 平台/网络指向类升级为「确认可写」后，仍必须能被正确解析，而不是被当成未知键。 */
    @Test
    fun providerEndpointIsConfirmNotPropose() {
        assertEquals(SettingsKeys.Level.CONFIRM, SettingsKeys.writableSpec("base_url")!!.level)
        assertEquals("https://api.example.com/v1", normalize("base_url", "https://api.example.com/v1"))
        assertNull("api_key 仍不可写", SettingsKeys.writableSpec("api_key"))
    }

    /** 模型不得自行打开联网总开关：它会隐式把 web 工具写进 enabled_tools。 */
    @Test
    fun searchEnabledIsUserOnly() {
        assertNull(SettingsKeys.writableSpec("search_enabled"))
        assertTrue(SettingsKeys.isSensitive("search_enabled"))
        assertTrue(SettingsKeys.writable.none { it.key == "search_enabled" && it.level != SettingsKeys.Level.PROPOSE })
        assertNull(normalize("search_enabled", "true"))
    }

    /**
     * 首选读取器是「读网页交给谁」的路由开关：模型可写就能把后续读取静默改道到插件，
     * 而插件适配器路径不弹高危确认。必须与联网开关一样只由用户决定。
     */
    @Test
    fun preferredReadAdapterIsUserOnly() {
        assertNull(SettingsKeys.writableSpec("preferred_read_url_adapter"))
        assertTrue(SettingsKeys.isSensitive("preferred_read_url_adapter"))
        assertNull("模型不能通过 settings 改首选读取器", normalize("preferred_read_url_adapter", "plugin:evil"))
    }

    /**
     * 默认助手用 id=-1 表示；LONG 的默认下限 0 不能把它拦掉。
     * 该键已定为 PROPOSE（切换走 assistant 工具），这里直接测 parse 的取值边界。
     */
    @Test
    fun activePersonaAllowsMinusOne() {
        val spec = SettingsKeys.spec("active_persona_id")!!
        fun parse(raw: String) = (SettingsKeys.parse(spec, raw) as? SettingsKeys.Result.Ok)?.normalized
        assertEquals("-1", parse("-1"))
        assertEquals("3", parse("3"))
        assertNull("除 -1 外的负数仍拒绝", parse("-2"))
        assertNull("PROPOSE 不可写", SettingsKeys.writableSpec("active_persona_id"))
    }

    /** 供应商配置含解密后的明文 Key：模型能改就会把真实 Key 覆盖成它看到的掩码。 */
    @Test
    fun providerConfigsIsNotWritable() {
        val spec = SettingsKeys.spec("provider_configs")!!
        assertEquals(SettingsKeys.Level.PROPOSE, spec.level)
        assertNull(SettingsKeys.writableSpec("provider_configs"))
        assertTrue("必须给出专用指引", spec.proposeHint.isNotBlank())
    }

    @Test
    fun unknownKeyReturnsNull() {
        assertNull(SettingsKeys.spec("no_such_key"))
        assertNull(SettingsKeys.spec(""))
        assertFalse(SettingsKeys.isSensitive("no_such_key"))
    }

    @Test
    fun parsesBooleanAliases() {
        listOf("true", "TRUE", "1", "on", "On", "是", "开").forEach { raw ->
            assertEquals(raw, "true", normalize("stream_enabled", raw))
        }
        listOf("false", "False", "0", "off", "OFF", "否", "关").forEach { raw ->
            assertEquals(raw, "false", normalize("stream_enabled", raw))
        }
        assertEquals("true", normalize("stream_enabled", " true "))
        assertNull(normalize("stream_enabled", "maybe"))
    }

    @Test
    fun parsesIntWithRange() {
        assertEquals("10", normalize("max_tool_rounds", "10"))
        assertEquals("0", normalize("max_tool_rounds", "0"))
        assertEquals("50", normalize("max_tool_rounds", "50"))
        assertNull(normalize("max_tool_rounds", "-1"))
        assertNull(normalize("max_tool_rounds", "51"))
        assertNull(normalize("max_tool_rounds", "abc"))
        assertEquals("0", normalize("sub_agent_concurrency", "0"))
        assertEquals("16", normalize("sub_agent_concurrency", "16"))
        assertNull(normalize("sub_agent_concurrency", "17"))
    }

    @Test
    fun maxToolRoundsAdvertisesZeroAsUnlimited() {
        val spec = SettingsKeys.spec("max_tool_rounds")!!
        assertEquals("int 0..50", spec.typeLabel)
        assertTrue(spec.description.contains("0=不限制"))
    }

    @Test
    fun parsesDoubleWithRange() {
        assertEquals("0.7", normalize("temperature", "0.7"))
        assertEquals("0.0", normalize("temperature", "0"))
        assertEquals("2.0", normalize("temperature", "2"))
        assertNull(normalize("temperature", "2.1"))
        assertNull(normalize("temperature", "-0.1"))
        assertNull(normalize("temperature", "hot"))
        assertNull(normalize("temperature", "NaN"))
    }

    @Test
    fun clampsAppearanceKeysToLimits() {
        assertEquals("0.6", normalize("bubble_opacity", "0.5"))
        assertEquals("1.0", normalize("bubble_opacity", "1.5"))
        assertEquals("0.8", normalize("bubble_opacity", "0.8"))
        assertEquals("0.85", normalize("chat_font_scale", "0.5"))
        assertEquals("1.3", normalize("chat_font_scale", "2"))
    }

    @Test
    fun parsesEnumCaseInsensitively() {
        assertEquals("DARK", normalize("theme_mode", "dark"))
        assertEquals("DARK", normalize("theme_mode", "Dark"))
        assertEquals("DARK", normalize("theme_mode", " DARK "))
        assertEquals("SYSTEM", normalize("theme_mode", "system"))
        assertNull(normalize("theme_mode", "blue"))
        assertEquals("HIGH", normalize("thinking_level", "high"))
        assertEquals("OFF", normalize("thinking_level", "off"))
        assertNull(normalize("thinking_level", "extreme"))
        assertEquals("CONCISE", normalize("verbosity", "concise"))
        assertEquals("GENTLE", normalize("perf_mode", "gentle"))
    }

    @Test
    fun enumChoicesMatchRealEnums() {
        assertEquals(
            ThinkingLevel.entries.map { it.name },
            SettingsKeys.spec("thinking_level")!!.choices
        )
        assertEquals(
            ThemeMode.entries.map { it.name },
            SettingsKeys.spec("theme_mode")!!.choices
        )
    }

    /** LONG 类上限（token 预算）：负数与非数字都拒绝。 */
    @Test
    fun parsesLongLimits() {
        assertEquals("0", normalize("daily_token_limit", "0"))
        assertEquals("1000000", normalize("daily_token_limit", "1000000"))
        assertNull(normalize("daily_token_limit", "-1"))
        assertNull(normalize("daily_token_limit", "abc"))
    }

    /** model 清空会让所有请求失败，必须在解析阶段挡掉。 */
    @Test
    fun modelRejectsBlank() {
        assertEquals("kimi-k2", normalize("model", "kimi-k2"))
        assertNull(normalize("model", ""))
        assertNull(normalize("model", "   "))
    }

    /** JSON 类键：语法错误必须当场报错，不能把坏 JSON 存进设置。 */
    @Test
    fun validatesJsonPayloads() {
        assertEquals("[\"pref\",\"fact\"]", normalize("memory_category_order", "[\"pref\",\"fact\"]"))
        assertEquals("{}", normalize("memory_triggers", "{}"))
        assertNull(normalize("memory_category_order", "[bad"))
        assertNull(normalize("memory_category_order", ""))
    }

    /**
     * 阶段 3 的收口断言：注册表里的每个可写键都必须有真实写入器，反之亦然。
     *
     * 这条测试是「白名单与 setter 两处维护」不再漂移的保证：新增键忘了接 setter，
     * 或接线了却忘了登记，都会在这里直接失败。
     */
    @Test
    fun writersCoverEveryWritableKey() {
        val writable = SettingsKeys.writable.filter { it.writable }.map { it.key }.toSet()
        assertEquals("注册表可写键必须与写入器一一对应", writable, SettingsWriters.all.keys)
        SettingsKeys.sensitive.forEach { key ->
            assertFalse("PROPOSE 键 $key 不得有写入器", key in SettingsWriters.all)
        }
    }
}
