package com.mobileagent.agent

import com.mobileagent.net.WireFunctionSpec
import com.mobileagent.net.WireTool
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 稳定工具分组定义（用于按会话粒度开关工具组以降低 schema token 占用）。
 * 约束：分组应按会话级稳定维持，不要每轮按关键词动态增删单个工具，
 * 否则会破坏 provider 的 tools 前缀缓存。
 */
internal object ToolSchemaGroups {
    const val GROUP_CORE = "core"
    const val GROUP_BROWSER = "browser"
    const val GROUP_SHELL = "shell"
    const val GROUP_GITHUB = "github"
    const val GROUP_MEMORY = "memory"
    const val GROUP_DEVICE = "device"

    /**
     * 演示/深度插件工具组：数量多（plg_deep_* 11 个、plg_demo_* 7 个）、固定占用 schema 段，
     * 但通常不是日常任务所需。归入独立组后可由调用方「按需懒加载」——
     * 只在显式纳入 [filterByGroups] 的 allowedGroups 时才下发，其余轮次不占用固定段。
     */
    const val GROUP_PLUGIN_DEEP = "plugin_deep"
    const val GROUP_PLUGIN_DEMO = "plugin_demo"

    /**
     * 1.24.15 内置低频工具懒加载组：日常编码/问答/写作会话不注入，
     * 只要会话历史中用户提及相关能力或曾调用过该组工具，就在整个会话内单调激活（不破坏前缀缓存）。
     */
    const val GROUP_SYSTEM_INFO = "system_info"
    const val GROUP_ARCHIVE_EXT = "archive_ext"
    const val GROUP_MEDIA_GEN = "media_gen"
    const val GROUP_ROLE_UTILS = "role_utils"

    /** 按需加载元工具名：开启懒加载且存在未激活的已启用工具时下发，用于会话内单调激活目标工具组。 */
    const val ACTIVATE_TOOLS_NAME = "activate_tools"

    private val SYSTEM_INFO_TOOLS = setOf(
        "calendar_events",
        "calendar_create",
        "contacts_search",
        "notifications_recent",
        "clipboard",
        "open_uri"
    )

    private val ARCHIVE_EXT_TOOLS = setOf(
        "zip_dir",
        "unzip",
        "share_file",
        "install_plugin",
        "install_skill",
        "manage_skill",
        "plugin",
        "mcp_manage",
        "browser_sites",
        "extension_files",
        "read_app_log"
    )

    private val MEDIA_GEN_TOOLS = setOf(
        "generate_image",
        "generate_video"
    )

    private val ROLE_UTILS_TOOLS = setOf(
        "translate_text",
        "ocr_image"
    )

    private val INTENT_KEYWORDS: Map<String, List<String>> = mapOf(
        GROUP_PLUGIN_DEEP to listOf(
            "plg_deep_", "深度插件", "deep plugin"
        ),
        GROUP_PLUGIN_DEMO to listOf(
            "plg_demo_", "演示插件", "demo plugin"
        ),
        GROUP_SYSTEM_INFO to listOf(
            "日历", "日程", "行程", "提醒事项", "calendar", "calendar_events", "calendar_create",
            "联系人", "通讯录", "电话", "手机号", "contacts", "contacts_search",
            "通知栏", "最近通知", "notifications", "notifications_recent",
            "剪贴板", "粘贴板", "复制", "clipboard",
            "打开链接", "打开网址", "外部打开", "open_uri", "deeplink"
        ),
        GROUP_ARCHIVE_EXT to listOf(
            "压缩包", "压缩", "打包", "解压", "zip", "zip_dir", "unzip", "分享文件", "发文件", "share file", "share_file",
            "安装插件", "安装技能", "插件文件", "卸载插件", "删除插件", "管理插件", "查看插件", "插件列表", "已安装插件", "启用插件", "停用插件", "插件详情",
            "修改技能", "编辑技能", "删除技能", "创建技能", "新建技能", "查看技能", "技能列表", "启用技能", "停用技能", "复制技能",
            "install plugin", "install skill", "install_plugin", "install_skill", "manage_skill", "uninstall plugin", "extension_files",
            "list plugins", "manage plugin", "plugin info", "enable plugin", "disable plugin",
            "list skills", "edit skill", "delete skill", "create skill", "enable skill", "disable skill",
            "管理mcp", "查看mcp", "添加mcp", "新建mcp", "删除mcp", "启用mcp", "停用mcp", "刷新mcp", "mcp服务", "mcp列表",
            "mcp_manage", "manage mcp", "add mcp", "delete mcp", "list mcp", "refresh mcp", "enable mcp", "disable mcp",
            "浏览器站点", "放行站点", "撤销站点", "清空站点", "browser_sites", "allowlisted sites", "revoke site",
            "应用日志", "崩溃日志", "报错日志", "查日志", "看日志", "app log", "crash log", "read_app_log"
        ),
        GROUP_MEDIA_GEN to listOf(
            "生图", "画一", "画个", "画幅", "画张", "作图", "绘图", "出图", "生成图", "生成图片", "生成一张", "制作图片", "配图", "插画", "海报",
            "文生图", "图生图", "改图", "修图", "多图融合", "image to image", "generate image", "draw ", "illustration", "poster", "generate_image",
            "生视频", "生成视频", "图生视频", "文生视频", "首尾帧", "首帧", "尾帧", "参考图视频", "做个视频", "制作视频", "拍个视频", "视频生成",
            "image-to-video", "first frame", "last frame", "generate video", "generate_video"
        ),
        GROUP_ROLE_UTILS to listOf(
            "翻译", "译成", "译为", "英译中", "中译英", "translate", "translation", "translate_text",
            "文字识别", "提取文字", "识图", "ocr", "ocr_image"
        )
    )

    /**
     * 默认不随全量下发的「懒加载组」。allowedGroups == null 且 lazyGroupsDefaultOff == true 时
     * 排除这些组，只有本会话已激活或被显式点名时才进入 schema。
     */
    val LAZY_GROUPS: Set<String> = setOf(
        GROUP_PLUGIN_DEEP,
        GROUP_PLUGIN_DEMO,
        GROUP_SYSTEM_INFO,
        GROUP_ARCHIVE_EXT,
        GROUP_MEDIA_GEN,
        GROUP_ROLE_UTILS
    )

    fun groupOf(toolName: String): String {
        val n = toolName.lowercase()
        return when {
            // 插件工具先按插件 id 前 4 位判定；必须位于通用规则之前。
            n.startsWith("plg_deep_") -> GROUP_PLUGIN_DEEP
            n.startsWith("plg_demo_") -> GROUP_PLUGIN_DEMO
            n in SYSTEM_INFO_TOOLS -> GROUP_SYSTEM_INFO
            n in ARCHIVE_EXT_TOOLS -> GROUP_ARCHIVE_EXT
            n in MEDIA_GEN_TOOLS -> GROUP_MEDIA_GEN
            n in ROLE_UTILS_TOOLS -> GROUP_ROLE_UTILS
            n.startsWith("browser_") || n.contains("web_page") -> GROUP_BROWSER
            n == "run_shell" || n.startsWith("shell_") || n.startsWith("linux_") -> GROUP_SHELL
            n.startsWith("github_") || n.startsWith("gh_") -> GROUP_GITHUB
            n.contains("memory") || n == "recall_history" -> GROUP_MEMORY
            n == "device" || n.startsWith("device_") || n.startsWith("ui_") || n.startsWith("screen_") -> GROUP_DEVICE
            else -> GROUP_CORE
        }
    }

    /**
     * 按允许的工具组集合过滤已排序的 schema 列表；null 表示不过滤（保留全量启用工具）。
     *
     * [lazyGroupsDefaultOff] 为 true 时，[LAZY_GROUPS] 视为「需显式点名」：
     * 即使 allowedGroups == null，这些组也不随全量下发，只有 allowedGroups 或 activeLazyGroups
     * 显式包含时才注入。core 组永远保留，避免过滤掉基础工具。
     */
    fun filterByGroups(
        schemas: List<WireTool>,
        allowedGroups: Set<String>?,
        lazyGroupsDefaultOff: Boolean = false,
        activeLazyGroups: Set<String> = emptySet()
    ): List<WireTool> {
        if (allowedGroups == null && !lazyGroupsDefaultOff) return schemas
        val activated = activeLazyGroups + (allowedGroups ?: emptySet())
        return schemas.filter { tool ->
            val name = tool.function?.name ?: return@filter true
            val group = groupOf(name)
            when {
                group in LAZY_GROUPS -> group in activated
                allowedGroups == null -> true
                else -> group == GROUP_CORE || group in allowedGroups
            }
        }
    }

    /**
     * 从「本会话历史里实际调用过的工具名」算出需要激活的懒组。
     */
    fun activeLazyGroupsFrom(usedToolNames: Collection<String>): Set<String> =
        usedToolNames.map(::groupOf).filter { it in LAZY_GROUPS }.toSet()

    /**
     * 会话级单调激活：结合「已用工具」与「本会话全部用户消息/技能指引」算出需要激活的懒组。
     * 一旦会话中任何一轮提及某组能力或直接点名已启用的懒加载工具，该组在后续轮次中保持激活，
     * 不抖动、不破坏前缀缓存。
     */
    fun activeLazyGroupsFrom(
        usedToolNames: Collection<String>,
        userTexts: Collection<String>,
        enabledToolNames: Collection<String> = emptyList()
    ): Set<String> {
        val activated = activeLazyGroupsFrom(usedToolNames).toMutableSet()
        if (userTexts.isEmpty()) return activated
        val combined = userTexts.joinToString("\n").lowercase()
        INTENT_KEYWORDS.forEach { (group, keywords) ->
            if (group !in activated && keywords.any { kw -> combined.contains(kw) }) {
                activated += group
            }
        }
        // 直接点名任意已启用懒加载工具（含 plg_deep_* / plg_demo_*）时自动激活其所属组
        enabledToolNames.forEach { rawName ->
            val toolName = rawName.trim().lowercase()
            if (toolName.isEmpty()) return@forEach
            val group = groupOf(toolName)
            if (group in LAZY_GROUPS && group !in activated && combined.contains(toolName)) {
                activated += group
            }
        }
        return activated
    }

    /**
     * 构造轻量按需激活元工具 [ACTIVATE_TOOLS_NAME] 的 WireTool 声明。
     * 只在开启按需加载且存在尚未激活的已启用工具时注入，描述中仅列分组与工具名，不放参数 schema。
     */
    fun buildActivatorTool(hiddenTools: List<WireTool>): WireTool {
        val grouped = linkedMapOf<String, MutableList<String>>()
        hiddenTools.forEach { tool ->
            val name = tool.function?.name ?: return@forEach
            val group = groupOf(name)
            grouped.getOrPut(group) { mutableListOf() }.add(name)
        }
        val catalog = grouped.entries.joinToString("; ") { (group, names) ->
            "$group(${names.joinToString(",")})"
        }
        val params = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("tools") {
                    put("type", "array")
                    putJsonObject("items") { put("type", "string") }
                    put("description", "需要激活的工具名或分组名列表，如 [\"generate_image\"] 或 [\"plugin_deep\"]")
                }
            }
            putJsonArray("required") { add(JsonPrimitive("tools")) }
        }
        return WireTool(
            function = WireFunctionSpec(
                name = ACTIVATE_TOOLS_NAME,
                description = "按需激活当前会话尚未加载的已启用低频/插件工具（激活后下一轮即可直接调用）。可激活：$catalog",
                parameters = params
            )
        )
    }

    /**
     * 将模型传入的工具名或分组名解析为需要激活的 [LAZY_GROUPS] 集合。
     * 支持精确分组名、精确工具名，以及针对已启用懒加载工具的前缀/子串匹配。
     */
    fun resolveGroupsToActivate(
        requested: Collection<String>,
        enabledToolNames: Set<String>
    ): Set<String> {
        val enabledLazyTools = enabledToolNames.filter { groupOf(it) in LAZY_GROUPS }
        if (enabledLazyTools.isEmpty()) return emptySet()
        val enabledLazyGroups = enabledLazyTools.map(::groupOf).toSet()
        val matched = linkedSetOf<String>()
        requested.forEach { raw ->
            val token = raw.trim().lowercase()
            if (token.isEmpty()) return@forEach
            when {
                token in enabledLazyGroups -> matched += token
                else -> {
                    val directGroup = groupOf(token)
                    if (directGroup in enabledLazyGroups) {
                        matched += directGroup
                    } else {
                        enabledLazyTools.forEach { toolName ->
                            val lowerTool = toolName.lowercase()
                            if (lowerTool == token || lowerTool.contains(token)) {
                                matched += groupOf(toolName)
                            }
                        }
                    }
                }
            }
        }
        return matched
    }

    /**
     * 摘要模式：把工具 parameters 的 properties 精简为空、仅保留 required 字段名，
     * 显著降低批量工具的固定段占用。纯函数、不改入参；
     * type / required 保留，模型仍能看到工具名、用途与必填参数名。
     */
    fun compactSchema(tool: WireTool): WireTool {
        val fn = tool.function ?: return tool
        val params = fn.parameters
        val required = params["required"] as? JsonArray
        val typeName = (params["type"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: "object"
        val compact = JsonObject(mapOf(
            "type" to JsonPrimitive(typeName),
            "properties" to JsonObject(emptyMap()),
            "required" to (required ?: JsonArray(emptyList()))
        ))
        return tool.copy(function = fn.copy(parameters = compact))
    }

    fun compactSchemas(schemas: List<WireTool>): List<WireTool> = schemas.map(::compactSchema)
}
