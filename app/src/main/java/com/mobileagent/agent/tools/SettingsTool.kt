package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.stringArg
import com.mobileagent.agent.sidecar.SidecarKind
import com.mobileagent.agent.sidecar.sidecarEnabledFor
import com.mobileagent.data.prefs.*
import android.content.Context
import com.mobileagent.model.AppLanguage
import com.mobileagent.model.ProviderConfig
import com.mobileagent.model.StoredProviderConfig
import com.mobileagent.model.isPluginProviderId
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ProviderSlot
import com.mobileagent.model.ThemeCustomPalette
import com.mobileagent.model.ToolResult
import com.mobileagent.model.knownProviderIds
import com.mobileagent.model.parseModelRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 让 AI 读取/修改应用设置。
 *
 * 1.23.40 起采用三层闸（[SettingsKeys.Level]）：
 * - AUTO：直接写；
 * - CONFIRM：本次调用先经 [needsConfirmation] 触发确认浮层，[preview] 给出「旧值→新值」，
 *   用户放行后才写；
 * - PROPOSE：一律拒写，返回「去设置页改」的指引。
 *
 * 1.24.15 增强（除权限/凭证外高度自动化）：
 * - keys / get 支持按关键词与分组过滤；指定 key/keys 读取时免 120 字截断；
 * - 新增 patch（JSON 对象键级合并 / JSON 数组增量 add/remove/upsert，quick_prompts 增量直写）；
 * - 新增 list_providers / switch_provider（AUTO 原子切换）/ update_provider（CONFIRM 原地改非密钥项）；
 * - 所有写入回显「旧值 → 新值」，并提供最近 10 步 undo 一键撤回（绝不留存明文密钥）。
 */
class SettingsTool(
    private val settingsStore: SettingsStore,
    /** 确认卡文案；默认中文兜底，应用内装配传 [AndroidPreviewStrings]。 */
    private val strings: PreviewStrings = DefaultPreviewStrings,
    /** 同步 SharedPreferences 设置（应用语言 / Linux 容器兼容模式）桥接。 */
    private val localBridge: LocalSettingsBridge? = null,
    /** 可用的（已启用且已信任）网页读取器 ID 列表提供器，用于 diagnose 悬空检测与白名单校验。 */
    private val readUrlAdaptersProvider: (() -> List<String>)? = null
) : AgentTool {

    @Serializable
    private sealed class UndoEntry {
        @Serializable
        data class Settings(val previousValues: List<Pair<String, String>>, val summary: String) : UndoEntry()
        @Serializable
        data class ProviderSwitch(val previousProviderId: String, val toProviderId: String) : UndoEntry()
        @Serializable
        data class ProviderUpdate(
            val providerId: String,
            val previousFields: Map<String, String>,
            val syncActiveSlot: Boolean
        ) : UndoEntry()
        @Serializable
        data class ProviderAdd(val providerId: String) : UndoEntry()
        @Serializable
        data class ReadUrlAdapter(val previousAdapter: String) : UndoEntry()
        @Serializable
        data class RedactedPlaceholder(val summary: String) : UndoEntry()
    }

    private val stateJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val undoLock = Any()
    private var undoLoaded = false
    private val undoStack = ArrayDeque<UndoEntry>()
    @Volatile
    private var extensionHealthProvider: (suspend () -> ExtensionHealthSnapshot)? = null

    private fun valueReader(): SettingsValueReader = SettingsValueReader(
        settingsStore = settingsStore,
        localBridge = localBridge,
        encodeJson = ENCODE_JSON
    )

    private fun batchExecutor(): SettingsBatchExecutor = SettingsBatchExecutor(
        settingsStore = settingsStore,
        currentValues = { currentValues() },
        applyValue = { k, v -> applyValue(k, v) },
        proposeHint = { spec -> proposeHint(spec) },
        formatDisplayValue = { k, raw -> formatDisplayValue(k, raw) },
        compact = { text -> compact(text) },
        recordSettingsUndo = { pairs, summary -> pushUndo(UndoEntry.Settings(pairs, summary)) }
    )

    private fun profileManager(): SettingsProfileManager = SettingsProfileManager(
        localBridge = localBridge,
        stateJson = STATE_JSON,
        currentValues = { currentValues() },
        applyValue = { k, v -> applyValue(k, v) },
        recordSettingsUndo = { pairs, summary -> pushUndo(UndoEntry.Settings(pairs, summary)) }
    )

    /** 挂载扩展健康快照提供器（供 diagnose 检测未信任代码插件与空工具 MCP 服务）。 */
    internal fun attachExtensionHealthProvider(
        provider: suspend () -> ExtensionHealthSnapshot
    ): SettingsTool = apply { extensionHealthProvider = provider }

    private fun ensureUndoLoadedLocked() {
        if (undoLoaded) return
        undoLoaded = true
        val raw = localBridge?.readUndoJson().orEmpty()
        if (raw.isBlank()) return
        val restored = runCatching {
            stateJson.decodeFromString(ListSerializer(UndoEntry.serializer()), raw)
        }.getOrDefault(emptyList())
        undoStack.clear()
        restored.takeLast(MAX_UNDO_DEPTH).forEach { undoStack.addLast(it) }
    }

    private fun persistUndoLocked() {
        val bridge = localBridge ?: return
        // 安全边界：extra_headers 可能含 Bearer Token / API Key，仅保留在进程内 undoStack，
        // 落盘时替换为不含密文的占位符，避免重启后 undo 静默跳过并误回滚更早一项设置。
        val persistable = undoStack.map { entry ->
            when {
                entry is UndoEntry.Settings && entry.previousValues.any { (k, _) -> k == "extra_headers" } ->
                    UndoEntry.RedactedPlaceholder(entry.summary)
                entry is UndoEntry.ProviderUpdate && "extra_headers" in entry.previousFields ->
                    UndoEntry.RedactedPlaceholder("供应商「${entry.providerId}」的 extra_headers 修改")
                else -> entry
            }
        }
        val encoded = stateJson.encodeToString(ListSerializer(UndoEntry.serializer()), persistable)
        bridge.writeUndoJson(encoded)
    }

    override val name = "settings"

    override val description =
        "读取或修改应用设置（除权限/凭证外高度自动化）。action：" +
            "keys 查键（支持 query/group 过滤）、get 查值（支持 key/keys/group；指定键返回完整值不截断）、" +
            "set 修改、batch 批量原子修改、patch 增量修改 JSON 对象或数组、" +
            "list_providers 列出供应商非密钥信息、switch_provider 原子切换当前供应商、" +
            "update_provider 修改供应商非密钥字段、add_provider 新建无密钥自定义供应商、" +
            "delete_provider 删除非当前自定义供应商、reset_read_url_adapter 重置首选网页读取器为自动、" +
            "set_read_url_adapter 在已启用且受信任的网页读取器白名单内切换、" +
            "save_profile/list_profiles/load_profile/delete_profile 管理非凭证配置方案、" +
            "diagnose 只读诊断配置健康状态、" +
            "undo 撤回最近一次对话设置改动。" +
            "写入等级：auto 直接生效；confirm 先弹旧值→新值确认卡；propose 属权限/凭证类，仅提示去设置页。凭证永远脱敏。"

    override val requiredArgs = listOf("action")

    /** 设置类的确认只对单次调用有效：不允许「本会话总是允许」把整类设置放开。 */
    override val confirmPerCall: Boolean get() = true

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put(
                "description",
                "keys / get / set / batch / patch / list_providers / switch_provider / update_provider / add_provider / delete_provider / reset_read_url_adapter / set_read_url_adapter / save_profile / list_profiles / load_profile / delete_profile / diagnose / undo"
            )
        }
        putJsonObject("key") {
            put("type", "string")
            put("description", "get / set / patch：设置键名（可改项见 keys）")
        }
        putJsonObject("keys") {
            put("type", "string")
            put("description", "get：逗号分隔的多个键名或 JSON 字符串数组；指定 key 或 keys 时返回完整值不截断")
        }
        putJsonObject("query") {
            put("type", "string")
            put("description", "keys：按关键词过滤键名、分组或说明")
        }
        putJsonObject("group") {
            put("type", "string")
            put("description", "keys / get：按分组过滤")
        }
        putJsonObject("value") {
            put("type", "string")
            put(
                "description",
                "set：新值（开关可用 true/false、1/0、on/off、是/否、开/关）；" +
                    "patch(数组 op)：单个元素字符串或 JSON 对象"
            )
        }
        putJsonObject("items") {
            put("type", "string")
            put(
                "description",
                "batch：JSON 数组，元素形如 {\"key\":\"temperature\",\"value\":\"0.7\"}；" +
                    "先全部校验再原子写入，任一失败则整体不写"
            )
        }
        putJsonObject("patch") {
            put("type", "string")
            put(
                "description",
                "patch(JSON 对象键) 或 update_provider：增量合并的 JSON 对象（对象键中值为 null 表示删除该字段；update_provider 还支持 models / add_models / remove_models）"
            )
        }
        putJsonObject("op") {
            put("type", "string")
            put("description", "patch(JSON 数组键)：add / remove / upsert")
        }
        putJsonObject("provider_id") {
            put("type", "string")
            put("description", "switch_provider / update_provider / add_provider / delete_provider：目标供应商 id（可用 list_providers 查看）")
        }
        putJsonObject("name") {
            put("type", "string")
            put("description", "save_profile / load_profile / delete_profile：配置方案名称")
        }
    }

    // ---------------------------------------------------------------- 确认与预览

    /** 当前是否处于全局「自动允许」模式（Fail-Closed：读取异常或单测无 store 时视为 false，保留确认）。 */
    private suspend fun isGlobalAutoAllow(): Boolean = runCatching {
        settingsStore.settings.first().toolPermission == ToolPermission.ALLOW
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(false)

    private fun requiresConfirmForSpec(spec: SettingsKeys.Spec, globalAllow: Boolean): Boolean =
        spec.level == SettingsKeys.Level.CONFIRM &&
            (!globalAllow || spec.key in SettingsPatch.strictConfirmKeys)

    /**
     * CONFIRM 级的 set / batch / patch / update_provider 需要用户确认；
     * 当全局工具权限为 ALLOW 时，仅保留 strictConfirm 项（网络路由/脚本/存储挂载/子代理工具面）的确认，
     * 其余偏好与结构项配合 undo 可直接写入，无需用户为了改设置而关闭 confirm_high_risk。
     * PROPOSE 级在 invoke 里直接拒写。
     */
    override suspend fun needsConfirmation(args: JsonObject): Boolean {
        val globalAllow = isGlobalAutoAllow()
        return when (args.stringArg("action", "get")) {
            "set" -> {
                val spec = SettingsKeys.spec(args.stringArg("key").trim()) ?: return false
                requiresConfirmForSpec(spec, globalAllow)
            }
            "batch" -> {
                val items = parseBatch(args)
                val specs = items.mapNotNull { SettingsKeys.spec(it.key) }
                // 含未知键或 PROPOSE 键时 invoke 必然整体拒写，不必让用户白点一次「允许」
                items.isNotEmpty() && specs.size == items.size &&
                    specs.none { it.level == SettingsKeys.Level.PROPOSE } &&
                    specs.any { requiresConfirmForSpec(it, globalAllow) }
            }
            "patch" -> {
                val key = args.stringArg("key").trim()
                val spec = SettingsKeys.spec(key)
                spec != null &&
                    spec.kind == SettingsKeys.Kind.JSON &&
                    key !in SettingsPatch.autoPatchKeys &&
                    requiresConfirmForSpec(spec, globalAllow)
            }
            "update_provider" -> {
                val providerId = args.stringArg("provider_id").trim()
                if (providerId.isEmpty()) return false
                val patch = (SettingsPatch.parseProviderNonSecretPatch(args.stringArg("patch"))
                    as? SettingsPatch.Outcome.Ok)?.value ?: return false
                !globalAllow || patch.keys.any { it in SettingsPatch.strictProviderConfirmFields }
            }
            "add_provider" -> {
                val rawId = args.stringArg("provider_id").trim()
                if (rawId.isEmpty() || isPluginProviderId(rawId) || !PROVIDER_ID_REGEX.matches(rawId)) return false
                val patchRaw = args.stringArg("patch").trim()
                val patchFields = if (patchRaw.isNotEmpty()) {
                    (SettingsPatch.parseProviderNonSecretPatch(patchRaw) as? SettingsPatch.Outcome.Ok)?.value
                        ?: return false
                } else {
                    emptyMap()
                }
                !globalAllow || patchFields.keys.any { it in SettingsPatch.strictProviderConfirmFields }
            }
            "delete_provider" -> {
                val providerId = args.stringArg("provider_id").trim()
                if (providerId.isEmpty()) return false
                val s = runCatching { settingsStore.settings.first() }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .getOrNull() ?: return false
                val target = s.providerConfigs.firstOrNull { it.providerId.equals(providerId, ignoreCase = true) }
                    ?: return false
                if (isPluginProviderId(providerId) && target.pluginAvailable) return false
                !s.providerId.equals(providerId, ignoreCase = true)
            }
            "load_profile" -> {
                if (globalAllow) return false
                val name = args.stringArg("name").trim()
                if (name.isEmpty()) return false
                val profile = profileManager().findProfile(name) ?: return false
                profile.values.keys.any { key ->
                    val spec = SettingsKeys.spec(key)
                    spec != null && requiresConfirmForSpec(spec, globalAllow = false)
                }
            }
            else -> false
        }
    }

    /** 确认卡片上的「旧值→新值」；没有 CONFIRM 项时返回 null。 */
    override suspend fun preview(args: JsonObject): String? {
        return when (args.stringArg("action", "get")) {
            "set" -> previewSettingsItems(
                listOf(SettingsBatchItem(args.stringArg("key").trim(), args["value"].asSettingValueString().orEmpty()))
            )
            "batch" -> previewSettingsItems(parseBatch(args))
            "patch" -> previewPatch(args)
            "update_provider" -> previewProviderUpdate(args)
            "add_provider" -> {
                val providerId = args.stringArg("provider_id").trim()
                if (providerId.isEmpty()) return null
                val patchRaw = args.stringArg("patch").trim()
                val patchFields = if (patchRaw.isNotEmpty()) {
                    (SettingsPatch.parseProviderNonSecretPatch(patchRaw) as? SettingsPatch.Outcome.Ok)?.value
                        ?: return null
                } else {
                    emptyMap()
                }
                val baseUrl = patchFields["base_url"].orEmpty().ifEmpty { strings.settingsEmptyValue() }
                strings.settingsProviderAddConfirm(providerId, shrink(baseUrl))
            }
            "delete_provider" -> {
                val providerId = args.stringArg("provider_id").trim()
                if (providerId.isEmpty()) return null
                strings.settingsProviderDeleteConfirm(providerId)
            }
            "load_profile" -> {
                val name = args.stringArg("name").trim()
                if (name.isEmpty()) return null
                val profile = profileManager().findProfile(name) ?: return null
                previewSettingsItems(profile.values.map { (k, v) -> SettingsBatchItem(k, v) })
            }
            else -> null
        }
    }

    private suspend fun previewSettingsItems(items: List<SettingsBatchItem>): String? {
        val confirmItems = items.filter { SettingsKeys.spec(it.key)?.level == SettingsKeys.Level.CONFIRM }
        if (confirmItems.isEmpty()) return null
        val current = maskedValues()
        return buildString {
            append(strings.settingsHeader())
            append("\n")
            confirmItems.forEach { item ->
                val spec = SettingsKeys.spec(item.key) ?: return@forEach
                val old = current[item.key].orEmpty().ifEmpty { strings.settingsEmptyValue() }.let { shrink(it) }
                val new = formatDisplayValue(item.key, item.value).ifEmpty { strings.settingsEmptyValue() }.let { shrink(it) }
                append(strings.settingsLine(item.key, old, new, spec.impact))
                append("\n")
            }
        }.trimEnd()
    }

    private suspend fun previewPatch(args: JsonObject): String? {
        val key = args.stringArg("key").trim()
        val spec = SettingsKeys.spec(key) ?: return null
        if (spec.level != SettingsKeys.Level.CONFIRM || key in SettingsPatch.autoPatchKeys) return null
        val current = maskedValues()
        val old = current[key].orEmpty().ifEmpty { strings.settingsEmptyValue() }.let { shrink(it) }
        val delta = when {
            key in SettingsPatch.objectJsonKeys -> args.stringArg("patch").trim()
            key in SettingsPatch.arrayJsonKeys -> "${args.stringArg("op").trim()} ${args.stringArg("value").trim()}"
            else -> ""
        }.ifEmpty { strings.settingsEmptyValue() }.let { shrink(it) }
        return buildString {
            append(strings.settingsHeader())
            append("\n")
            append(strings.settingsLine(key, old, strings.settingsPatchDelta(delta), spec.impact))
        }
    }

    private suspend fun previewProviderUpdate(args: JsonObject): String? {
        val providerId = args.stringArg("provider_id").trim()
        if (providerId.isEmpty()) return null
        val patch = (SettingsPatch.parseProviderNonSecretPatch(args.stringArg("patch")) as? SettingsPatch.Outcome.Ok)
            ?.value ?: return null
        val target = settingsStore.settings.first().providerConfigs
            .firstOrNull { it.providerId.equals(providerId, ignoreCase = true) }
        return buildString {
            append(strings.settingsHeader())
            append("\n")
            patch.forEach { (field, newVal) ->
                val oldRaw = target?.let { readProviderConfigField(it, field) }.orEmpty()
                val oldVal = formatDisplayValue(field, oldRaw)
                    .ifEmpty { strings.settingsEmptyValue() }.let { shrink(it) }
                val shownNew = formatDisplayValue(field, newVal)
                    .ifEmpty { strings.settingsEmptyValue() }.let { shrink(it) }
                append(strings.settingsLine("$providerId.$field", oldVal, shownNew, strings.settingsProviderUpdateImpact()))
                append("\n")
            }
        }.trimEnd()
    }

    // ---------------------------------------------------------------- 入口

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val action = args.stringArg("action", "get")
        val result = when (action) {
            "keys" -> ToolResult.ok(renderKeys(args))
            "get" -> ToolResult.ok(renderValues(args))
            "set" -> setValue(args)
            "batch" -> setBatch(args)
            "patch" -> patchValue(args)
            "list_providers" -> listProviders()
            "switch_provider" -> switchProvider(args)
            "update_provider" -> updateProvider(args)
            "add_provider" -> addProvider(args)
            "delete_provider" -> deleteProvider(args)
            "reset_read_url_adapter" -> resetReadUrlAdapter()
            "set_read_url_adapter" -> setReadUrlAdapter(args)
            "save_profile" -> saveProfile(args)
            "list_profiles" -> listProfiles()
            "load_profile" -> loadProfile(args)
            "delete_profile" -> deleteProfile(args)
            "diagnose" -> diagnoseSettings()
            "undo" -> undoLast()
            else -> ToolResult.error(
                "未知 action: $action（可用 keys / get / set / batch / patch / list_providers / switch_provider / update_provider / add_provider / delete_provider / reset_read_url_adapter / set_read_url_adapter / save_profile / list_profiles / load_profile / delete_profile / diagnose / undo）"
            )
        }
        if (!result.isError && action in SETTINGS_MUTATING_ACTIONS) {
            try {
                val fresh = settingsStore.settings.first()
                com.mobileagent.agent.currentRunScope()?.updateSettingsFromGlobal(fresh)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                com.mobileagent.util.AppLog.error("settings", "热刷新 RunScope 设置失败: ${e.message}")
            }
        }
        result
    }

    // ---------------------------------------------------------------- keys

    private fun renderKeys(args: JsonObject): String = valueReader().renderKeys(args)

    private suspend fun renderValues(args: JsonObject): String = valueReader().renderValues(args)

    /** 确认卡片单行上限：JSON 类新值不截断会把浮层撑到一屏。 */
    private fun shrink(text: String): String = if (text.length > 160) text.take(160) + "…" else text

    private fun formatDisplayValue(key: String, raw: String): String =
        if (key == "extra_headers") SettingsMasking.headers(raw) else raw

    private fun compact(text: String): String =
        text.ifEmpty { "(空)" }.let { if (it.length > 60) it.take(60) + "…" else it }

    private fun pushUndo(entry: UndoEntry) {
        synchronized(undoLock) {
            ensureUndoLoadedLocked()
            if (undoStack.size >= MAX_UNDO_DEPTH) {
                undoStack.removeFirst()
            }
            undoStack.addLast(entry)
            persistUndoLocked()
        }
    }

    private suspend fun maskedValues(): Map<String, String> = valueReader().maskedValues()

    private suspend fun currentValues(): Map<String, String> = valueReader().currentValues()

    // ---------------------------------------------------------------- set

    private suspend fun setValue(args: JsonObject): ToolResult {
        val key = args.stringArg("key").trim()
        if (key.isEmpty()) return ToolResult.error("set 需要提供 key")
        val spec = SettingsKeys.spec(key)
            ?: return ToolResult.error("未知设置项「$key」（用 action=keys 查看全部键）")
        if (spec.level == SettingsKeys.Level.PROPOSE) {
            return ToolResult.error(proposeHint(spec))
        }
        val raw = args["value"].asSettingValueString()
            ?: return ToolResult.error("set 需要提供 value")
        return applyOne(spec, raw)
    }

    /** PROPOSE 级拒写时的指引：告诉模型「为什么不能改」与「用户该去哪改」，不诱导绕过。 */
    private fun proposeHint(spec: SettingsKeys.Spec): String {
        if (spec.proposeHint.isNotBlank()) {
            return "「${spec.key}」不能由对话写入：${spec.proposeHint}。"
        }
        val reason = if (spec.impact.isNotBlank()) spec.impact else "提权/凭证类设置"
        return "「${spec.key}」属于$reason，对话内不写入，请由用户在「设置」中手动修改" +
            "（设置 → ${spec.group}）。需要的话，我可以把要改的内容和位置整理给用户。"
    }

    private suspend fun applyOne(spec: SettingsKeys.Spec, raw: String, prefix: String = "已修改"): ToolResult {
        return when (val parsed = SettingsKeys.parse(spec, raw)) {
            is SettingsKeys.Result.Err -> {
                val example = SettingsPatch.schemaExampleFor(spec.key)
                val hint = if (example != null) "\n示例格式：$example" else ""
                ToolResult.error("修改 ${spec.key} 失败：${parsed.message}$hint")
            }
            is SettingsKeys.Result.Ok -> {
                // 子代理模型支持 "provider@model"；前缀写错时必须当场报错
                if (spec.key == "sub_agent_model" && parsed.normalized.contains('@')) {
                    val known = knownProviderIds(settingsStore.settings.first())
                    if (parseModelRef(parsed.normalized, known) == null) {
                        return ToolResult.error(
                            "sub_agent_model 的供应商前缀无法识别：${parsed.normalized}" +
                                "（格式 provider@model，provider 用供应商 id，如 kimi@kimi-k2）"
                        )
                    }
                }
                val oldVal = currentValues()[spec.key].orEmpty()
                try {
                    applyValue(spec.key, parsed.normalized)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return ToolResult.error("写入 ${spec.key} 失败：${e.message ?: "未知错误"}")
                }
                pushUndo(UndoEntry.Settings(listOf(spec.key to oldVal), spec.key))
                ToolResult.ok(
                    "$prefix ${spec.key}：${compact(formatDisplayValue(spec.key, oldVal))} → ${compact(formatDisplayValue(spec.key, parsed.normalized))}"
                )
            }
        }
    }

    // ---------------------------------------------------------------- patch

    private suspend fun patchValue(args: JsonObject): ToolResult {
        val key = args.stringArg("key").trim()
        if (key.isEmpty()) return ToolResult.error("patch 需要提供 key")
        val spec = SettingsKeys.spec(key)
            ?: return ToolResult.error("未知设置项「$key」（用 action=keys 查看全部键）")
        if (spec.level == SettingsKeys.Level.PROPOSE) {
            return ToolResult.error(proposeHint(spec))
        }
        if (spec.kind != SettingsKeys.Kind.JSON) {
            return ToolResult.error("「$key」不是 JSON 类型，请改用 action=set")
        }
        val currentRaw = currentValues()[key].orEmpty()
        val outcome = when {
            key in SettingsPatch.objectJsonKeys -> {
                val patchRaw = args.stringArg("patch")
                SettingsPatch.applyJsonObjectPatch(currentRaw, patchRaw)
            }
            key in SettingsPatch.arrayJsonKeys -> {
                val op = args.stringArg("op")
                val valueRaw = args["value"].asSettingValueString().orEmpty()
                SettingsPatch.applyJsonArrayPatch(currentRaw, op, valueRaw)
            }
            else -> SettingsPatch.Outcome.Err("「$key」暂不支持增量 patch，请用 action=set")
        }
        return when (outcome) {
            is SettingsPatch.Outcome.Err -> {
                val example = SettingsPatch.schemaExampleFor(key)
                val hint = if (example != null) "\n示例格式：$example" else ""
                ToolResult.error("增量修改 $key 失败：${outcome.message}$hint")
            }
            is SettingsPatch.Outcome.Ok -> applyOne(spec, outcome.value, prefix = "已增量更新")
        }
    }

    // ---------------------------------------------------------------- batch

    private fun parseBatch(args: JsonObject): List<SettingsBatchItem> = parseSettingsBatch(args)

    private suspend fun setBatch(args: JsonObject): ToolResult = batchExecutor().setBatch(args)

    // ---------------------------------------------------------------- providers（非密钥安全操作）

    private suspend fun listProviders(): ToolResult {
        val s = settingsStore.settings.first()
        if (s.providerConfigs.isEmpty()) {
            return ToolResult.ok("当前尚无已保存的供应商配置（当前 provider_id=${s.providerId.ifEmpty { "(空)" }}）")
        }
        val lines = s.providerConfigs.map { cfg ->
            val current = if (cfg.providerId == s.providerId) "（当前）" else ""
            val state = if (cfg.enabled) "启用" else "禁用"
            val name = cfg.displayName.ifBlank { cfg.providerId }
            val parts = buildList {
                add("model=${cfg.model.ifBlank { "(空)" }}")
                add("baseUrl=${cfg.baseUrl.ifBlank { "(空)" }}")
                if (cfg.apiPath.isNotBlank()) add("apiPath=${cfg.apiPath}")
                if (cfg.videoBaseUrl.isNotBlank()) add("videoBaseUrl=${cfg.videoBaseUrl}")
                if (cfg.videoApiPath.isNotBlank()) add("videoApiPath=${cfg.videoApiPath}")
                if (cfg.videoResultPath.isNotBlank()) add("videoResultPath=${cfg.videoResultPath}")
                add("key=${if (cfg.apiKey.isNotBlank()) "已配置" else "未配置"}")
            }
            "[${cfg.providerId}] $name$current [$state] | ${parts.joinToString(" | ")}"
        }
        return ToolResult.ok(lines.joinToString("\n"))
    }

    private suspend fun switchProvider(args: JsonObject): ToolResult {
        val targetId = args.stringArg("provider_id").trim()
        if (targetId.isEmpty()) return ToolResult.error("switch_provider 需要提供 provider_id（可用 list_providers 查看）")
        val s = settingsStore.settings.first()
        val target = s.providerConfigs.firstOrNull { it.providerId.equals(targetId, ignoreCase = true) }
            ?: return ToolResult.error(
                "未找到供应商「$targetId」（可用：${s.providerConfigs.joinToString("、") { it.providerId }}）"
            )
        if (isPluginProviderId(target.providerId) && !target.pluginAvailable) {
            return ToolResult.error("插件供应商「${target.providerId}」对应的插件未安装或不可用，无法切换")
        }
        val previousId = s.providerId
        if (previousId == target.providerId) {
            return ToolResult.ok("当前已是供应商「${target.providerId}」（模型：${target.model.ifBlank { s.model }}）")
        }
        val slot = ProviderSlot(
            providerId = target.providerId,
            apiKey = target.apiKey,
            baseUrl = target.baseUrl,
            apiPath = target.apiPath,
            extraHeaders = target.extraHeaders,
            model = target.model
        )
        settingsStore.switchProviderSlot(slot)
        if (previousId.isNotBlank()) {
            pushUndo(UndoEntry.ProviderSwitch(previousProviderId = previousId, toProviderId = target.providerId))
        }
        return ToolResult.ok(
            "已切换当前供应商：${previousId.ifEmpty { "(空)" }} → ${target.providerId}" +
                "（模型：${target.model.ifBlank { "(空)" }}）"
        )
    }

    private suspend fun updateProvider(args: JsonObject): ToolResult {
        val targetId = args.stringArg("provider_id").trim()
        if (targetId.isEmpty()) return ToolResult.error("update_provider 需要提供 provider_id")
        if (com.mobileagent.model.isPluginProviderId(targetId)) {
            return ToolResult.error("插件供应商由对应插件托管，不能通过 update_provider 直接修改")
        }
        val patch = when (val parsed = SettingsPatch.parseProviderNonSecretPatch(args.stringArg("patch"))) {
            is SettingsPatch.Outcome.Err -> return ToolResult.error(parsed.message)
            is SettingsPatch.Outcome.Ok -> parsed.value
        }

        val currentSettings = settingsStore.settings.first()
        var matchedId: String? = null
        val previousFields = LinkedHashMap<String, String>()

        settingsStore.updateStoredProviderConfigs { list ->
            list.map { stored ->
                if (stored.providerId.equals(targetId, ignoreCase = true)) {
                    matchedId = stored.providerId
                    patch.keys.forEach { field ->
                        val undoKey = if (field == "add_models" || field == "remove_models") "models" else field
                        previousFields.putIfAbsent(undoKey, SettingsPatch.readProviderField(stored, undoKey))
                    }
                    SettingsPatch.applyNonSecretProviderPatch(stored, patch)
                } else {
                    stored
                }
            }
        }

        val resolvedId = matchedId ?: return ToolResult.error(
            "未找到供应商「$targetId」（可用：${currentSettings.providerConfigs.joinToString("、") { it.providerId }}）"
        )

        val isActive = currentSettings.providerId.equals(resolvedId, ignoreCase = true)
        if (isActive) {
            syncActiveProviderFields(patch)
        }
        pushUndo(UndoEntry.ProviderUpdate(resolvedId, previousFields, syncActiveSlot = isActive))

        val details = patch.entries.joinToString("\n") { (k, v) ->
            val prevKey = if (k == "add_models" || k == "remove_models") "models" else k
            "• $resolvedId.$k：${compact(formatDisplayValue(prevKey, previousFields[prevKey].orEmpty()))} → ${compact(formatDisplayValue(k, v))}"
        }
        return ToolResult.ok("已更新供应商「$resolvedId」非密钥配置：\n$details")
    }

    private suspend fun addProvider(args: JsonObject): ToolResult {
        val rawId = args.stringArg("provider_id").trim()
        if (rawId.isEmpty()) return ToolResult.error("add_provider 需要提供 provider_id")
        if (isPluginProviderId(rawId)) {
            return ToolResult.error("禁止通过对话新建插件供应商 ID（$rawId）")
        }
        if (!PROVIDER_ID_REGEX.matches(rawId)) {
            return ToolResult.error("provider_id 格式非法：仅允许 2-48 位字母、数字、点、下划线或连字符")
        }
        val patchRaw = args.stringArg("patch").trim()
        val patchFields = if (patchRaw.isNotEmpty()) {
            when (val parsed = SettingsPatch.parseProviderNonSecretPatch(patchRaw)) {
                is SettingsPatch.Outcome.Err -> return ToolResult.error(parsed.message)
                is SettingsPatch.Outcome.Ok -> parsed.value
            }
        } else {
            emptyMap()
        }
        val existing = settingsStore.settings.first().providerConfigs
        if (existing.any { it.providerId.equals(rawId, ignoreCase = true) }) {
            return ToolResult.error("已存在供应商「$rawId」，如需修改请用 action=update_provider")
        }
        val initial = StoredProviderConfig(
            providerId = rawId,
            displayName = patchFields["display_name"].orEmpty().ifBlank { rawId },
            baseUrl = patchFields["base_url"].orEmpty(),
            model = patchFields["model"].orEmpty(),
            apiPath = patchFields["api_path"].orEmpty(),
            enabled = patchFields["enabled"]?.toBoolean() ?: true
        )
        val created = if (patchFields.isNotEmpty()) SettingsPatch.applyNonSecretProviderPatch(initial, patchFields) else initial
        settingsStore.updateStoredProviderConfigs { list -> list + created }
        pushUndo(UndoEntry.ProviderAdd(rawId))
        return ToolResult.ok(
            "已新增自定义供应商「$rawId」（displayName=${created.displayName}，baseUrl=${created.baseUrl.ifBlank { "(空)" }}，model=${created.model.ifBlank { "(空)" }}）。如需 API Key，请前往「设置 → 模型供应商」手动填写。"
        )
    }

    private suspend fun deleteProvider(args: JsonObject): ToolResult {
        val targetId = args.stringArg("provider_id").trim()
        if (targetId.isEmpty()) return ToolResult.error("delete_provider 需要提供 provider_id")
        val s = settingsStore.settings.first()
        val existing = s.providerConfigs.firstOrNull { it.providerId.equals(targetId, ignoreCase = true) }
        if (isPluginProviderId(targetId) && existing?.pluginAvailable == true) {
            return ToolResult.error("插件供应商当前由已启用插件管理，请先使用 plugin 工具卸载或停用对应插件")
        }
        if (s.providerId.equals(targetId, ignoreCase = true)) {
            return ToolResult.error("不能删除当前正在使用的供应商「${s.providerId}」，请先用 switch_provider 切换到其他供应商")
        }
        val removedIds = mutableListOf<String>()
        settingsStore.updateStoredProviderConfigs { list ->
            val next = list.filterNot { entry ->
                val match = entry.providerId.equals(targetId, ignoreCase = true)
                if (match) removedIds += entry.providerId
                match
            }
            next
        }
        return if (removedIds.isNotEmpty()) {
            removedIds.distinct().forEach { settingsStore.removeProviderKeyPool(it) }
            ToolResult.ok("已删除供应商「$targetId」（该删除操作不可通过 undo 撤回）")
        } else {
            ToolResult.error("未找到供应商「$targetId」")
        }
    }

    /** 仅允许把首选网页读取器安全重置为自动（""），不允许对话静默切换到某个插件。 */
    private suspend fun resetReadUrlAdapter(): ToolResult {
        val current = settingsStore.settings.first().preferredReadUrlAdapter
        if (current.isBlank()) {
            return ToolResult.ok("preferred_read_url_adapter 当前已为自动（默认）")
        }
        settingsStore.setPreferredReadUrlAdapter("")
        pushUndo(UndoEntry.ReadUrlAdapter(previousAdapter = current))
        return ToolResult.ok("已重置 preferred_read_url_adapter：$current → (自动)")
    }

    /** 仅允许在已启用且已信任的网页读取器白名单内切换，或传空串重置为自动。 */
    private suspend fun setReadUrlAdapter(args: JsonObject): ToolResult {
        val target = (args["value"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (target.isEmpty()) return resetReadUrlAdapter()
        val available = readUrlAdaptersProvider?.invoke()
            ?: return ToolResult.error("当前运行环境未提供可用网页读取器白名单，无法切换；如需重置请用 reset_read_url_adapter")
        val matched = available.firstOrNull { it.equals(target, ignoreCase = true) }
            ?: return ToolResult.error(
                "网页读取器「$target」不在当前已启用且受信任的适配器列表中（可用：${available.joinToString("、").ifEmpty { "无" }}）"
            )
        val current = settingsStore.settings.first().preferredReadUrlAdapter
        settingsStore.setPreferredReadUrlAdapter(matched)
        if (current != matched) {
            pushUndo(UndoEntry.ReadUrlAdapter(previousAdapter = current))
        }
        return ToolResult.ok("已切换 preferred_read_url_adapter：${current.ifBlank { "(自动)" }} → $matched")
    }

    private suspend fun saveProfile(args: JsonObject): ToolResult = profileManager().saveProfile(args)

    private fun listProfiles(): ToolResult = profileManager().listProfiles()

    private suspend fun loadProfile(args: JsonObject): ToolResult = profileManager().loadProfile(args)

    private fun deleteProfile(args: JsonObject): ToolResult = profileManager().deleteProfile(args)

    private suspend fun diagnoseSettings(): ToolResult =
        runSettingsDiagnostics(settingsStore, readUrlAdaptersProvider, extensionHealthProvider)

    private suspend fun syncActiveProviderFields(fields: Map<String, String>) {
        fields["base_url"]?.let { settingsStore.setBaseUrl(it) }
        fields["api_path"]?.let { settingsStore.setApiPath(it) }
        fields["extra_headers"]?.let { settingsStore.setExtraHeaders(it) }
        fields["model"]?.let { if (it.isNotBlank()) settingsStore.setModel(it) }
    }

    private fun readProviderConfigField(cfg: ProviderConfig, field: String): String =
        valueReader().readProviderConfigField(cfg, field)

    // ---------------------------------------------------------------- undo

    private suspend fun undoLast(): ToolResult {
        val entry = synchronized(undoLock) {
            ensureUndoLoadedLocked()
            if (undoStack.isEmpty()) null else {
                val popped = undoStack.removeLast()
                persistUndoLocked()
                popped
            }
        } ?: return ToolResult.error("当前没有可撤回的对话设置修改记录")

        return when (entry) {
            is UndoEntry.Settings -> {
                val failed = mutableListOf<String>()
                entry.previousValues.asReversed().forEach { (key, oldVal) ->
                    try {
                        applyValue(key, oldVal)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed += key
                    }
                }
                if (failed.isEmpty()) {
                    ToolResult.ok("已撤回设置修改：${entry.summary}")
                } else {
                    ToolResult.error("部分撤回失败（${failed.joinToString("、")}），请到设置页核对")
                }
            }
            is UndoEntry.ProviderSwitch -> {
                val s = settingsStore.settings.first()
                val prev = s.providerConfigs.firstOrNull { it.providerId == entry.previousProviderId }
                    ?: return ToolResult.error("无法撤回切换：原供应商「${entry.previousProviderId}」已不存在")
                if (isPluginProviderId(prev.providerId) && !prev.pluginAvailable) {
                    return ToolResult.error("无法撤回切换：原插件供应商「${prev.providerId}」对应的插件当前不可用")
                }
                settingsStore.switchProviderSlot(
                    ProviderSlot(
                        providerId = prev.providerId,
                        apiKey = prev.apiKey,
                        baseUrl = prev.baseUrl,
                        apiPath = prev.apiPath,
                        extraHeaders = prev.extraHeaders,
                        model = prev.model
                    )
                )
                ToolResult.ok("已撤回供应商切换：${entry.toProviderId} → ${prev.providerId}")
            }
            is UndoEntry.ProviderUpdate -> {
                settingsStore.updateStoredProviderConfigs { list ->
                    list.map { stored ->
                        if (stored.providerId == entry.providerId) {
                            SettingsPatch.applyNonSecretProviderPatch(stored, entry.previousFields)
                        } else {
                            stored
                        }
                    }
                }
                val currentActiveId = settingsStore.settings.first().providerId
                if (currentActiveId.equals(entry.providerId, ignoreCase = true)) {
                    syncActiveProviderFields(entry.previousFields)
                }
                ToolResult.ok("已撤回供应商「${entry.providerId}」的非密钥配置修改（${entry.previousFields.keys.joinToString("、")}）")
            }
            is UndoEntry.ProviderAdd -> {
                val s = settingsStore.settings.first()
                if (s.providerId.equals(entry.providerId, ignoreCase = true)) {
                    // 校验失败时把已弹出的记录压回栈顶，避免永久丢失该撤回项。
                    synchronized(undoLock) {
                        undoStack.addLast(entry)
                        persistUndoLocked()
                    }
                    return ToolResult.error("无法撤回新增供应商「${entry.providerId}」：当前正在使用中，请先切换供应商")
                }
                val removedIds = mutableListOf<String>()
                settingsStore.updateStoredProviderConfigs { list ->
                    list.filterNot { item ->
                        val match = item.providerId.equals(entry.providerId, ignoreCase = true)
                        if (match) removedIds += item.providerId
                        match
                    }
                }
                removedIds.distinct().forEach { settingsStore.removeProviderKeyPool(it) }
                ToolResult.ok("已撤回新增供应商「${entry.providerId}」")
            }
            is UndoEntry.ReadUrlAdapter -> {
                settingsStore.setPreferredReadUrlAdapter(entry.previousAdapter)
                ToolResult.ok("已撤回 preferred_read_url_adapter 修改，恢复为：${entry.previousAdapter.ifBlank { "(自动)" }}")
            }
            is UndoEntry.RedactedPlaceholder -> {
                ToolResult.error("无法跨重启撤回「${entry.summary}」：该记录含敏感请求头，按安全策略未持久化，请到设置页手动核对")
            }
        }
    }

    // ---------------------------------------------------------------- 写入分发

    /** 从 [SettingsWriters] 查表执行；同步 SharedPreferences 键经 [localBridge] 写入。 */
    private suspend fun applyValue(key: String, normalized: String) {
        when (key) {
            "app_language" -> {
                val bridge = localBridge ?: error("当前运行环境未接入应用语言存储")
                bridge.writeLanguage(normalized)
                return
            }
            "container_compat_mode" -> {
                val bridge = localBridge ?: error("当前运行环境未接入 Linux 容器兼容模式存储")
                bridge.writeContainerCompat(normalized.toBoolean())
                return
            }
        }
        val writer = SettingsWriters.all[key]
            ?: error("设置键「$key」未实现写入（注册表与写入器不同步）")
        writer(settingsStore, normalized)
    }

    companion object {
        private const val MAX_UNDO_DEPTH = 10
        private val ENCODE_JSON = Json { encodeDefaults = true }
        private val STATE_JSON = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        private val PROVIDER_ID_REGEX = Regex("^[a-zA-Z0-9._-]{2,48}$")

private val SETTINGS_MUTATING_ACTIONS = setOf(
    "set", "batch", "patch",
    "switch_provider", "update_provider", "add_provider", "delete_provider",
    "load_profile", "undo"
)
    }
}

