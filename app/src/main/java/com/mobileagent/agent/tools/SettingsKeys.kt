package com.mobileagent.agent.tools

import com.mobileagent.model.AppLanguage
import com.mobileagent.model.PerfMode
import com.mobileagent.model.SttEngine
import com.mobileagent.model.ThemeMode
import com.mobileagent.model.ThemePalette
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ToolTransportPreference
import com.mobileagent.model.Verbosity
import kotlinx.serialization.json.Json

/**
 * settings 工具的设置注册表（单一事实源，1.23.40 起）。
 *
 * 这里同时定义「有哪些键、什么类型、合法范围、写入等级」，工具侧只做分发，
 * 不再另写一份白名单——此前白名单与 setter 两处维护，新增设置项必然漂移。
 *
 * 写入等级（对话改设置的三层闸）：
 * - [Level.AUTO]    偏好类，直接写，立即生效。
 * - [Level.CONFIRM] 结构类/网络指向类，先弹确认卡片（旧值→新值），用户放行后才写。
 * - [Level.PROPOSE] 提权类/凭证类，工具侧一律拒写，只回「去设置页改」的指引。
 *                   这不是技术限制，是安全边界：模型可自主改就等于把提权与外泄的钥匙
 *                   交给一个可能被提示注入的模型。密钥另标 [Spec.secret]，任何读取都脱敏。
 */
object SettingsKeys {

    enum class Kind(val label: String) {
        STRING("string"),
        BOOL("bool"),
        INT("int"),
        LONG("long"),
        DOUBLE("double"),
        ENUM("enum"),

        /** 复杂结构：值用 JSON 文本传入，写入前做一次 JSON 语法校验。 */
        JSON("json")
    }

    /** 对话写入的三层闸。 */
    enum class Level(val label: String) {
        AUTO("auto"),
        CONFIRM("confirm"),
        PROPOSE("propose")
    }

    /** 一个设置项。 */
    data class Spec(
        val key: String,
        val kind: Kind,
        val description: String,
        val choices: List<String> = emptyList(),
        /** INT 的合法范围；null=不限制。 */
        val intRange: IntRange? = null,
        /** LONG 的下限；默认 0（不接受负数）。`active_persona_id` 用 -1 表示默认助手，故单独放宽。 */
        val longMin: Long = 0L,
        /** DOUBLE 的合法范围；null=不限制。 */
        val doubleRange: ClosedFloatingPointRange<Double>? = null,
        /** 超范围时钳制到边界（外观类滑块）；false=直接报错。 */
        val clamp: Boolean = false,
        val level: Level = Level.AUTO,
        /** 分组，仅用于 keys 输出与设置页对照。 */
        val group: String = "通用",
        /** 凭证类：读取时脱敏，永不回显明文。 */
        val secret: Boolean = false,
        /** STRING 类是否拒绝空白值（如 model 清空会让所有请求失败）。 */
        val nonEmpty: Boolean = false,
        /** CONFIRM 级的影响说明，展示在确认卡片上。 */
        val impact: String = "",
        /** JSON 类是否允许空串（如开关表清空 = 全部回默认语义）；false = 空串按非法 JSON 报错。 */
        val jsonAllowBlank: Boolean = false,
        /** PROPOSE 级的专用指引；为空则用通用的「去设置页」文案。 */
        val proposeHint: String = ""
    ) {
        /** keys 输出里的类型展示，如 `int 1..50`、`enum OFF|LOW|MEDIUM|HIGH`。 */
        val typeLabel: String
            get() = when (kind) {
                Kind.STRING, Kind.BOOL -> kind.label
                Kind.INT -> intRange?.let { "int ${it.first}..${it.last}" } ?: kind.label
                Kind.LONG -> kind.label
                Kind.DOUBLE -> doubleRange?.let { "double ${it.start}..${it.endInclusive}" } ?: kind.label
                Kind.ENUM -> "enum ${choices.joinToString("|")}"
                Kind.JSON -> "json"
            }

        val writable: Boolean get() = level != Level.PROPOSE
    }

    /** 解析结果：Ok.normalized 可直接写入设置并展示；Err.message 面向模型说明原因。 */
    sealed class Result {
        data class Ok(val normalized: String) : Result()
        data class Err(val message: String) : Result()
    }

    /** 全量注册表：覆盖 SettingsStore 的全部 setter（按工具开关走 enabled_tools）。 */
    val writable: List<Spec> = listOf(
        // ---------------------------------------------------------------- 模型与生成
        Spec("model", Kind.STRING, "当前对话模型", nonEmpty = true, group = "模型与生成"),
        Spec("temperature", Kind.DOUBLE, "采样温度", doubleRange = 0.0..2.0, group = "模型与生成"),
        Spec("max_tool_rounds", Kind.INT, "单次回复最大工具轮次（0=不限制）", intRange = 0..50, group = "模型与生成"),
        Spec("thinking_level", Kind.ENUM, "思考强度", choices = ThinkingLevel.entries.map { it.name }, group = "模型与生成"),
        Spec("verbosity", Kind.ENUM, "回复篇幅", choices = Verbosity.entries.map { it.name }, group = "模型与生成"),
        Spec("stream_enabled", Kind.BOOL, "流式输出", group = "模型与生成"),
        Spec("auto_compress", Kind.BOOL, "上下文过长时自动压缩", group = "模型与生成"),
        Spec("context_window_tokens", Kind.INT,
            "模型上下文窗口 token 数（0=未指定，压缩阈值按 40000 字符计）",
            intRange = 0..2_000_000, group = "模型与生成"),
        Spec("fallback_model", Kind.STRING, "备用模型（空=不降级）", group = "模型与生成"),
        Spec("image_model", Kind.STRING, "图像生成模型（空=禁用生成）", group = "模型与生成"),
        Spec("video_model", Kind.STRING, "视频生成模型（空=禁用生成）", group = "模型与生成"),

        // ---------------------------------------------------------------- 分工模型
        Spec("quick_model", Kind.STRING, "快捷功能模型（空=跟随对话模型）", group = "分工模型"),
        Spec("translate_model", Kind.STRING, "翻译模型（空=跟随对话模型）", group = "分工模型"),
        Spec("ocr_model", Kind.STRING, "文字识别模型（空=跟随对话模型）", group = "分工模型"),
        Spec("compress_model", Kind.STRING, "上下文压缩模型（空=跟随对话模型）", group = "分工模型"),
        Spec("sub_agent_model", Kind.STRING, "子代理模型（空=跟随对话模型）", group = "分工模型"),
        Spec("stt_model", Kind.STRING, "语音转写模型", group = "分工模型"),
        Spec("embedding_model", Kind.STRING, "记忆向量模型（空=不启用向量检索）", group = "分工模型"),
        Spec("task_model_overrides", Kind.JSON,
            "任务级模型覆盖（JSON 对象，key 取值 title/memory/summary/plan；空=跟随分工模型）",
            group = "分工模型", jsonAllowBlank = true),

        // ---------------------------------------------------------------- 记忆
        Spec("auto_memory", Kind.BOOL, "对话后自动总结长期记忆", group = "记忆"),
        Spec("memory_top_k", Kind.INT, "每轮注入的记忆条数上限", intRange = 1..50, group = "记忆"),
        Spec("memory_per_category_quota", Kind.INT, "每类记忆的注入配额", intRange = 1..20, group = "记忆"),
        // 注入字符预算（1.23.99）：范围与 MemoryRecallConfig.BUDGET_RANGE 同源。
        // 此前这个值只有常量、没有写入通道，模型无法调整；现在补上。
        Spec("memory_budget_chars", Kind.INT, "每轮注入记忆的字符预算", intRange = 200..8000, group = "记忆"),
        Spec("memory_category_order", Kind.JSON, "记忆分类排序（JSON 字符串数组）", group = "记忆"),
        Spec("memory_triggers", Kind.JSON, "记忆触发词表（JSON 对象）", level = Level.CONFIRM,
            group = "记忆", impact = "改错会导致记忆不再自动写入或误触发"),
        Spec("recall_presets", Kind.JSON, "历史召回预设（JSON 数组）", level = Level.CONFIRM, group = "记忆",
            impact = "整体替换召回模板，改错会影响历史检索质量"),
        Spec("active_recall_preset", Kind.STRING, "当前激活的历史召回预设（传预设 id 或名称；空串=取消激活）",
            group = "记忆"),

        // ---------------------------------------------------------------- 子代理
        Spec("sub_agent_enabled", Kind.BOOL, "启用子代理（AI 可派子代理完成子任务）", level = Level.CONFIRM,
            group = "子代理", impact = "开启后 AI 可派发子代理并发执行子任务，可能增加 token 消耗"),
        Spec("sub_agent_concurrency", Kind.INT, "子代理并发上限（0=不限）", intRange = 0..16, group = "子代理"),
        Spec("sub_agent_max_rounds", Kind.INT, "子代理单成员最大轮次（0=不限制）", intRange = 0..50, group = "子代理"),
        Spec("sub_agent_team_budget", Kind.INT, "团队累计 token 预算", intRange = 0..1_000_000, level = Level.CONFIRM,
            group = "子代理", impact = "预算过低会让成员直接「预算未执行」"),
        Spec("sub_agent_tools", Kind.JSON, "子代理可用工具集（JSON 字符串数组）", level = Level.CONFIRM,
            group = "子代理", impact = "扩大工具集等于给子代理更多权限"),
        Spec("sub_agent_roles", Kind.JSON, "子代理角色定义（JSON 数组）", level = Level.CONFIRM,
            group = "子代理", impact = "角色提示词与模型设定会改变成员行为"),

        // ---------------------------------------------------------------- 旁路能力（P2 第 1 步）
        // 四项旁路能力跑在主对话之外（自动标题 / 记忆抽取 / 上下文压缩 / 任务规划）。
        // 两个键都以 JSON 对象文本读写，key 取值固定为 title/memory/summary/plan（见 SidecarKind.key）：
        // - sidecar_enabled：缺 key 视为开启；memory 缺 key 时沿用 auto_memory（老用户行为不变）；
        // - sidecar_prompts：空白值 = 用内置默认（SidecarPrompts.Default），不落盘空串。
        // 开关只决定某项旁路任务跑不跑，按 AUTO 直接写；提示词覆盖会整体替换该任务的指令正文，
        // 改坏最多让旁路产出变形（长标题、抽不出记忆），所以走 CONFIRM（看一眼旧值→新值）。
        Spec("sidecar_enabled", Kind.JSON,
            "旁路能力开关（JSON 对象，key 取值 title/memory/summary/plan；缺 key=开启）",
            group = "旁路能力", jsonAllowBlank = true,
            impact = "关掉某项只影响该旁路任务是否运行，不改变主对话回复"),
        Spec("sidecar_prompts", Kind.JSON,
            "旁路提示词覆盖（JSON 对象，key 取值 title/memory/summary/plan；空白=内置默认）",
            level = Level.CONFIRM, group = "旁路能力", jsonAllowBlank = true,
            impact = "覆盖文本会整体替换该旁路任务的指令正文，写坏会得到带解释/带引号的长标题，或抽不出可解析的记忆条目"),

        // ---------------------------------------------------------------- 外观
        Spec("app_language", Kind.ENUM, "应用界面语言（需重启或刷新界面后完全生效）",
            choices = AppLanguage.entries.map { it.name }, group = "外观"),
        Spec("theme_mode", Kind.ENUM, "主题模式", choices = ThemeMode.entries.map { it.name }, group = "外观"),
        Spec("theme_palette", Kind.ENUM, "主题配色", choices = ThemePalette.entries.map { it.name }, group = "外观"),
        Spec("custom_theme_palette", Kind.JSON, "自定义配色（JSON 对象）", group = "外观"),
        Spec("dynamic_color", Kind.BOOL, "跟随系统取色", group = "外观"),
        Spec("amoled", Kind.BOOL, "纯黑（AMOLED）背景", group = "外观"),
        Spec("smooth_stream", Kind.BOOL, "平滑流式输出", group = "外观"),
        Spec(
            // 用 Double 字面量而非 AppearanceLimits 的 Float 常量：Float 转 Double 会带入 0.6000000003 的误差，
            // 导致输入 0.6 被判为“低于下限”并被钳成 0.6000000238418579
            "bubble_opacity", Kind.DOUBLE, "消息气泡不透明度",
            doubleRange = 0.6..1.0, clamp = true, group = "外观"
        ),
        Spec("chat_font_scale", Kind.DOUBLE, "聊天区字号缩放", doubleRange = 0.85..1.3, clamp = true, group = "外观"),
        Spec("show_model_name", Kind.BOOL, "消息上显示模型名", group = "外观"),
        Spec("show_timestamp", Kind.BOOL, "消息上显示时间", group = "外观"),
        Spec("show_message_meta", Kind.BOOL, "消息上显示元信息", group = "外观"),
        Spec("show_user_avatar", Kind.BOOL, "显示用户头像", group = "外观"),
        Spec("show_task_progress", Kind.BOOL, "对话中显示任务进度条", group = "外观"),

        // ---------------------------------------------------------------- 对话与助手
        Spec("system_prompt", Kind.STRING, "默认助手的系统提示词（当前为默认助手时生效）",
            level = Level.CONFIRM, group = "对话与助手",
            impact = "系统提示词会约束模型行为，改错会让助手跑偏；默认助手的人设建议用 assistant 工具管理"),
        Spec("active_persona_id", Kind.LONG, "当前助手 id（-1=默认助手）", longMin = -1L,
            level = Level.PROPOSE, group = "对话与助手",
            proposeHint = "请用 assistant 工具（action=set_active, id=...）切换，它会校验助手是否存在；" +
                "直写一个不存在的 id 会让后续会话落到空助手"),
        Spec("quick_prompts", Kind.JSON, "快捷提示（JSON 数组）", level = Level.CONFIRM, group = "对话与助手",
            impact = "整体替换快捷提示列表，格式写错会丢失原有条目"),
        Spec("favorite_models", Kind.JSON, "收藏的模型（JSON 字符串数组）", group = "对话与助手"),
        Spec("chat_param_presets", Kind.JSON, "模型参数预设列表（JSON 数组）",
            level = Level.CONFIRM, group = "对话与助手", jsonAllowBlank = true,
            impact = "整体替换参数预设列表，格式写错会丢失原有预设"),
        Spec("chat_param_bindings", Kind.JSON, "助手与参数预设绑定表（JSON 对象，助手 id → 预设 id）",
            group = "对话与助手", jsonAllowBlank = true),

        // ---------------------------------------------------------------- 预算与统计
        Spec("daily_token_limit", Kind.LONG, "每日 token 上限（0=不限制）", group = "预算与统计"),
        Spec("session_token_limit", Kind.LONG, "单会话 token 上限（0=不限制）", group = "预算与统计"),
        Spec("daily_cost_limit_usd", Kind.DOUBLE, "每日费用上限（美元，0=不限制）",
            doubleRange = 0.0..10_000.0, group = "预算与统计"),
        Spec("input_price_per_m", Kind.DOUBLE, "输入价格（元/百万 token）", doubleRange = 0.0..1000.0, group = "预算与统计"),
        Spec("output_price_per_m", Kind.DOUBLE, "输出价格（元/百万 token）", doubleRange = 0.0..1000.0, group = "预算与统计"),

        // ---------------------------------------------------------------- 工作区
        // 这四项不开放对话直写：WorkspaceProvider 在启动时把当前工作区缓存为内存态，
        // 直写 DataStore 不会刷新它，界面会停在旧工作区直到重启；SAF 还涉及系统授权。
        // 统一走 workspace 工具（有正确的激活路径与授权校验）或设置页。
        Spec("workspaces", Kind.JSON, "SAF 工作区列表（JSON 数组）", level = Level.PROPOSE, group = "工作区",
            proposeHint = "请用 workspace 工具（action=list/saf_remove）或在「设置 → 工作区」里通过系统文件选择器管理"),
        Spec("local_workspaces", Kind.JSON, "本地工作区列表（JSON 数组）", level = Level.PROPOSE, group = "工作区",
            proposeHint = "请用 workspace 工具（local_create / local_rename / local_delete / local_orphans / local_purge）管理"),
        Spec("active_workspace", Kind.STRING, "当前 SAF 工作区 URI", level = Level.PROPOSE, group = "工作区",
            proposeHint = "请用 workspace 工具（action=switch, uri=...）切换"),
        Spec("active_local_workspace_id", Kind.STRING, "当前本地工作区 id", level = Level.PROPOSE, group = "工作区",
            proposeHint = "请用 workspace 工具（action=switch, id=...）切换"),

        // ---------------------------------------------------------------- 性能与工具
        Spec("perf_mode", Kind.ENUM, "性能模式", choices = PerfMode.entries.map { it.name }, group = "性能与工具"),
        Spec("browser_eval_enabled", Kind.BOOL, "允许浏览器执行脚本",
            level = Level.CONFIRM, group = "性能与工具",
            impact = "允许网页执行脚本会扩大浏览器内交互与数据访问面"),
        Spec("tool_transport_preference", Kind.ENUM, "工具传输方式",
            choices = ToolTransportPreference.entries.map { it.name }, group = "性能与工具"),
        Spec("model_capability_overrides", Kind.JSON, "模型能力覆盖（JSON 对象）", level = Level.CONFIRM,
            group = "性能与工具", impact = "覆盖错会让模型参数映射失真"),
        Spec("voice_stt_engine", Kind.ENUM, "语音识别引擎", choices = SttEngine.entries.map { it.name }, group = "性能与工具"),
        Spec("lazy_plugin_schemas", Kind.BOOL, "延迟加载插件工具 schema（节省上下文）", group = "性能与工具"),
        Spec("container_compat_mode", Kind.BOOL, "Linux 容器兼容模式（默认开启，影响容器命令执行兼容层）",
            group = "性能与工具"),
        Spec("mount_sdcard", Kind.BOOL, "Linux 环境挂载本机外部存储",
            level = Level.CONFIRM, group = "性能与工具",
            impact = "开启后 Linux 环境可读写外部存储目录"),

        // ---------------------------------------------------------------- 供应商与网络（可确认写入）
        Spec("base_url", Kind.STRING, "API 基址", level = Level.CONFIRM, group = "供应商与网络",
            impact = "改成非官方地址会把请求（含 API Key）发往对方服务器"),
        Spec("api_path", Kind.STRING, "对话补全路径", level = Level.CONFIRM, group = "供应商与网络",
            impact = "路径写错会导致所有请求 404"),
        Spec("extra_headers", Kind.STRING, "附加请求头（JSON 对象）", level = Level.CONFIRM, group = "供应商与网络",
            impact = "可注入任意请求头，可能覆盖鉴权字段"),
        Spec("provider_id", Kind.STRING, "当前供应商 id", level = Level.PROPOSE, group = "供应商与网络",
            proposeHint = "供应商必须连同 base_url / api_key / api_path 原子切换（SettingsStore.switchProviderSlot），" +
                "只改 id 会拿错密钥去打错端点，请由用户在「设置 → 供应商」里切换"),
        Spec("provider_configs", Kind.JSON, "供应商配置列表（JSON 数组）", level = Level.PROPOSE, group = "供应商与网络",
            proposeHint = "这是整体替换型结构且含各供应商密钥：模型读到的 key 是掩码，写回会把真实 key 覆盖成掩码或空值，" +
                "必须由用户在「设置 → 供应商」里修改。只改地址/路径可用 base_url、api_path"),

        // ---------------------------------------------------------------- 安全与权限（仅提议）
        Spec("api_key", Kind.STRING, "API Key（只读脱敏；修改请到设置页）", level = Level.PROPOSE, secret = true,
            group = "安全与权限", impact = "凭证类：对话内不可写，避免明文进入上下文"),
        Spec("github_token", Kind.STRING, "GitHub 令牌（只读脱敏）", level = Level.PROPOSE, secret = true,
            group = "安全与权限"),
        Spec("github_client_id", Kind.STRING, "GitHub OAuth Client ID", level = Level.PROPOSE, group = "安全与权限"),
        Spec("github_login", Kind.STRING, "GitHub 登录名", level = Level.PROPOSE, group = "安全与权限"),
        Spec("github_name", Kind.STRING, "GitHub 显示名", level = Level.PROPOSE, group = "安全与权限"),
        Spec("provider_key_pool", Kind.JSON, "API Key 池（JSON）", level = Level.PROPOSE, secret = true,
            group = "安全与权限"),
        Spec("provider_cleartext_hosts", Kind.JSON, "允许明文 HTTP 的主机（JSON 对象）", level = Level.PROPOSE,
            group = "安全与权限", impact = "放开明文等于允许中间人读取请求"),
        Spec("tool_permission", Kind.ENUM, "工具默认权限", choices = ToolPermission.entries.map { it.name },
            level = Level.PROPOSE, group = "安全与权限", impact = "提权类：模型不能给自己放权"),
        Spec("enabled_tools", Kind.JSON, "启用工具集（JSON 字符串数组）", level = Level.PROPOSE,
            group = "安全与权限", impact = "提权类：扩大工具集等于扩大模型能力边界"),
        Spec("shell_allowlist", Kind.STRING, "命令白名单", level = Level.PROPOSE, group = "安全与权限",
            impact = "提权类：写入命令等于允许模型执行任意操作"),
        Spec("root_channel", Kind.BOOL, "启用 Root 通道", level = Level.PROPOSE, group = "安全与权限",
            impact = "提权类：Root 等于整机控制"),
        Spec("search_enabled", Kind.BOOL, "联网搜索总开关", level = Level.PROPOSE, group = "安全与权限",
            impact = "联网等于新增数据外发通道"),
        Spec("preferred_read_url_adapter", Kind.STRING, "首选网页读取器", level = Level.PROPOSE,
            group = "安全与权限",
            proposeHint = "不能用 set 直接写；请改用 action=reset_read_url_adapter 重置为自动，或 action=set_read_url_adapter 在已启用且受信任的读取器白名单内切换"),
        Spec("device_vision", Kind.BOOL, "设备视觉（截屏注入）", level = Level.PROPOSE, group = "安全与权限",
            impact = "隐私类：截屏可能含敏感信息"),
        Spec("confirm_high_risk", Kind.BOOL, "高危工具二次确认", level = Level.PROPOSE, group = "安全与权限",
            impact = "安全闸门本身：模型不能关掉自己的确认")
    )

    /** 只能由用户在设置页手动修改的键（= PROPOSE 级）。保留旧名以免调用方分散改动。 */
    val sensitive: Set<String> = writable.filter { it.level == Level.PROPOSE }.map { it.key }.toSet()

    /**
     * 全部设置项（按注册顺序）。供设置页搜索与文档生成使用——只读视图，
     * 不暴露可变集合，避免调用方绕过注册表直接增删键。
     */
    val all: List<Spec> get() = writable

    private val byKey: Map<String, Spec> = writable.associateBy { it.key }

    /** 查注册表；未知键返回 null。PROPOSE 键也会返回，便于给出「去设置页」的指引。 */
    fun spec(key: String): Spec? = byKey[key]

    /** 查可写项；PROPOSE 级返回 null（工具侧据此拒写）。 */
    fun writableSpec(key: String): Spec? = byKey[key]?.takeIf { it.writable }

    fun isSensitive(key: String): Boolean = key in sensitive

    fun byGroup(): Map<String, List<Spec>> = writable.groupBy { it.group }

    /** 解析原始字符串值；宽容接受 bool 的多种写法，枚举大小写不敏感。 */
    fun parse(spec: Spec, raw: String): Result {
        when (spec.kind) {
            Kind.STRING -> {
                if (spec.nonEmpty && raw.isBlank()) return Result.Err("不能为空")
                return Result.Ok(raw)
            }

            Kind.BOOL -> return when (raw.trim().lowercase()) {
                "true", "1", "on", "是", "开" -> Result.Ok("true")
                "false", "0", "off", "否", "关" -> Result.Ok("false")
                else -> Result.Err("不是有效的开关值：$raw（可用 true/false、1/0、on/off、是/否、开/关）")
            }

            Kind.INT -> {
                val value = raw.trim().toIntOrNull()
                    ?: return Result.Err("不是有效的整数：$raw")
                val range = spec.intRange ?: return Result.Ok(value.toString())
                return when {
                    value in range -> Result.Ok(value.toString())
                    spec.clamp -> Result.Ok(value.coerceIn(range).toString())
                    else -> Result.Err("超出范围 ${range.first}..${range.last}：$value")
                }
            }

            Kind.LONG -> {
                val value = raw.trim().toLongOrNull()
                    ?: return Result.Err("不是有效的整数：$raw")
                if (value < spec.longMin) return Result.Err("不能小于 ${spec.longMin}：$value")
                return Result.Ok(value.toString())
            }

            Kind.DOUBLE -> {
                val value = raw.trim().toDoubleOrNull()
                if (value == null || !value.isFinite()) return Result.Err("不是有效的数值：$raw")
                val range = spec.doubleRange ?: return Result.Ok(value.toString())
                return when {
                    value in range -> Result.Ok(value.toString())
                    spec.clamp -> Result.Ok(value.coerceIn(range).toString())
                    else -> Result.Err("超出范围 ${range.start}..${range.endInclusive}：$value")
                }
            }

            Kind.ENUM -> {
                val name = raw.trim().uppercase()
                val choice = spec.choices.firstOrNull { it == name }
                    ?: return Result.Err("不是有效的取值：$raw（可选：${spec.choices.joinToString("/")}）")
                return Result.Ok(choice)
            }

            Kind.JSON -> {
                val text = raw.trim()
                if (text.isEmpty()) {
                    // 允许清空的 JSON 键（如旁路开关表）：空串 = 全部回默认语义，与「没配过」同形。
                    return if (spec.jsonAllowBlank) Result.Ok("") else Result.Err("不是有效的 JSON：空值")
                }
                return runCatching { Json.parseToJsonElement(text) }
                    .map { Result.Ok(text) }
                    .getOrElse { Result.Err("不是有效的 JSON：${it.message?.take(80) ?: "解析失败"}") }
            }
        }
    }
}
