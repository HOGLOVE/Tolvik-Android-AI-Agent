package com.mobileagent.model

/**
 * 模型引用：供应商 + 模型名。
 *
 * 背景（1.21.49）：供应商槽位（apiKey / baseUrl / apiPath / extraHeaders）在设置里只有一份，
 * 切供应商是整槽切换（见 [ProviderSlot]）。子代理原来只存一个模型名，于是主对话用 A 供应商时
 * 给子代理选 B 供应商的模型，请求会打到 A 的端点 → 400。模型引用把两者绑在一起解决它。
 *
 * 存盘格式：`providerId@model`。用 `@` 而不是 `/`：OpenRouter 等中转的模型名本身带斜杠
 * （`anthropic/claude-3-5-sonnet`），用斜杠做分隔符必然误切。
 */
data class ModelRef(val providerId: String, val model: String)

private const val SEP = '@'

/**
 * 解析存盘的模型引用串。
 *
 * - `"kimi@kimi-k2"` → [ModelRef]（kimi 必须是已知供应商）
 * - `"gpt-4o-mini"`（旧值，无 `@`）→ null：**跟随当前供应商**，与历史行为完全一致
 * - 前缀不认识 / `@` 在首尾 → null（宁可当纯模型名，也不把模型名切坏）
 */
fun parseModelRef(raw: String, known: Set<String>): ModelRef? {
    val s = raw.trim()
    if (s.isEmpty()) return null
    val i = s.indexOf(SEP)
    if (i <= 0 || i == s.lastIndex) return null
    val pid = s.substring(0, i).trim()
    if (pid !in known) return null
    val model = s.substring(i + 1).trim()
    return if (model.isEmpty()) null else ModelRef(pid, model)
}

/** 反向编码；两者任一为空时退化为纯模型名（不写半个引用）。 */
fun formatModelRef(providerId: String, model: String): String {
    val p = providerId.trim()
    val m = model.trim()
    return if (p.isEmpty() || m.isEmpty()) m else "$p$SEP$m"
}

/** 已知供应商 id：内置预设 + 用户配置过的条目 + 当前槽位。 */
fun knownProviderIds(settings: AppSettings): Set<String> =
    ProviderPreset.ALL.map { it.id }.toSet() +
        settings.providerConfigs.map { it.providerId } +
        settings.providerId

/** 子代理模型的引用解析（空串/旧格式 → null = 跟随当前供应商）。 */
fun resolveSubAgentRef(settings: AppSettings): ModelRef? =
    parseModelRef(settings.subAgentModel, knownProviderIds(settings))

/**
 * 把模型引用落到设置槽位：providerId / apiKey / baseUrl / apiPath / extraHeaders / model 一起换。
 *
 * ref 为 null 时原样返回——旧配置（纯模型名）不会因为这次改动改变行为。
 */
fun AppSettings.withModelRef(ref: ModelRef?): AppSettings {
    if (ref == null) return this
    // 当前供应商已经在 AppSettings 的活动槽位里：保留它的实时 Key / URL / headers，
    // 避免刚编辑但尚未镜像回 providerConfigs 的字段被旧条目覆盖。
    if (ref.providerId == providerId) return copy(model = ref.model)
    val slot = resolveProviderSlot(providerConfigs, ref.providerId)
    return copy(
        providerId = slot.providerId,
        apiKey = slot.apiKey,
        baseUrl = slot.baseUrl,
        apiPath = slot.apiPath,
        extraHeaders = slot.extraHeaders,
        model = ref.model.ifBlank { slot.model }
    )
}

/**
 * 为某个模型角色解析实际请求设置。
 * 新配置格式为 `providerId@model`，因此跨供应商角色会切换完整连接槽；
 * 旧配置仍是纯模型名，继续沿用当前供应商；空值表示该角色回退到对话模型。
 * 无效/已删除供应商引用不会作为模型名发给 API，而是安全回退到当前对话模型。
 */
fun AppSettings.withRoleModel(raw: String): AppSettings {
    val value = raw.trim()
    if (value.isEmpty()) return this
    val ref = parseModelRef(value, knownProviderIds(this))
    if (ref != null) return withModelRef(ref)
    return if ('@' in value) this else copy(model = value)
}

/** 模型引用不可用的原因（供 UI 给可读提示，文案由界面层映射到字符串资源）。 */
enum class ModelRefProblem {
    /** 供应商既不在预设里、也没有配置条目。 */
    PROVIDER_MISSING,

    /** 该供应商要求 API Key 但没填。 */
    API_KEY_MISSING
}

/**
 * 该引用是否可用。
 *
 * 不区分「当前槽位」：当前槽位就是目标供应商且已有 Key 时同样返回 null（见下）。
 */
fun AppSettings.modelRefProblem(ref: ModelRef?): ModelRefProblem? {
    if (ref == null) return null
    val preset = ProviderPreset.ALL.firstOrNull { it.id == ref.providerId }
    val cfg = providerConfigs.firstOrNull { it.providerId == ref.providerId }
    if (preset == null && cfg == null) return ModelRefProblem.PROVIDER_MISSING
    val needsKey = preset?.requiresApiKey ?: true
    if (!needsKey) return null
    val key = cfg?.apiKey?.takeIf { it.isNotBlank() }
        ?: apiKey.takeIf { providerId == ref.providerId && it.isNotBlank() }
    return if (key.isNullOrBlank()) ModelRefProblem.API_KEY_MISSING else null
}

/** 展示用：`kimi@kimi-k2` → `Kimi（月之暗面） · kimi-k2`；旧值（纯模型名）原样返回。 */
fun displayModelRef(raw: String, settings: AppSettings): String {
    val ref = parseModelRef(raw, knownProviderIds(settings)) ?: return raw
    val name = settings.providerConfigs.firstOrNull { it.providerId == ref.providerId }
        ?.displayName?.takeIf { it.isNotBlank() }
        ?: ProviderPreset.ALL.firstOrNull { it.id == ref.providerId }?.displayName
        ?: ref.providerId
    return "$name · ${ref.model}"
}

/**
 * 任务角色（1.23.85）：可以单独指定模型的四类后台任务。
 *
 * 为什么按「任务」而不是按「界面上的模型槽位」分组：同一个槽位会被不同任务共用
 * （记忆整理与标题生成都走 quickModel，摘要与计划都走 compressModel），
 * 而用户真正想调的往往是某一类任务——例如只想让标题生成用最便宜的模型、
 * 别的不动。角色键就是落盘键（[AppSettings.taskModelOverrides] 的键），
 * 所以改常量值等于改存盘格式，不要随手改名。
 *
 * [ALL] 供设置页遍历与校验用；顺序即界面展示顺序。
 */
object ModelTask {
    /** 会话标题/摘要标题一类的轻量生成任务。 */
    const val TITLE = "title"

    /** 记忆整理、记忆抽取一类任务。 */
    const val MEMORY = "memory"

    /** 上下文压缩摘要任务。 */
    const val SUMMARY = "summary"

    /** 任务规划（拆步骤）任务。 */
    const val PLAN = "plan"

    /** 全部已知任务角色（顺序即展示顺序）。 */
    val ALL: List<String> = listOf(TITLE, MEMORY, SUMMARY, PLAN)
}

/**
 * 某个任务角色实际该用的模型引用串。
 *
 * 解析顺序（前者优先）：
 * 1. [AppSettings.taskModelOverrides] 里该任务的值（trim 后非空才生效）；
 * 2. 该任务的默认槽位：title/memory → [AppSettings.quickModel]，
 *    summary/plan → [AppSettings.compressModel]；
 * 3. 未知任务 → 空串。
 *
 * 返回空串表示「沿用当前对话模型」——这是合法表达，不是缺失：
 * [withRoleModel] 对空串直接 `return this`，所以不配任何覆盖时行为与改本函数前一致。
 * 值里带 `@` 但供应商不认识时同样由 [withRoleModel] 安全回退到对话模型，
 * 因此这里不做存在性校验，只做「有值就用」。
 */
fun AppSettings.roleModelFor(task: String): String {
    // 变量名不用 `override`（它是修饰符软关键字），免得读者和编译器都多看一眼。
    val overrideRaw = taskModelOverrides[task]?.trim()
    if (overrideRaw != null && overrideRaw.isNotEmpty()) return overrideRaw
    return when (task) {
        ModelTask.MEMORY, ModelTask.TITLE -> quickModel
        ModelTask.SUMMARY, ModelTask.PLAN -> compressModel
        else -> ""
    }
}
