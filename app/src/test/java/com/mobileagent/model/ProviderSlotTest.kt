package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 供应商槽位串值回归用例：
 * 旧实现逐键写 DataStore，且保存时只盖 apiKey/baseUrl/model，
 * 表现为「改一个供应商，别的供应商设置也变了」。
 */
class ProviderSlotTest {

    private val qwen = ProviderPreset.byId("qwen")
    private val customId = ProviderPreset.CUSTOM_PREFIX + "2056"

    @Test
    fun `无历史条目时用预设默认值`() {
        val slot = resolveProviderSlot(emptyList(), "qwen")
        assertEquals("qwen", slot.providerId)
        assertEquals(qwen.baseUrl, slot.baseUrl)
        assertEquals(qwen.defaultModel, slot.model)
        assertEquals("", slot.apiKey)
        assertEquals("", slot.apiPath)
    }

    @Test
    fun `有历史条目时整份取回该供应商自己的值`() {
        val configs = listOf(
            ProviderConfig(providerId = "qwen", apiKey = "k-qwen", baseUrl = "https://qwen.example/v1", model = "qwen-max"),
            ProviderConfig(providerId = customId, apiKey = "k-axis", baseUrl = "https://ai.onyxaxis.org/v1", model = "gpt-4o")
        )
        val slot = resolveProviderSlot(configs, "qwen")
        // 关键回归点：切到 qwen 不会带出 AxisAI 的地址
        assertEquals("https://qwen.example/v1", slot.baseUrl)
        assertEquals("k-qwen", slot.apiKey)
        assertEquals("qwen-max", slot.model)

        val axis = resolveProviderSlot(configs, customId)
        assertEquals("https://ai.onyxaxis.org/v1", axis.baseUrl)
        assertEquals("k-axis", axis.apiKey)
    }

    @Test
    fun `条目里 baseUrl 与 model 为空时回落到预设`() {
        val configs = listOf(ProviderConfig(providerId = "qwen", apiKey = "k-qwen"))
        val slot = resolveProviderSlot(configs, "qwen")
        assertEquals(qwen.baseUrl, slot.baseUrl)
        assertEquals(qwen.defaultModel, slot.model)
        assertEquals("k-qwen", slot.apiKey)
    }

    @Test
    fun `保存当前槽位只影响当前供应商条目`() {
        val other = ProviderConfig(providerId = "openai", apiKey = "k-openai", baseUrl = "https://api.openai.com/v1")
        val current = AppSettings(
            providerId = "qwen",
            apiKey = "k-qwen",
            baseUrl = "https://qwen.example/v1",
            apiPath = "/custom/chat",
            extraHeaders = "X-A: 1",
            model = "qwen-max",
            providerConfigs = listOf(other, ProviderConfig(providerId = "qwen", models = listOf("qwen-plus")))
        )
        val saved = saveCurrentProviderInto(current.providerConfigs, current)

        val qwenConfig = saved.first { it.providerId == "qwen" }
        assertEquals("https://qwen.example/v1", qwenConfig.baseUrl)
        // 高级设置页的字段也要落进条目，否则切走再切回会被旧值盖回去
        assertEquals("/custom/chat", qwenConfig.apiPath)
        assertEquals("X-A: 1", qwenConfig.extraHeaders)
        // 已保存的模型清单不能被覆盖
        assertEquals(listOf("qwen-plus"), qwenConfig.models)

        val untouched = saved.first { it.providerId == "openai" }
        assertEquals(other, untouched)
    }

    @Test
    fun `条目不存在时新增一条`() {
        val current = AppSettings(providerId = "qwen", apiKey = "k", baseUrl = "https://q.example/v1")
        val saved = saveCurrentProviderInto(emptyList(), current)
        assertEquals(1, saved.size)
        assertEquals("qwen", saved.first().providerId)
        assertEquals("https://q.example/v1", saved.first().baseUrl)
    }

    @Test
    fun `保存时保留 displayName 与 enabled`() {
        val current = AppSettings(
            providerId = "qwen",
            apiKey = "k",
            baseUrl = "https://q.example/v1",
            providerConfigs = listOf(
                ProviderConfig(providerId = "qwen", displayName = "我的通义", enabled = false)
            )
        )
        val saved = saveCurrentProviderInto(current.providerConfigs, current).first()
        assertEquals("我的通义", saved.displayName)
        assertFalse(saved.enabled)
    }

    @Test
    fun `合并配置会把高级设置字段一并写入条目`() {
        val base = ProviderConfig(providerId = "qwen", apiPath = "", extraHeaders = "", displayName = "通义")
        val current = AppSettings(
            providerId = "qwen",
            apiKey = "k",
            baseUrl = "https://q.example/v1",
            apiPath = "/v2/chat",
            extraHeaders = "X-B: 2",
            model = "qwen-max"
        )
        val merged = mergeProviderConfig(base, current)
        assertEquals("/v2/chat", merged.apiPath)
        assertEquals("X-B: 2", merged.extraHeaders)
        assertEquals("https://q.example/v1", merged.baseUrl)
        assertEquals("通义", merged.displayName)
        assertNull(merged.models.firstOrNull())
    }

    @Test
    fun `切供应商不会把回传思考开关重置掉`() {
        val existing = ProviderConfig(providerId = "qwen", replayReasoning = true)
        val current = AppSettings(
            providerId = "qwen",
            apiKey = "k",
            baseUrl = "https://q.example/v1",
            model = "qwen-max",
            providerConfigs = listOf(existing)
        )
        val saved = saveCurrentProviderInto(listOf(existing), current).first()
        // 整只重建 ProviderConfig 时漏带条目级字段，表现就是「开关自己关了」
        assertTrue("回传思考开关必须原样保留", saved.replayReasoning)
    }

    @Test
    fun `新供应商默认不回传思考过程`() {
        val current = AppSettings(providerId = "openai", apiKey = "k", model = "gpt-4o")
        val saved = saveCurrentProviderInto(emptyList(), current).first()
        assertFalse(saved.replayReasoning)
    }

    @Test
    fun `自建供应商正在使用时不会误标未使用`() {
        assertTrue(isProviderInUse(customId, "custom"))
        assertTrue(isProviderInUse("qwen", "qwen"))
        assertFalse(isProviderInUse("qwen", "custom"))
        assertFalse(isProviderInUse(customId, "openai"))
    }

    @Test
    fun `草稿优先取该供应商条目值`() {
        val config = ProviderConfig(
            providerId = "qwen",
            apiKey = "k-qwen",
            baseUrl = "https://q.example/v1",
            displayName = "通义",
            apiPath = "/p",
            extraHeaders = "X: 1"
        )
        val settings = AppSettings(providerId = "qwen", apiKey = "stale", baseUrl = "https://stale/v1")
        val draft = initialProviderDraft(config, settings)
        assertEquals("k-qwen", draft.apiKey)
        assertEquals("https://q.example/v1", draft.baseUrl)
        assertEquals("通义", draft.displayName)
        assertEquals("/p", draft.apiPath)
        assertEquals("X: 1", draft.extraHeaders)
    }

    @Test
    fun `条目缺失时草稿回落到全局槽位`() {
        val settings = AppSettings(providerId = "qwen", apiKey = "k", baseUrl = "https://q/v1", apiPath = "/p")
        val draft = initialProviderDraft(null, settings)
        assertEquals("k", draft.apiKey)
        assertEquals("https://q/v1", draft.baseUrl)
        assertEquals("/p", draft.apiPath)
        assertEquals("", draft.displayName)
    }

    // ---- 选模型写回条目：只改槽位会让下次 switchProviderSlot 用旧模型名盖回去，
    // 表现成「Key 没问题但用不了」（请求带着用户没选过的模型名）。----

    @Test
    fun `选模型写回条目时只换 model 其余字段保留`() {
        val configs = listOf(
            ProviderConfig(
                providerId = customId,
                apiKey = "k",
                baseUrl = "https://ai.example/v1",
                model = "old-model",
                models = listOf("old-model", "new-model"),
                displayName = "我的中转",
                enabled = false,
                apiPath = "/v1/chat",
                extraHeaders = "X-A: 1"
            )
        )
        val updated = selectModelInto(configs, customId, " new-model ").first()
        assertEquals("new-model", updated.model)
        assertEquals("我的中转", updated.displayName)
        assertFalse(updated.enabled)
        assertEquals("https://ai.example/v1", updated.baseUrl)
        assertEquals("/v1/chat", updated.apiPath)
        assertEquals("X-A: 1", updated.extraHeaders)
        assertEquals(listOf("old-model", "new-model"), updated.models)
    }

    @Test
    fun `选模型写回只影响目标供应商`() {
        val other = ProviderConfig(providerId = "qwen", model = "qwen-max")
        val target = ProviderConfig(providerId = customId, model = "old")
        val updated = selectModelInto(listOf(other, target), customId, "new")
        assertEquals("qwen-max", updated.first { it.providerId == "qwen" }.model)
        assertEquals("new", updated.first { it.providerId == customId }.model)
        assertEquals(2, updated.size)
    }

    @Test
    fun `目标供应商无条目时补一条`() {
        val updated = selectModelInto(emptyList(), customId, "gpt-4o")
        assertEquals(1, updated.size)
        assertEquals(customId, updated.first().providerId)
        assertEquals("gpt-4o", updated.first().model)
        assertEquals("", updated.first().apiKey)
    }

    @Test
    fun `空模型名或空供应商 id 时原样返回`() {
        val configs = listOf(ProviderConfig(providerId = customId, model = "keep"))
        assertSame(configs, selectModelInto(configs, customId, "   "))
        assertSame(configs, selectModelInto(configs, "  ", "m"))
    }
    @Test
    fun `插件可用状态在落库与运行时映射间保留`() {
        val stored = StoredProviderConfig(
            providerId = "plugin:sample.provider",
            apiKey = "",
            displayName = "Sample provider",
            models = listOf("sample-model"),
            enabled = false,
            pluginAvailable = false
        )
        val roundTrip = stored.toProviderConfig().toStoredProviderConfig()
        assertFalse(roundTrip.pluginAvailable)
        assertFalse(roundTrip.enabled)
        assertEquals(stored.models, roundTrip.models)
        assertEquals(stored.displayName, roundTrip.displayName)
    }

    // ---- 详情页离页草稿提交：目标必须是草稿所属供应商，不是提交时刻的当前供应商 ----

    @Test
    fun `离页提交草稿只写所属供应商不串到新选中的插件供应商`() {
        // 复现：先选中自定义供应商「百度千帆」，切到插件供应商后旧详情页 onDispose 才提交草稿。
        val configs = listOf(
            ProviderConfig(providerId = customId, apiKey = "", baseUrl = "", displayName = "旧名字"),
            ProviderConfig(providerId = "plugin:workbuddy", apiKey = "", baseUrl = "", displayName = "WorkBuddy")
        )
        // 草稿属于上一页的自定义供应商（ownerId=customId）；离页那一刻全局 providerId
        // 已指向插件供应商。旧实现按「提交时刻的当前供应商」定位，会把这份草稿串写进插件条目。
        val draft = ProviderDraft(apiKey = "k-baidu", baseUrl = "https://baidu.example/v1", displayName = "百度千帆")

        // 修复后：详情页冻结 ownerId，草稿按 customId 定位，与当前选中的插件供应商无关。
        val out = applyProviderDraft(configs, customId, draft)

        // 关键回归点：插件条目纹丝不动，自定义供应商才拿到草稿。
        val plugin = out.first { it.providerId == "plugin:workbuddy" }
        assertEquals("WorkBuddy", plugin.displayName)
        assertEquals("", plugin.apiKey)
        assertEquals("", plugin.baseUrl)
        val owner = out.first { it.providerId == customId }
        assertEquals("百度千帆", owner.displayName)
        assertEquals("k-baidu", owner.apiKey)
        assertEquals("https://baidu.example/v1", owner.baseUrl)
        // 入参不可变
        assertEquals("WorkBuddy", configs.first { it.providerId == "plugin:workbuddy" }.displayName)
    }

    @Test
    fun `草稿提交到不存在的供应商时新增条目且只改该条目`() {
        val configs = listOf(ProviderConfig(providerId = "openai", displayName = "OpenAI"))
        val out = applyProviderDraft(configs, "plugin:new.plugin", ProviderDraft(displayName = "New Plugin", apiKey = "  k  "))
        assertEquals(2, out.size)
        assertEquals("OpenAI", out.first { it.providerId == "openai" }.displayName)
        val added = out.first { it.providerId == "plugin:new.plugin" }
        assertEquals("New Plugin", added.displayName)
        assertEquals("k", added.apiKey) // trim 生效
    }

    @Test
    fun `草稿提交保留条目非草稿字段(models enabled replayReasoning)`() {
        val configs = listOf(
            ProviderConfig(
                providerId = customId,
                displayName = "百度千帆",
                models = listOf("ernie-4"),
                enabled = false,
                replayReasoning = true,
                pluginAvailable = false
            )
        )
        val out = applyProviderDraft(configs, customId, ProviderDraft(displayName = "新名字"))
        val kept = out.first()
        assertEquals("新名字", kept.displayName)
        assertEquals(listOf("ernie-4"), kept.models)
        assertFalse(kept.enabled)
        assertTrue(kept.replayReasoning)
    }

    // ---- 详情页草稿快照：providerId 切换后，旧快照必须仍提交旧供应商自己的值 ----

    @Test
    fun `providerId 切换后旧快照仍提交旧供应商自己的草稿且 models 不变`() {
        // 复现：详情页先打开魔搭条目（ownerId=customId），异步新建并切到 Axis AI 后
        // providerId 变化、旧 DisposableEffect 才 dispose。旧实现用 rememberUpdatedState
        // 共享同一个 State，onDispose 读到的是新供应商的草稿，把魔搭条目改成 Axis AI 的名字/Key/URL。
        val configs = listOf(
            ProviderConfig(
                providerId = customId,
                apiKey = "k-modelscope",
                baseUrl = "https://api-inference.modelscope.cn/v1",
                displayName = "魔搭",
                models = listOf("Qwen/Qwen3-235B-A22B", "deepseek-ai/DeepSeek-V3.1")
            ),
            ProviderConfig(providerId = "custom:1797404561365", displayName = "Axis AI")
        )
        // 打开魔搭页时建立的快照（providerId 与草稿绑定）
        val ownerA = ProviderDraftSnapshot(
            providerId = customId,
            initial = ProviderDraft(
                apiKey = "k-modelscope",
                baseUrl = "https://api-inference.modelscope.cn/v1",
                displayName = "魔搭"
            )
        )
        // providerId 切到新供应商：新快照被新建并被输入改写成新供应商的草稿
        val ownerB = ProviderDraftSnapshot("custom:1797404561365", ProviderDraft())
        ownerB.draft = ProviderDraft(
            apiKey = "sk-axis",
            baseUrl = "https://axis.example/v1",
            displayName = "Axis AI"
        )
        // 两个快照各自独立，ownerB 的改写不会污染 ownerA
        assertEquals("k-modelscope", ownerA.draft.apiKey)
        assertEquals("sk-axis", ownerB.draft.apiKey)

        // 旧 effect 的 onDispose 提交的是 ownerA 快照
        val out = applyProviderDraft(configs, ownerA.providerId, ownerA.draft)

        val a = out.first { it.providerId == customId }
        assertEquals("魔搭", a.displayName)
        assertEquals("k-modelscope", a.apiKey)
        assertEquals("https://api-inference.modelscope.cn/v1", a.baseUrl)
        // 模型列表不在草稿里，必须原样保留（与用户截图「模型数没变」一致）
        assertEquals(listOf("Qwen/Qwen3-235B-A22B", "deepseek-ai/DeepSeek-V3.1"), a.models)
        // 另一家条目完全不受影响
        val b = out.first { it.providerId == "custom:1797404561365" }
        assertEquals("Axis AI", b.displayName)
        assertEquals("", b.apiKey)
        assertEquals("", b.baseUrl)
    }

    // ---- 进入非当前供应商详情：只改该供应商条目，不动当前供应商与当前模型 ----

    @Test
    fun `对非当前供应商写入配置不改动当前供应商的槽位值`() {
        val current = AppSettings(
            providerId = "deepseek",
            model = "deepseek-flash",
            apiKey = "k-current",
            baseUrl = "https://api.deepseek.com/v1",
            providerConfigs = listOf(
                ProviderConfig(
                    providerId = "deepseek",
                    apiKey = "k-current",
                    baseUrl = "https://api.deepseek.com/v1",
                    model = "deepseek-flash"
                ),
                ProviderConfig(
                    providerId = "kimi",
                    apiKey = "k-kimi",
                    baseUrl = "https://api.moonshot.cn/v1",
                    model = "kimi-k2"
                )
            )
        )
        var seen: ProviderConfig? = null
        val out = upsertProviderConfig(current.providerConfigs, "kimi", current) {
            seen = it
            it.copy(displayName = "月之暗面")
        }
        // 非当前供应商的基线不得并进当前供应商的槽位值，否则会把当前供应商的 Key/URL 串到别家
        assertEquals("k-kimi", seen?.apiKey)
        assertEquals("https://api.moonshot.cn/v1", seen?.baseUrl)
        assertEquals("月之暗面", out.first { it.providerId == "kimi" }.displayName)
        // 当前供应商的条目与全局槽位（当前供应商 / 当前模型）都未被触碰
        assertEquals("deepseek-flash", out.first { it.providerId == "deepseek" }.model)
        assertEquals("deepseek", current.providerId)
        assertEquals("deepseek-flash", current.model)
    }

    @Test
    fun `非当前供应商的草稿初值不回落当前供应商的槽位值`() {
        val settings = AppSettings(
            providerId = "deepseek",
            apiKey = "k-current",
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-flash"
        )
        val other = initialProviderDraft(null, settings, "kimi")
        assertEquals("", other.apiKey)
        assertEquals("", other.baseUrl)
        // 当前供应商仍回落槽位（保持原有行为）
        val currentDraft = initialProviderDraft(null, settings, "deepseek")
        assertEquals("k-current", currentDraft.apiKey)
    }

    @Test
    fun `为非当前供应商保存模型清单不动当前供应商的模型`() {
        val current = AppSettings(
            providerId = "deepseek",
            model = "deepseek-flash",
            providerConfigs = listOf(
                ProviderConfig(providerId = "deepseek", model = "deepseek-flash", models = listOf("deepseek-flash")),
                ProviderConfig(providerId = "kimi", model = "kimi-k2", models = listOf("kimi-k2"))
            )
        )
        val out = saveProviderModelsInto(
            current.providerConfigs, "kimi", listOf("kimi-k2", "kimi-k3"), null, current
        )
        assertEquals(listOf("kimi-k2", "kimi-k3"), out.first { it.providerId == "kimi" }.models)
        assertEquals("deepseek-flash", out.first { it.providerId == "deepseek" }.model)
        assertEquals("deepseek-flash", current.model)
        assertEquals("deepseek", current.providerId)
    }

    @Test
    fun `视觉生成端点字段支持草稿清洗与存储往返`() {
        val draft = ProviderDraft(
            apiKey = "k-glm",
            baseUrl = "https://open.bigmodel\n.cn/api/paas/v4",
            imageBaseUrl = " https://img.example\r\n.com/v1\u200B ",
            imageApiPath = "\t/custom/images ",
            videoBaseUrl = "https://vid.example\n.com/v1\uFEFF",
            videoApiPath = " /custom/videos\n ",
            videoResultPath = " /async-result/{id}\r\n "
        )
        val out = applyProviderDraft(emptyList(), "glm", draft)
        val cfg = out.first { it.providerId == "glm" }
        assertEquals("https://open.bigmodel.cn/api/paas/v4", cfg.baseUrl)
        assertEquals("https://img.example.com/v1", cfg.imageBaseUrl)
        assertEquals("/custom/images", cfg.imageApiPath)
        assertEquals("https://vid.example.com/v1", cfg.videoBaseUrl)
        assertEquals("/custom/videos", cfg.videoApiPath)
        assertEquals("/async-result/{id}", cfg.videoResultPath)

        val roundTrip = cfg.toStoredProviderConfig().toProviderConfig()
        assertEquals(cfg.imageBaseUrl, roundTrip.imageBaseUrl)
        assertEquals(cfg.imageApiPath, roundTrip.imageApiPath)
        assertEquals(cfg.videoBaseUrl, roundTrip.videoBaseUrl)
        assertEquals(cfg.videoApiPath, roundTrip.videoApiPath)
        assertEquals(cfg.videoResultPath, roundTrip.videoResultPath)

        val backToDraft = initialProviderDraft(roundTrip, AppSettings(providerId = "glm"), "glm")
        assertEquals("https://img.example.com/v1", backToDraft.imageBaseUrl)
        assertEquals("/custom/images", backToDraft.imageApiPath)
        assertEquals("https://vid.example.com/v1", backToDraft.videoBaseUrl)
        assertEquals("/custom/videos", backToDraft.videoApiPath)
        assertEquals("/async-result/{id}", backToDraft.videoResultPath)
    }

    @Test
    fun `saveCurrentProviderInto 保留生图生视频端点与插件状态字段`() {
        val existing = ProviderConfig(
            providerId = "zhipu",
            apiKey = "old-key",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            model = "glm-4",
            replayReasoning = true,
            pluginAvailable = true,
            imageBaseUrl = "https://img.example.com/v1",
            imageApiPath = "/custom/images",
            videoBaseUrl = "https://vid.example.com/v1",
            videoApiPath = "/custom/videos",
            videoResultPath = "/async-result/{id}"
        )
        val current = AppSettings(
            providerId = "zhipu",
            apiKey = "new-key",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            model = "glm-4-plus",
            providerConfigs = listOf(existing)
        )
        val saved = saveCurrentProviderInto(current.providerConfigs, current).first()
        assertEquals("new-key", saved.apiKey)
        assertEquals("glm-4-plus", saved.model)
        assertEquals(true, saved.replayReasoning)
        assertEquals(true, saved.pluginAvailable)
        assertEquals("https://img.example.com/v1", saved.imageBaseUrl)
        assertEquals("/custom/images", saved.imageApiPath)
        assertEquals("https://vid.example.com/v1", saved.videoBaseUrl)
        assertEquals("/custom/videos", saved.videoApiPath)
        assertEquals("/async-result/{id}", saved.videoResultPath)
    }

    @Test
    fun `zhipu 覆写 videoBaseUrl 后草稿允许清空 videoResultPath`() {
        val relay = ProviderConfig(
            providerId = "zhipu",
            videoBaseUrl = "https://relay.example.com/v1",
            videoResultPath = ""
        )
        val draft = initialProviderDraft(relay, AppSettings(providerId = "zhipu"), "zhipu")
        assertEquals("", draft.videoResultPath)

        val official = ProviderConfig(providerId = "zhipu", videoBaseUrl = "", videoResultPath = "")
        val officialDraft = initialProviderDraft(official, AppSettings(providerId = "zhipu"), "zhipu")
        assertEquals("/async-result/{id}", officialDraft.videoResultPath)
    }

}
