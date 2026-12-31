package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.currentRunPersonaIdOr
import com.mobileagent.agent.stringArg
import com.mobileagent.data.repo.MemoryRepository
import com.mobileagent.data.repo.isSameMemory
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.PERSONA_MEMORY_ALL
import com.mobileagent.model.PERSONA_MEMORY_GLOBAL_ONLY
import com.mobileagent.model.PERSONA_MEMORY_OFF
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.ToolResult
import com.mobileagent.util.runCatchingCancellable
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 让 AI 维护长期记忆。
 *
 * 写入与读取都按「当前助手」分池（P2-9）：[activePersonaId] 每次调用时现取其值
 * （-1 或 null 表示默认助手 / 全局池），避免工具实例在切换助手后仍写旧池。
 *
 * 1.23.40 起补「整理」能力：`stats` 看分布、`prune` 批量停用。
 * 1.23.47 起补真正的删除（用户反馈「只能停用不能删」）：`delete` 按 id 物理删除，
 * `prune(hard=true)` 按条件批量物理删除。
 *
 * 两档语义必须分清，别让模型把「停用」当成「删掉」：
 * - `remove` / `prune`（默认）= 软失效 [MemoryRepository.disable]，可在记忆页恢复；
 * - `delete` / `prune(hard=true)` = 物理删除 [MemoryRepository.delete]，不可恢复。
 *
 * 物理删除的护栏：只能动本助手可见池、首次调用弹确认。`delete` 是「点名删」，
 * 单次 ≤ [MAX_HARD_DELETE] 条；`prune(hard=true)` 是「按条件清理」，由筛选条件本身
 * 兜底、不设条数上限——否则「一次清干净」要跑很多轮，与用户诉求相反。
 * 置顶不设豁免（1.23.47 用户明确选择）：`delete` 与 `prune(hard=true)` 都能删置顶条目。
 * 按用户选择，`confirmPerCall` 保持 false——首次弹窗后「本会话允许」即对后续删除生效。
 *
 * 1.23.102 起补「导出与分页」：`export` 把当前助手可见池全字段写成工作区里的 JSON 文件，
 * 作为清理前可回滚备份；`list(offset=)` 配合放宽的 limit 可完整遍历超过 300 条的记忆库。
 * [writeExport] 以函数注入而非直接依赖 WorkspaceProvider——后者是 final class、构造需 Context，
 * 单测无法构造；注入函数让 export 可在纯 JVM 下验证，真机由 ServiceLocator 接工作区写入。
 * 为 null 时 export 明确报错，其余能力不受影响。
 */
class MemoryTool(
    private val repository: MemoryRepository,
    private val activePersonaId: () -> Long? = { null },
    private val writeExport: ((path: String, content: String) -> Result<Unit>)? = null,
    private val personaMemoryMode: suspend (Long?) -> String = { PERSONA_MEMORY_ALL }
) : AgentTool {

    override val name = "memory"
    override val description =
        "管理长期记忆（跨会话记住用户偏好/事实/项目）：add 记录、update 修改、list 查看、" +
            "remove 停用单条（可恢复）、delete 彻底删除单条或多条（不可恢复）、stats 看分布、" +
            "prune 批量整理（默认停用可恢复，hard=true 彻底删除）、" +
            "export 导出全量到工作区文件作回滚备份（含全部字段与启用状态）、" +
            "audit 只读体检（过期/从未使用/低置信/重复候选的统计与 id 清单）、" +
            "expire 按 id 批量设置或取消过期时间、" +
            "dedupe 查重复候选（只报告不删除，删除请用 delete 或 prune）"

    /**
     * 当前助手 id：<0 视作全局池（与 AppSettings.activePersonaId 的 -1 约定一致）。
     *
     * 优先取 run 作用域里的快照（本次 run 启动时的助手）。原先实时读全局：
     * 用户途中切到另一个助手，正在跑的任务会把记忆写进新助手名下，旧助手读不到、
     * 新助手莫名多出别人的记忆。取不到作用域（插件桥 / 单测直调）时回退全局取值，
     * 与改前行为一致。
     */
    private suspend fun persona(): Long? =
        currentRunPersonaIdOr(activePersonaId())

    override val requiredArgs = listOf("action")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put(
                "description",
                "add / update / list / remove / delete / stats / prune / export / audit / expire / dedupe"
            )
        }
        putJsonObject("content") {
            put("type", "string")
            put("description", "add：要记住的内容；update：新的内容")
        }
        putJsonObject("id") {
            put("type", "integer")
            put("description", "update / remove：记忆 id")
        }
        putJsonObject("category") {
            put("type", "string")
            put("description", "可选分类：pref / fact / project / other；prune 时作为筛选条件")
        }
        putJsonObject("ids") {
            put("type", "string")
            put(
                "description",
                "delete：要彻底删除的 id 列表（必填，逗号分隔或 JSON 数组，如 \"12,15,20\"）；" +
                    "prune：要处理的 id 列表（可选，给定时忽略其它筛选条件）"
            )
        }
        putJsonObject("max_age_days") {
            put("type", "integer")
            put(
                "description",
                "prune：只处理「超过 N 天未更新」的条目（须 ≥ 1）；与 category / ids 至少给一个"
            )
        }
        putJsonObject("hard") {
            put("type", "boolean")
            put(
                "description",
                "prune：false（默认）只停用、可恢复；true 彻底删除、不可恢复（会弹确认）"
            )
        }
        putJsonObject("limit") {
            put("type", "integer")
            put("description", "list：本次最多返回多少条（默认 100，最大 1000）")
        }
        putJsonObject("offset") {
            put("type", "integer")
            put("description", "list：从第几条开始（默认 0）；配合 limit 可分页遍历全部记忆")
        }
        putJsonObject("all") {
            put("type", "boolean")
            put("description", "list：true 时连已停用的一起列出（默认只看启用）")
        }
        putJsonObject("path") {
            put("type", "string")
            put("description", "export：导出到当前工作区的相对路径（默认 memory-export.json）")
        }
        putJsonObject("days") {
            put("type", "integer")
            put(
                "description",
                "expire：从今天起再过多少天过期（须 ≥ 1）；" +
                    "audit / dedupe：只统计「超过 N 天未更新」的条目（可选）"
            )
        }
        putJsonObject("clear") {
            put("type", "boolean")
            put(
                "description",
                "expire：true 表示取消这些条目的过期时间（恢复永不过期），与 days 二选一"
            )
        }
        putJsonObject("max_groups") {
            put("type", "integer")
            put("description", "dedupe：最多返回多少组重复候选（默认 30，最大 200）")
        }
    }

    /**
     * 物理删除必须让用户先看清再放行。
     *
     * 按用户选择（1.23.47），未覆写 [confirmPerCall]：首次弹窗后点「本会话允许」，
     * 本次运行内后续删除不再重复打扰。软停用不弹窗——它可恢复。
     */
    override suspend fun needsConfirmation(args: JsonObject): Boolean = when (args.stringArg("action", "list")) {
        "delete" -> true
        "prune" -> isTrue(args.stringArg("hard"))
        "expire" -> true
        else -> false
    }

    /** 确认卡片上的待删清单：只列出真会物理删除的条目。 */
    override suspend fun preview(args: JsonObject): String? {
        val action = args.stringArg("action", "list")
        if (action == "expire") return previewExpire(args)
        val hard = action == "prune" && isTrue(args.stringArg("hard"))
        if (action != "delete" && !hard) return null

        val ids = idsArg(args)
        val category = args.stringArg("category").trim()
        val maxAgeRaw = args.stringArg("max_age_days").trim()
        val maxAgeDays = if (maxAgeRaw.isEmpty()) {
            null
        } else {
            // 参数非法时 invoke 会直接拒绝，这里不展示预览。
            maxAgeRaw.toIntOrNull() ?: return null
        }
        if (action == "delete" && ids.isEmpty()) return null
        if (hard && ids.isEmpty() && category.isEmpty() && maxAgeDays == null) return null

        val targets = resolveHardTargets(ids, category, maxAgeDays)
        if (targets.isEmpty()) return "没有匹配的记忆，不会删除任何内容。"
        return buildString {
            append("将彻底删除 ${targets.size} 条记忆（不可恢复）：\n")
            targets.take(PREVIEW_LIMIT).forEach { m ->
                append("• [${m.id}] ${m.category}")
                if (m.pinned) append(" 置顶")
                if (!m.enabled) append(" 已停用")
                append(" — ${m.content.replace('\n', ' ').take(60)}\n")
            }
            if (targets.size > PREVIEW_LIMIT) append("…（共 ${targets.size} 条）")
        }.trimEnd()
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        val action = args.stringArg("action", "list")
        return when (action) {
            "add" -> {
                val pid = persona()
                when (personaMemoryMode(pid)) {
                    PERSONA_MEMORY_OFF -> return ToolResult.error("当前助手已关闭记忆，无法写入新记忆")
                    PERSONA_MEMORY_GLOBAL_ONLY -> return ToolResult.error("当前助手为仅全局记忆模式，已屏蔽写入专属记忆")
                }
                val content = args.stringArg("content")
                if (content.isBlank()) return ToolResult.error("content 不能为空")
                val category = args.stringArg("category", MEMORY_OTHER)
                val id = repository.add(content, category, pid)
                if (id == null) ToolResult.ok("已存在相同记忆，未重复添加") else ToolResult.ok("已记住（id=$id）")
            }
            "update" -> {
                val pid = persona()
                val mode = personaMemoryMode(pid)
                if (mode == PERSONA_MEMORY_OFF) {
                    return ToolResult.error("当前助手已关闭记忆，无法修改记忆")
                }
                val id = (args["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                    ?: return ToolResult.error("id 无效")
                if (visiblePool().none { it.id == id }) {
                    return if (mode == PERSONA_MEMORY_GLOBAL_ONLY) {
                        ToolResult.error("当前助手为仅全局记忆模式，无法修改专属记忆 id=$id")
                    } else {
                        ToolResult.error("未找到当前助手可见的记忆 id=$id")
                    }
                }
                val content = args.stringArg("content")
                if (content.isBlank()) return ToolResult.error("content 不能为空")
                val category = args.stringArg("category").trim().ifEmpty { null }
                if (!repository.updateContent(id, content, category)) {
                    ToolResult.error("未找到记忆 id=$id")
                } else {
                    ToolResult.ok("已更新记忆 id=$id")
                }
            }
            "remove" -> {
                val pid = persona()
                val mode = personaMemoryMode(pid)
                if (mode == PERSONA_MEMORY_OFF) {
                    return ToolResult.error("当前助手已关闭记忆，无法停用记忆")
                }
                val id = (args["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                    ?: return ToolResult.error("id 无效")
                if (visiblePool().none { it.id == id }) {
                    return if (mode == PERSONA_MEMORY_GLOBAL_ONLY) {
                        ToolResult.error("当前助手为仅全局记忆模式，无法停用专属记忆 id=$id")
                    } else {
                        ToolResult.error("未找到当前助手可见的记忆 id=$id")
                    }
                }
                if (repository.disable(id)) {
                    ToolResult.ok("已停用记忆 id=$id（不再注入，可在记忆页恢复）")
                } else {
                    ToolResult.error("未找到记忆 id=$id 或已停用")
                }
            }
            "list" -> list(args)
            "delete" -> delete(args)
            "stats" -> stats()
            "prune" -> prune(args)
            "export" -> export(args)
            "audit" -> audit(args)
            "expire" -> expire(args)
            "dedupe" -> dedupe(args)
            else -> ToolResult.error("未知 action: $action")
        }
    }

    // ---------------------------------------------------------------- list

    private suspend fun list(args: JsonObject): ToolResult {
        val all = args.stringArg("all").equals("true", ignoreCase = true)
        val limit = ((args["limit"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 100)
            .coerceIn(1, MAX_LIST_LIMIT)
        val offset = ((args["offset"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0)
            .coerceAtLeast(0)
        // all=true 只表示「连已停用的一起列」，不改变分池：仍然只看全局 + 本助手，
        // 否则列表里的 id 会指向其它助手的记忆，delete 时必然「未找到」。
        val pid = persona()
        val mode = personaMemoryMode(pid)
        if (mode == PERSONA_MEMORY_OFF) return ToolResult.ok("(当前助手已关闭记忆)")
        val items = if (all) visiblePool() else repository.enabledFor(pid, mode)
        if (items.isEmpty()) return ToolResult.ok("(暂无记忆)")
        val from = offset.coerceAtMost(items.size)
        val shown = items.drop(from).take(limit)
        if (shown.isEmpty()) return ToolResult.ok("(本页无记忆：offset=$offset 已超出总数 ${items.size})")
        val next = from + shown.size
        return ToolResult.ok(buildString {
            append("位置 $from–${next - 1} / 共 ${items.size} 条\n")
            shown.forEach { m ->
                append("[${m.id}] ${m.category}")
                if (m.pinned) append(" 置顶")
                if (!m.enabled) append(" 已停用")
                append(" 置信${m.confidence} 更新${formatDay(m.updatedAt)}")
                append(" — ${m.content.replace('\n', ' ')}\n")
            }
            if (next < items.size) append("…（下一页 offset=$next）")
        }.trimEnd())
    }

    // ---------------------------------------------------------------- export

    /**
     * 把当前助手可见池全字段导出成工作区里的 JSON 文件，作为清理前的可回滚备份。
     *
     * 与 list 同池口径（全局 + 本助手，含已停用/已过期/被取代），不截断、不脱敏——
     * 回滚备份必须逐字保留包括 enabled / supersededBy / embedding 在内的所有状态，
     * 否则恢复后与清理前不一致。用独立文件而非追加进对话，避免被上下文压缩裁掉。
     */
    private suspend fun export(args: JsonObject): ToolResult {
        val writer = writeExport
            ?: return ToolResult.error("export 需要工作区支持：当前 MemoryTool 未注入导出写入器")
        val rawPath = args.stringArg("path").trim().ifEmpty { DEFAULT_EXPORT_PATH }
        // 只放工作区根，拒绝任何子路径/上跳，避免借导出写进工作区外的敏感位置。
        if (rawPath.contains('/') || rawPath.contains('\\') || rawPath in setOf(".", "..")) {
            return ToolResult.error("export 的 path 只能是工作区根下的文件名（不含路径分隔符）：$rawPath")
        }
        val pid = persona()
        val pool = visiblePool()
        val envelope = buildJsonObject {
            put("format", "tolvik-memory-export")
            put("version", 1)
            put("exportedAt", System.currentTimeMillis())
            put("count", pool.size)
            // -1 是默认助手哨兵（与 AppSettings.activePersonaId 约定一致），避免 put 的 null 重载歧义。
            put("personaId", pid ?: -1L)
            putJsonArray("memories") {
                pool.forEach { add(EXPORT_JSON.encodeToJsonElement(MemoryEntity.serializer(), it)) }
            }
        }
        val written = writer(rawPath, EXPORT_JSON.encodeToString(JsonObject.serializer(), envelope))
        if (written.isFailure) {
            return ToolResult.error("导出失败：${written.exceptionOrNull()?.message ?: "未知错误"}")
        }
        return ToolResult.ok(
            "已导出 ${pool.size} 条记忆（全字段，含已停用/已过期，可回滚）到工作区文件：$rawPath。" +
                "用 read_file 读取该文件核对；恢复备份请用设置里的备份恢复功能。"
        )
    }

    // ---------------------------------------------------------------- audit

    /**
     * 只读体检：把「该清理的」按四类挑出来，给出统计与 id 清单。
     *
     * 与 [stats] 的分工：stats 回答「库里有什么」（分类分布），audit 回答「哪里该动手」。
     * 四类判据与 UI 侧保持同一口径，避免工具说该清、记忆页却不显示：
     * - 已过期：`expiresAt > 0 && expiresAt <= now`（与召回侧 `isExpired` 一致）；
     * - 从未使用：`useCount <= 0`（召回命中会 bumpUsage，从未涨过即从未注入）；
     * - 低置信：`confidence < 40`（与 stats 同阈值）；
     * - 待确认冲突：`conflictWith != null && supersededBy == null && enabled`。
     *
     * 只统计「有效」条目（enabled 且未被取代）：已停用的条目已不在召回池里，
     * 把它们算进「该清理」会虚增数字，让用户误以为要处理得更多。
     */
    private suspend fun audit(args: JsonObject): ToolResult {
        val now = System.currentTimeMillis()
        val minIdleDays = positiveIntArg(args, "days")
        val all = visiblePool()
        if (all.isEmpty()) return ToolResult.ok("(暂无记忆)")
        val live = all.filter { it.enabled && it.supersededBy == null }
        val expired = live.filter { isExpired(it) }
        val neverUsed = live.filter { it.useCount <= 0 && !isExpired(it) }
        val lowConfidence = live.filter { it.confidence < 40 && !isExpired(it) }
        val conflicts = live.filter { it.conflictWith != null }
        val idle = if (minIdleDays == null) {
            emptyList()
        } else {
            live.filter { now - it.updatedAt >= minIdleDays * 86_400_000L }
        }
        return ToolResult.ok(buildString {
            append("记忆体检（有效 ${live.size} 条，另有已停用/被取代 ${all.size - live.size} 条不计入）\n")
            append("• 已过期：${expired.size} 条")
            if (expired.isNotEmpty()) append(" → ${expired.take(AUDIT_ID_LIMIT).joinToString(",") { it.id.toString() }}")
            append("\n")
            append("• 从未使用：${neverUsed.size} 条")
            if (neverUsed.isNotEmpty()) {
                append(" → ${neverUsed.take(AUDIT_ID_LIMIT).joinToString(",") { it.id.toString() }}")
            }
            append("\n")
            append("• 低置信（<40）：${lowConfidence.size} 条")
            if (lowConfidence.isNotEmpty()) {
                append(" → ${lowConfidence.take(AUDIT_ID_LIMIT).joinToString(",") { it.id.toString() }}")
            }
            append("\n")
            append("• 待确认冲突：${conflicts.size} 条")
            if (conflicts.isNotEmpty()) {
                append(" → ${conflicts.take(AUDIT_ID_LIMIT).joinToString(",") { it.id.toString() }}")
            }
            append("\n")
            if (minIdleDays != null) {
                append("• 超过 $minIdleDays 天未更新：${idle.size} 条")
                if (idle.isNotEmpty()) {
                    append(" → ${idle.take(AUDIT_ID_LIMIT).joinToString(",") { it.id.toString() }}")
                }
                append("\n")
            }
            append("清单只列前 $AUDIT_ID_LIMIT 个 id；完整清单用 list 翻页核对。\n")
            append("处置建议：确认没用的用 delete 点名删；想留到期自动失效的用 expire 设过期；")
            append("重复候选用 dedupe 查。")
        }.trimEnd())
    }

    // ---------------------------------------------------------------- expire

    /**
     * 按 id 批量设置 / 取消过期时间。
     *
     * 与 `prune` 的区别：expire 不改变可用性，只是给条目定一个「到期后召回自动跳过」的时间点
     * （召回侧 [MemorySelector] 已按 expiresAt 过滤）。适合「这条可能还有用，但别再永久占位」。
     *
     * `clear=true` 取消过期（写 0），与 `days` 互斥且必须二选一——两个都不给会让调用语义含糊
     * （是「设为立即过期」还是「取消」？），宁可报错。
     *
     * 只动本助手可见池内的 id，与 delete 同口径：否则会把别的助手的记忆设成过期。
     */
    private suspend fun expire(args: JsonObject): ToolResult {
        val ids = idsArg(args)
        if (ids.isEmpty()) return ToolResult.error("expire 必须显式给出 ids（逗号分隔或 JSON 数组）")
        if (ids.size > MAX_HARD_DELETE) {
            return ToolResult.error("单次最多处理 $MAX_HARD_DELETE 条，本次给了 ${ids.size} 条；请分批处理")
        }
        val clear = isTrue(args.stringArg("clear"))
        val days = positiveIntArg(args, "days")
        if (clear && days != null) {
            return ToolResult.error("clear 与 days 不能同时给：clear=true 是取消过期，days 是设置过期")
        }
        if (!clear && days == null) {
            return ToolResult.error("expire 需要 days（多少天后过期）或 clear=true（取消过期）")
        }
        if (days != null && days > MAX_EXPIRE_DAYS) {
            return ToolResult.error("days 超出上限（最多 $MAX_EXPIRE_DAYS 天）")
        }
        val expiresAt = if (clear) {
            0L
        } else {
            System.currentTimeMillis() + requireNotNull(days).toLong() * 86_400_000L
        }

        val pool = visiblePool()
        val targets = pool.filter { it.id in ids }
        val missing = ids - targets.map { it.id }.toSet()
        if (targets.isEmpty()) {
            return ToolResult.error("未找到可处理的记忆：${ids.joinToString(",")}（可能已删除或属于其它助手）")
        }
        val ok = runCatchingCancellable { repository.setExpiresAt(targets.map { it.id }, expiresAt) }.isSuccess
        if (!ok) return ToolResult.error("设置过期时间失败，未改动任何条目")
        return ToolResult.ok(buildString {
            if (clear) {
                append("已取消 ${targets.size} 条记忆的过期时间（恢复永不过期）：\n")
            } else {
                append("已设置 ${targets.size} 条记忆在 $days 天后过期（到期后召回自动跳过，可再 clear 取消）：\n")
            }
            targets.take(PREVIEW_LIMIT).forEach { m ->
                append("• [${m.id}] ${m.category} — ${m.content.replace('\n', ' ').take(50)}\n")
            }
            if (targets.size > PREVIEW_LIMIT) append("…（共 ${targets.size} 条）\n")
            if (missing.isNotEmpty()) {
                append("未找到 ${missing.size} 条：${missing.joinToString(",")}（可能已删除或属于其它助手）")
            }
        }.trimEnd())
    }

    /** expire 的确认预览：让用户在放行前看清会动哪些条目、设成什么时间。 */
    private suspend fun previewExpire(args: JsonObject): String? {
        val ids = idsArg(args)
        if (ids.isEmpty()) return null
        val clear = isTrue(args.stringArg("clear"))
        val days = positiveIntArg(args, "days")
        if (!clear && (days == null || days > MAX_EXPIRE_DAYS)) return null
        val targets = visiblePool().filter { it.id in ids }
        if (targets.isEmpty()) return "没有匹配的记忆，不会改动任何内容。"
        return buildString {
            if (clear) {
                append("将取消 ${targets.size} 条记忆的过期时间（恢复永不过期）：\n")
            } else {
                append("将设置 ${targets.size} 条记忆在 $days 天后过期（不会删除，到期后召回跳过）：\n")
            }
            targets.take(PREVIEW_LIMIT).forEach { m ->
                append("• [${m.id}] ${m.category}")
                if (m.pinned) append(" 置顶")
                if (m.expiresAt != null && m.expiresAt > 0L) append(" 现过期于${formatDay(m.expiresAt)}")
                append(" — ${m.content.replace('\n', ' ').take(50)}\n")
            }
            if (targets.size > PREVIEW_LIMIT) append("…（共 ${targets.size} 条）")
        }.trimEnd()
    }

    // ---------------------------------------------------------------- dedupe

    /**
     * 找重复候选：只报告，不删除。
     *
     * 判据复用写入侧同一个 [isSameMemory]（归一化相等，或短句被长句完整包含且 ≥ 8 字），
     * 所以「dedupe 报出来的」就是「add/upsert 本来会拦下的」——两边不会互相矛盾。
     *
     * 为什么不自动删：重复里哪条该留是语义判断（可能一条信息更全、一条更新），
     * 工具代劳容易删掉信息更全的那条。报告 id 让调用方自己用 delete 定夺。
     *
     * 只比「有效」条目：已停用/被取代的本就不参与召回，把它们报成重复是噪音。
     * 复杂度 O(n²)：库上千条时约百万次字符串比较，单次工具调用可接受；
     * 真到万级再考虑按 normalized 建桶。
     */
    private suspend fun dedupe(args: JsonObject): ToolResult {
        val maxGroups = ((args["max_groups"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 30)
            .coerceIn(1, MAX_DEDUPE_GROUPS)
        val live = visiblePool().filter { it.enabled && it.supersededBy == null }
        if (live.size < 2) return ToolResult.ok("(有效记忆不足 2 条，无需查重)")

        val used = mutableSetOf<Long>()
        val groups = mutableListOf<List<MemoryEntity>>()
        // 按 id 升序做主序，保证同样的库每次跑出来的分组与主条目稳定（便于复现与对比）。
        live.sortedBy { it.id }.forEach { a ->
            if (a.id in used) return@forEach
            val group = live.filter { b -> b.id != a.id && b.id !in used && isSameMemory(a.content, b.content) }
            if (group.isNotEmpty()) {
                val members = (listOf(a) + group).sortedBy { it.id }
                used += members.map { it.id }
                groups += members
            }
        }
        if (groups.isEmpty()) return ToolResult.ok("未发现重复候选（按归一化相等 / 短句被长句包含判据，共比对 ${live.size} 条）")
        val shown = groups.take(maxGroups)
        return ToolResult.ok(buildString {
            append("发现 ${groups.size} 组重复候选，共涉及 ${groups.sumOf { it.size }} 条（仅报告，未删除）：\n")
            shown.forEachIndexed { index, group ->
                append("第 ${index + 1} 组（${group.size} 条）：")
                append(group.joinToString("、") { "[${it.id}]" })
                append("\n")
                group.forEach { m ->
                    append("  [${m.id}] ${m.category} 置信${m.confidence} 用${m.useCount}次")
                    append(" — ${m.content.replace('\n', ' ').take(70)}\n")
                }
            }
            if (groups.size > shown.size) append("…（还有 ${groups.size - shown.size} 组未显示，可调大 max_groups）\n")
            append("处置：每组通常保留信息最全或最常用的一条，其余用 delete 指定 id 删除；")
            append("只想先让它不再生效可用 remove 停用。")
        }.trimEnd())
    }

    // ---------------------------------------------------------------- stats

    private suspend fun stats(): ToolResult {
        val all = visiblePool()
        if (all.isEmpty()) return ToolResult.ok("(暂无记忆)")
        val items = all.filter { it.enabled && it.supersededBy == null && !isExpired(it) }
        val disabled = all.count { !it.enabled }
        val expired = all.count { isExpired(it) }
        val byCategory = items.groupingBy { it.category }.eachCount()
        val pinned = items.count { it.pinned }
        val lowConfidence = items.count { it.confidence < 40 }
        val stale = items.count { it.updatedAt < System.currentTimeMillis() - 90L * 86_400_000 }
        return ToolResult.ok(buildString {
            append("有效 ${items.size} 条（置顶 $pinned，低置信 $lowConfidence，超过 90 天未更新 $stale）\n")
            if (disabled > 0 || expired > 0) {
                append("已停用 $disabled 条、已过期 $expired 条（含已停用），可用 delete 或 prune(hard=true) 彻底清除\n")
            }
            byCategory.toList().sortedByDescending { it.second }.forEach { (cat, n) ->
                append("• $cat：$n 条\n")
            }
            append("整理建议：prune 默认只停用、可恢复；确认要真删时用 delete 指定 id，或 prune(hard=true) 按条件清理。")
        }.trimEnd())
    }

    // ---------------------------------------------------------------- prune

    /**
     * 批量整理。
     *
     * 两种用法：
     * - 显式给 `ids`：只处理这些；
     * - 给 `category` 和/或 `max_age_days`：按条件筛选。
     *
     * 必须至少给一个条件——否则一次误调用就能把整个记忆库清空。
     *
     * [hard] 为 true 时物理删除（不可恢复，候选池扩到含已停用/已过期/已被取代的条目），
     * 否则软失效 [MemoryRepository.disable]。
     *
     * 置顶：软停用仍跳过（整理不该顺手动用户标记的重要条目）；硬删除不跳过——
     * 1.23.47 用户明确允许删置顶，确认浮层会把置顶标记一并列出来。
     */
    private suspend fun prune(args: JsonObject): ToolResult {
        val ids = idsArg(args)
        val category = args.stringArg("category").trim()
        val hard = isTrue(args.stringArg("hard"))
        val maxAgeRaw = args.stringArg("max_age_days").trim()
        val maxAgeDays = if (maxAgeRaw.isEmpty()) {
            null
        } else {
            maxAgeRaw.toIntOrNull() ?: return ToolResult.error("max_age_days 不是有效整数：$maxAgeRaw")
        }
        if (ids.isEmpty() && category.isEmpty() && maxAgeDays == null) {
            return ToolResult.error("prune 至少要给 ids，或 category / max_age_days 作为筛选条件（防止误清空）")
        }
        // 0/负数会让 `updatedAt < now - 0` 命中几乎全部条目，等于绕过「至少一个条件」的护栏
        if (maxAgeDays != null && maxAgeDays < 1) {
            return ToolResult.error(
                "max_age_days 必须 ≥ 1：$maxAgeDays 会把几乎所有记忆一次" + if (hard) "删除" else "停用"
            )
        }

        // 硬删除要能顺带清掉「先停用、再清理」留下的行，候选池必须含已停用/已过期。
        val pid = persona()
        val pool = if (hard) visiblePool() else repository.enabledFor(pid, personaMemoryMode(pid))
        val candidates = pool.filter { m ->
            when {
                ids.isNotEmpty() -> m.id in ids
                else -> (category.isEmpty() || m.category == category) &&
                    (maxAgeDays == null || m.updatedAt < System.currentTimeMillis() - maxAgeDays * 86_400_000L)
            }
        }
        val skippedPinned = if (hard) 0 else candidates.count { it.pinned }
        val targets = if (hard) candidates else candidates.filter { !it.pinned }
        if (targets.isEmpty()) {
            val hint = if (hard) "没有可删除的条目" else "没有可停用的条目"
            return ToolResult.ok("$hint（候选 ${candidates.size} 条，其中置顶 $skippedPinned 条已跳过）")
        }

        var done = 0
        val failed = mutableListOf<Long>()
        targets.forEach { m ->
            val ok = com.mobileagent.util.runCatchingCancellable {
                if (hard) {
                    repository.delete(m.id)
                    true
                } else {
                    repository.disable(m.id)
                }
            }.getOrDefault(false)
            if (ok) done++ else failed += m.id
        }
        return ToolResult.ok(buildString {
            if (hard) append("已彻底删除 $done 条记忆（不可恢复）：\n")
            else append("已停用 $done 条记忆（软失效，可在记忆页恢复）：\n")
            targets.take(50).forEach { m ->
                append("• [${m.id}] ${m.category}")
                if (hard && m.pinned) append(" 置顶")
                append(" — ${m.content.replace('\n', ' ').take(60)}\n")
            }
            if (targets.size > 50) append("…（共 ${targets.size} 条）\n")
            if (skippedPinned > 0) append("跳过置顶 $skippedPinned 条（软停用不参与整理；要删它们请用 delete 或 hard=true）。\n")
            if (failed.isNotEmpty()) append("失败 ${failed.size} 条：${failed.joinToString(",")}")
        }.trimEnd())
    }

    // ---------------------------------------------------------------- delete

    /**
     * 按 id 物理删除（不可恢复）。
     *
     * 只接受显式 ids：条件删一批走 `prune(hard=true)`，不给「按条件清空」再开一个入口。
     * 置顶可删（1.23.47 用户明确允许），但返回里标出来，便于事后核对。
     */
    private suspend fun delete(args: JsonObject): ToolResult {
        val ids = idsArg(args)
        if (ids.isEmpty()) {
            return ToolResult.error("delete 必须显式给出 ids（要按条件删一批请用 prune + hard=true）")
        }
        if (ids.size > MAX_HARD_DELETE) {
            return ToolResult.error(
                "单次最多删除 $MAX_HARD_DELETE 条，本次给了 ${ids.size} 条；请分批删除或改用 prune(hard=true)"
            )
        }
        val targets = resolveHardTargets(ids, category = "", maxAgeDays = null)
        val missing = ids - targets.map { it.id }.toSet()
        if (targets.isEmpty()) {
            return ToolResult.error(
                "未找到可删除的记忆：${ids.joinToString(",")}（可能已被删除或属于其它助手）"
            )
        }
        val pinned = targets.count { it.pinned }
        var done = 0
        val failed = mutableListOf<Long>()
        targets.forEach { m ->
            val ok = runCatchingCancellable {
                repository.delete(m.id)
                true
            }.getOrDefault(false)
            if (ok) done++ else failed += m.id
        }
        return ToolResult.ok(buildString {
            append("已彻底删除 $done 条记忆（不可恢复）：\n")
            targets.take(MAX_HARD_DELETE).forEach { m ->
                append("• [${m.id}] ${m.category}")
                if (m.pinned) append(" 置顶")
                if (!m.enabled) append(" 已停用")
                append(" — ${m.content.replace('\n', ' ').take(60)}\n")
            }
            if (pinned > 0) append("其中置顶 $pinned 条。\n")
            if (missing.isNotEmpty()) {
                append("未找到 ${missing.size} 条：${missing.joinToString(",")}（可能已被删除或属于其它助手）\n")
            }
            if (failed.isNotEmpty()) append("失败 ${failed.size} 条：${failed.joinToString(",")}")
        }.trimEnd())
    }

    /**
     * 本助手可见的全部记忆（全局 + 本助手），含已停用、已过期、已被取代的条目。
     *
     * 与 [MemoryRepository.enabledFor] 的归属口径一致，区别只是不过滤状态——
     * 物理删除要能清掉「先停用后清理」留下的行，否则用户永远删不干净。
     */
    private suspend fun visiblePool(): List<MemoryEntity> {
        val pid = persona()
        return when (personaMemoryMode(pid)) {
            PERSONA_MEMORY_OFF -> emptyList()
            PERSONA_MEMORY_GLOBAL_ONLY -> repository.observeAll().first().filter { it.personaId == null }
            else -> repository.observeAll().first().filter { it.personaId == null || it.personaId == pid }
        }
    }

    /** 物理删除的待删集合：id 优先，否则按 category / max_age_days 过滤。 */
    private suspend fun resolveHardTargets(
        ids: Set<Long>,
        category: String,
        maxAgeDays: Int?,
    ): List<MemoryEntity> {
        val now = System.currentTimeMillis()
        return visiblePool().filter { m ->
            when {
                ids.isNotEmpty() -> m.id in ids
                else -> (category.isEmpty() || m.category == category) &&
                    (maxAgeDays == null || m.updatedAt < now - maxAgeDays * 86_400_000L)
            }
        }
    }

    /** 过期判定与召回侧一致：expiresAt 为 null / ≤ 0 表示永不过期。 */
    private fun isExpired(memory: MemoryEntity): Boolean {
        val at = memory.expiresAt ?: return false
        return at > 0L && at <= System.currentTimeMillis()
    }

    private fun isTrue(raw: String): Boolean = raw.equals("true", ignoreCase = true)

    /**
     * 读取可选的正整数参数：缺省 / 空串返回 null，给了但 ≤ 0 或非数字也返回 null。
     *
     * 「给了非法值」与「没给」都归 null，由调用方按自身语义决定报错文案
     * （expire 要求必给其一，audit 的 days 是可选项），不在解析层硬编码错误信息。
     */
    private fun positiveIntArg(args: JsonObject, key: String): Int? {
        val raw = args.stringArg(key).trim()
        if (raw.isEmpty()) return null
        val value = raw.toIntOrNull() ?: return null
        return if (value >= 1) value else null
    }

    /**
     * `ids` 参数的安全解析。
     *
     * schema 声明的是 string，但模型经常按直觉传 JSON 数组（`[1,2]`）。
     * 直接走 [stringArg] 会在 `jsonPrimitive` 上抛 IllegalArgumentException——
     * 确认弹窗已经放行，invoke 才失败，用户白点一次「允许」。
     */
    private fun idsArg(args: JsonObject): Set<Long> {
        val element = args["ids"] ?: return emptySet()
        return when (element) {
            is JsonArray -> element.mapNotNull { item ->
                (item as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            }.toSet()
            is JsonPrimitive -> parseIds(element.content)
            else -> emptySet()
        }
    }

    private fun parseIds(raw: String): Set<Long> {
        val text = raw.trim()
        if (text.isEmpty()) return emptySet()
        val array = runCatching { Json.parseToJsonElement(text).jsonArray }.getOrNull()
        if (array != null) {
            return array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() }.toSet()
        }
        return text.split(',', '，', ' ')
            .mapNotNull { it.trim().toLongOrNull() }
            .toSet()
    }

    private fun formatDay(epochMs: Long): String {
        if (epochMs <= 0) return "?"
        val days = (System.currentTimeMillis() - epochMs) / 86_400_000L
        return if (days <= 0) "今天" else "${days}天前"
    }

    companion object {
        /** 单次物理删除上限：够整理一轮，又不至于一次误判清空整个记忆库。 */
        const val MAX_HARD_DELETE = 50

        /** 确认浮层里最多列多少条，避免预览把浮层撑爆。 */
        private const val PREVIEW_LIMIT = 20

        /** list 单页上限：放宽到可一次覆盖大型记忆库，配合 offset 遍历。 */
        const val MAX_LIST_LIMIT = 1000

        /** export 默认落点：工作区根下的文件名，可被 read_file 读取。 */
        const val DEFAULT_EXPORT_PATH = "memory-export.json"

        /** audit 每类最多列多少个 id：够定位，又不至于把工具结果撑爆上下文。 */
        const val AUDIT_ID_LIMIT = 40

        /** dedupe 单次最多返回多少组，避免大库一次刷屏。 */
        const val MAX_DEDUPE_GROUPS = 200

        /** expire 允许的最大天数上限（100 年），防止极端大数生成异常时间戳。 */
        const val MAX_EXPIRE_DAYS = 36_500

        /** 导出用 JSON：prettyPrint 让备份文件可读、可 diff；忽略未知键以兼容未来字段。 */
        private val EXPORT_JSON = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
        }
    }
}
