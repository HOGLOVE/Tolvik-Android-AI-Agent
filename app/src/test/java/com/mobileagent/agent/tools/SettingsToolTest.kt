package com.mobileagent.agent.tools

import com.mobileagent.model.StoredProviderConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖 [SettingsTool] 的**确认闸门**（三层闸里唯一不碰 DataStore 的部分）。
 *
 * 为什么用 Unsafe 造实例：`SettingsTool(settingsStore: SettingsStore)` 的依赖
 * `SettingsStore(context: Context)` 在纯 JVM 单测里无法构造（项目无 Robolectric/mock）。
 * 本文件断言的所有路径（`needsConfirmation`、`preview` 的早退分支）只读静态注册表，
 * 不会解引用该字段——所以传一个从未被读的空引用是安全的，而不是在伪造行为。
 *
 * 未覆盖（跳过并记录，不写「抄实现」式断言）：
 * - `invoke` / `get` / `set` / `batch` 的实写与回滚路径：需真实 DataStore；
 * - `preview` 命中 CONFIRM 的分支：内部读 `maskedValues()`（即 store）；
 * - `renderKeys` / `renderValues` / `currentValues`：同上。
 */
class SettingsToolTest {

    private val tool: SettingsTool = newToolWithoutStore()

    private fun newToolWithoutStore(): SettingsTool {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, SettingsTool::class.java) as SettingsTool
    }

    private fun args(vararg pairs: Pair<String, String>): JsonObject = buildJsonObject {
        pairs.forEach { (k, v) -> put(k, v) }
    }

    /** `needsConfirmation` 是 suspend，但实现不切线程、不挂起。 */
    private fun confirm(args: JsonObject): Boolean = runBlocking { tool.needsConfirmation(args) }

    private fun preview(args: JsonObject): String? = runBlocking { tool.preview(args) }

    // ---------------------------------------------------------------- needsConfirmation：set

    @Test
    fun autoLevelKeyNeedsNoConfirmation() {
        // temperature 是 AUTO 级：直接写，不该为此弹卡片
        assertFalse(confirm(args("action" to "set", "key" to "temperature", "value" to "0.7")))
    }

    @Test
    fun confirmLevelKeyNeedsConfirmation() {
        assertTrue(
            "base_url 是 CONFIRM 级",
            confirm(args("action" to "set", "key" to "base_url", "value" to "https://x"))
        )
        assertTrue(
            "system_prompt 是 CONFIRM 级",
            confirm(args("action" to "set", "key" to "system_prompt", "value" to "hi"))
        )
        assertTrue(
            "sub_agent_enabled 是 CONFIRM 级",
            confirm(args("action" to "set", "key" to "sub_agent_enabled", "value" to "true"))
        )
    }

    @Test
    fun subAgentEnabledSpecAndWriterAreWired() {
        val spec = SettingsKeys.writableSpec("sub_agent_enabled")
        assertNotNull("sub_agent_enabled 应注册且可写", spec)
        assertEquals(SettingsKeys.Level.CONFIRM, spec!!.level)
        assertTrue(SettingsKeys.parse(spec, "true") is SettingsKeys.Result.Ok)
        assertTrue(SettingsKeys.parse(spec, "false") is SettingsKeys.Result.Ok)
        assertTrue(SettingsKeys.parse(spec, "not_a_bool") is SettingsKeys.Result.Err)
        assertNotNull("sub_agent_enabled 应注册写入器", SettingsWriters.all["sub_agent_enabled"])
    }

    @Test
    fun proposeLevelKeyNeedsNoConfirmation() {
        // PROPOSE 级在 invoke 里直接拒写，先弹卡片只会让用户白点一次「允许」
        assertFalse(confirm(args("action" to "set", "key" to "api_key", "value" to "sk-x")))
        assertFalse(confirm(args("action" to "set", "key" to "github_token", "value" to "ghp-x")))
    }

    @Test
    fun unknownKeyNeedsNoConfirmation() {
        // 未知键会在 invoke 里报错，不需要确认
        assertFalse(confirm(args("action" to "set", "key" to "no_such_key", "value" to "1")))
    }

    @Test
    fun setKeyIsTrimmedBeforeLevelLookup() {
        // 模型常带空白：必须 trim 后再查注册表，否则 CONFIRM 键会被当未知键跳过确认
        assertTrue(confirm(args("action" to "set", "key" to "  base_url  ", "value" to "https://x")))
    }

    @Test
    fun readOnlyActionsNeverNeedConfirmation() {
        assertFalse(confirm(args("action" to "get")))
        assertFalse(confirm(args("action" to "keys")))
        assertFalse("缺 action 时默认 get", confirm(buildJsonObject { }))
    }

    // ---------------------------------------------------------------- needsConfirmation：batch

    @Test
    fun batchAllAutoNeedsNoConfirmation() {
        val items = """[{"key":"temperature","value":"0.7"},{"key":"verbosity","value":"CONCISE"}]"""
        assertFalse(confirm(args("action" to "batch", "items" to items)))
    }

    @Test
    fun batchWithOneConfirmNeedsConfirmation() {
        val items = """[{"key":"temperature","value":"0.7"},{"key":"base_url","value":"https://x"}]"""
        assertTrue(confirm(args("action" to "batch", "items" to items)))
    }

    @Test
    fun batchAllConfirmNeedsConfirmation() {
        val items = """[{"key":"base_url","value":"https://x"},{"key":"api_path","value":"/v1"}]"""
        assertTrue(confirm(args("action" to "batch", "items" to items)))
    }

    @Test
    fun batchContainingProposeSkipsConfirmation() {
        // 只要含 PROPOSE 键，整批必然被拒写，确认卡片没有意义
        val items = """[{"key":"base_url","value":"https://x"},{"key":"api_key","value":"sk-x"}]"""
        assertFalse(confirm(args("action" to "batch", "items" to items)))
    }

    @Test
    fun batchContainingUnknownKeySkipsConfirmation() {
        val items = """[{"key":"base_url","value":"https://x"},{"key":"no_such_key","value":"1"}]"""
        assertFalse(confirm(args("action" to "batch", "items" to items)))
    }

    @Test
    fun batchWithoutAnyConfirmItemSkipsConfirmation() {
        val autoOnly = """[{"key":"model","value":"kimi-k2"},{"key":"stream_enabled","value":"true"}]"""
        assertFalse(confirm(args("action" to "batch", "items" to autoOnly)))
    }

    @Test
    fun emptyOrBlankBatchNeedsNoConfirmation() {
        assertFalse(confirm(args("action" to "batch", "items" to "")))
        assertFalse(confirm(args("action" to "batch", "items" to "[]")))
        assertFalse(confirm(buildJsonObject { put("action", "batch") }))
    }

    @Test
    fun malformedBatchNeedsNoConfirmation() {
        // 解析失败时 invoke 会报「batch 需要非空的 items」，不该先弹卡片
        assertFalse(confirm(args("action" to "batch", "items" to "not-json")))
        assertFalse(confirm(args("action" to "batch", "items" to """{"key":"base_url"}""")))
        assertFalse(confirm(args("action" to "batch", "items" to "[1,2,3]")))
    }

    @Test
    fun batchElementWithoutKeyIsIgnored() {
        // 缺 key 的元素在 parseBatch 里被丢弃 -> 只剩空列表 -> 无需确认
        assertFalse(confirm(args("action" to "batch", "items" to """[{"value":"https://x"}]""")))
    }

    @Test
    fun batchKeyIsTrimmedBeforeLevelLookup() {
        val items = """[{"key":" base_url ","value":"https://x"}]"""
        assertTrue(confirm(args("action" to "batch", "items" to items)))
    }

    // ---------------------------------------------------------------- preview 的早退分支

    @Test
    fun previewReturnsNullForNonConfirmSet() {
        assertNull(preview(args("action" to "set", "key" to "temperature", "value" to "0.7")))
        assertNull(preview(args("action" to "set", "key" to "api_key", "value" to "sk-x")))
        assertNull(preview(args("action" to "set", "key" to "no_such_key", "value" to "1")))
    }

    @Test
    fun previewReturnsNullForReadOnlyActions() {
        assertNull(preview(args("action" to "keys")))
        assertNull(preview(args("action" to "get")))
        assertNull(preview(buildJsonObject { }))
    }

    @Test
    fun previewReturnsNullForAutoOnlyBatch() {
        val items = """[{"key":"temperature","value":"0.7"}]"""
        assertNull(preview(args("action" to "batch", "items" to items)))
    }

    // ---------------------------------------------------------------- 元信息

    @Test
    fun confirmIsPerCallOnly() {
        // 设置类不允许「本会话总是允许」把整类展开
        assertTrue(tool.confirmPerCall)
    }

    @Test
    fun propertiesDescribeEveryArgumentAndAction() {
        // 说明：`name` / `requiredArgs` 是字段初始化器产物，Unsafe 分配会跳过初始化，
        // 在这个「没有构造过」的实例上读不到真值——所以本文件不对此断言（避免假绿）。
        // 它们的真实取值由 SettingsKeysTest / 工具注册表相关用例覆盖。
        val props = tool.properties()
        listOf("action", "key", "keys", "query", "group", "value", "items", "patch", "op", "provider_id").forEach { key ->
            assertNotNull("properties 缺 $key", props[key])
        }
        val actionDesc = props["action"].toString()
        listOf(
            "keys", "get", "set", "batch", "patch",
            "list_providers", "switch_provider", "update_provider", "undo"
        ).forEach { action ->
            assertTrue("action 描述缺 $action", actionDesc.contains(action))
        }
    }

    // ---------------------------------------------------------------- 1.24.15 新增：patch / provider / undo 闸门与纯函数

    @Test
    fun browserEvalAndMountSdcardNeedConfirmation() {
        assertTrue(confirm(args("action" to "set", "key" to "browser_eval_enabled", "value" to "true")))
        assertTrue(confirm(args("action" to "set", "key" to "mount_sdcard", "value" to "true")))
    }

    @Test
    fun patchQuickPromptsIsAutoWhileSidecarPromptsNeedsConfirm() {
        assertFalse(
            "quick_prompts 增量 patch 直接生效",
            confirm(args("action" to "patch", "key" to "quick_prompts", "op" to "add", "value" to """{"title":"翻译","body":"翻成英文"}"""))
        )
        assertFalse(
            "sidecar_prompts 增量 patch 已纳入 autoPatchKeys（支持 undo）",
            confirm(args("action" to "patch", "key" to "sidecar_prompts", "patch" to """{"title":"简短标题"}"""))
        )
        assertTrue(
            "sidecar_prompts 整体 set 仍需确认（非全局 ALLOW）",
            confirm(args("action" to "set", "key" to "sidecar_prompts", "value" to """{"title":"简短标题"}"""))
        )
        assertFalse(
            "favorite_models 增量 patch 走 AUTO",
            confirm(args("action" to "patch", "key" to "favorite_models", "op" to "add", "value" to "deepseek-chat"))
        )
    }

    @Test
    fun switchProviderAndUndoAreAutoWhileUpdateProviderNeedsConfirm() {
        assertFalse(confirm(args("action" to "list_providers")))
        assertFalse(confirm(args("action" to "switch_provider", "provider_id" to "zhipu")))
        assertFalse(confirm(args("action" to "undo")))
        assertTrue(
            confirm(
                args(
                    "action" to "update_provider",
                    "provider_id" to "zhipu",
                    "patch" to """{"video_result_path":"/async-result/{id}"}"""
                )
            )
        )
        assertFalse(
            "含禁止字段 api_key 时直接拒写，不弹确认",
            confirm(
                args(
                    "action" to "update_provider",
                    "provider_id" to "zhipu",
                    "patch" to """{"api_key":"sk-evil"}"""
                )
            )
        )
    }

    @Test
    fun filterSpecsMatchesQueryAndGroup() {
        val byQuery = SettingsPatch.filterSpecs(SettingsKeys.all, query = "压缩")
        assertTrue(byQuery.any { it.key == "auto_compress" })
        assertTrue(byQuery.any { it.key == "compress_model" })
        assertTrue(byQuery.size < SettingsKeys.all.size)

        val byGroup = SettingsPatch.filterSpecs(SettingsKeys.all, group = "外观")
        assertTrue(byGroup.isNotEmpty())
        assertTrue(byGroup.all { it.group == "外观" })
    }

    @Test
    fun jsonObjectPatchMergesAndDeletesNullKeys() {
        val merged = SettingsPatch.applyJsonObjectPatch(
            currentRaw = """{"title":true,"memory":true}""",
            patchRaw = """{"title":false,"summary":true}"""
        ) as SettingsPatch.Outcome.Ok
        assertTrue(merged.value.contains("\"title\":false"))
        assertTrue(merged.value.contains("\"memory\":true"))
        assertTrue(merged.value.contains("\"summary\":true"))

        val removed = SettingsPatch.applyJsonObjectPatch(
            currentRaw = merged.value,
            patchRaw = """{"memory":null}"""
        ) as SettingsPatch.Outcome.Ok
        assertFalse(removed.value.contains("\"memory\""))
    }

    @Test
    fun jsonArrayPatchSupportsAddUpsertAndRemove() {
        val added = SettingsPatch.applyJsonArrayPatch(
            currentRaw = """[{"title":"润色","body":"帮我润色"}]""",
            opRaw = "add",
            valueRaw = """{"title":"翻译","body":"翻成英文"}"""
        ) as SettingsPatch.Outcome.Ok
        assertTrue(added.value.contains("润色"))
        assertTrue(added.value.contains("翻译"))

        val dup = SettingsPatch.applyJsonArrayPatch(
            currentRaw = added.value,
            opRaw = "add",
            valueRaw = """{"title":"翻译","body":"新正文"}"""
        )
        assertTrue(dup is SettingsPatch.Outcome.Err)

        val upserted = SettingsPatch.applyJsonArrayPatch(
            currentRaw = added.value,
            opRaw = "upsert",
            valueRaw = """{"title":"翻译","body":"新正文"}"""
        ) as SettingsPatch.Outcome.Ok
        assertTrue(upserted.value.contains("新正文"))
        assertFalse(upserted.value.contains("翻成英文"))

        val removed = SettingsPatch.applyJsonArrayPatch(
            currentRaw = upserted.value,
            opRaw = "remove",
            valueRaw = "翻译"
        ) as SettingsPatch.Outcome.Ok
        assertFalse(removed.value.contains("翻译"))
        assertTrue(removed.value.contains("润色"))
    }

    @Test
    fun providerNonSecretPatchRejectsSecretsAndPreservesCiphertext() {
        val bad = SettingsPatch.parseProviderNonSecretPatch("""{"api_key":"sk-123"}""")
        assertTrue(bad is SettingsPatch.Outcome.Err)
        val badHosts = SettingsPatch.parseProviderNonSecretPatch("""{"allow_cleartext_hosts":"127.0.0.1"}""")
        assertTrue(badHosts is SettingsPatch.Outcome.Err)

        val ok = SettingsPatch.parseProviderNonSecretPatch(
            """{"model":"glm-4-plus","video_result_path":"/async-result/{id}","enabled":true}"""
        ) as SettingsPatch.Outcome.Ok
        val orig = StoredProviderConfig(
            providerId = "zhipu",
            apiKey = "enc:SECRET_CIPHER_DO_NOT_TOUCH",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            model = "glm-4",
            allowCleartextHosts = listOf("127.0.0.1")
        )
        val updated = SettingsPatch.applyNonSecretProviderPatch(orig, ok.value)
        assertEquals("enc:SECRET_CIPHER_DO_NOT_TOUCH", updated.apiKey)
        assertEquals(listOf("127.0.0.1"), updated.allowCleartextHosts)
        assertEquals("glm-4-plus", updated.model)
        assertEquals("/async-result/{id}", updated.videoResultPath)
    }

    @Test
    fun providerNonSecretPatchSupportsIncrementalModelsAndUndoRestore() {
        val orig = StoredProviderConfig(
            providerId = "deepseek",
            apiKey = "enc:KEEP_ME",
            models = listOf("deepseek-chat", "deepseek-reasoner")
        )
        val prevSnapshot = SettingsPatch.readProviderField(orig, "models")

        val addParsed = SettingsPatch.parseProviderNonSecretPatch(
            """{"add_models":["deepseek-flash","deepseek-chat"]}"""
        ) as SettingsPatch.Outcome.Ok
        val afterAdd = SettingsPatch.applyNonSecretProviderPatch(orig, addParsed.value)
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner", "deepseek-flash"), afterAdd.models)
        assertEquals("enc:KEEP_ME", afterAdd.apiKey)

        val removeParsed = SettingsPatch.parseProviderNonSecretPatch(
            """{"remove_models":"deepseek-chat"}"""
        ) as SettingsPatch.Outcome.Ok
        val afterRemove = SettingsPatch.applyNonSecretProviderPatch(afterAdd, removeParsed.value)
        assertEquals(listOf("deepseek-reasoner", "deepseek-flash"), afterRemove.models)

        // 撤回：用之前快照恢复原始模型列表
        val restored = SettingsPatch.applyNonSecretProviderPatch(afterRemove, mapOf("models" to prevSnapshot))
        assertEquals(orig.models, restored.models)
    }
}
