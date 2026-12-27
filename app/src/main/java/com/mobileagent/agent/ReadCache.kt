package com.mobileagent.agent

/**
 * 一次任务内的「已下发只读结果」登记表。
 *
 * 目的不是省 IO（本地读文件很便宜），而是省上下文：模型经常把同一个文件读两三遍，
 * 每次全文都进历史，几十 KB 的内容重复占预算，还会把更早的关键信息挤出窗口。
 *
 * 规则（与 [readCacheKey] / [invalidatedByWrite] 配套）：
 * - 只跟 [readCacheKey] 认定的只读调用（read_file / search / skill 的 load）打交道；
 * - 写类调用命中路径时作废对应读键，防止模型读到写之前的旧内容；
 * - 作废范围按「路径前缀 + 同工具」保守匹配，认不出就全清（宁可多读一次）；
 * - 键的第 [1] 段对 skill 来说是**技能名**而非路径，[invalidatedByWrite] 认不出，
 *   覆盖导入技能后由调用方显式调 [invalidateSkill]。
 *
 * 注意：缓存命中时回的是占位文本而不是全文，所以 [repeatedReadNotice] 给出的
 * 「怎么拿到被省略的内容」必须是**真的能执行**的指引，否则模型会原地重试死循环。
 *
 * 本质是个带失效语义的 Set，抽成类是为了能单测。
 */
internal class ReadCache {

    // 并行分支（只读工具并发）会同时 mark，所有访问必须同步
    private val keys = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** 该次读是否已经下发过全文。 */
    fun alreadyDelivered(toolName: String, args: kotlinx.serialization.json.JsonObject): Boolean {
        val key = readCacheKey(toolName, args) ?: return false
        return key in keys
    }

    /** 登记一次已下发全文的读取。 */
    fun markDelivered(toolName: String, args: kotlinx.serialization.json.JsonObject) {
        readCacheKey(toolName, args)?.let { keys += it }
    }

    /**
     * 写操作后作废相关读缓存。
     *
     * @return 实际作废的键数（0 表示这次写没影响任何已缓存读；路径认不出则全清）
     */
    fun invalidateByWrite(toolName: String, args: kotlinx.serialization.json.JsonObject): Int {
        if (toolName in ToolReadOnlyPolicy.READ_ONLY_TOOLS) return 0
        val rawPath = invalidatedByWrite(toolName, args)
        // removeAll{谓词} 会迭代 backing set：Collections.synchronizedSet 不同步这个默认实现
        // （JDK-8262933），必须自己拿同一把锁（wrapper 自身）抱住，否则与并行分支的 += 竞争 → CME
        synchronized(keys) {
            if (rawPath == null) {
                // 非只读工具（如 run_shell / unzip / delete_dir 等）或写工具路径缺失时，保守全清。
                val before = keys.size
                keys.clear()
                return before
            }
            val path = normalizeCachePath(rawPath)
            val before = keys.size
            keys.removeAll { key ->
                // 键格式：工具名 ␟ 路径 ␟ 参数指纹。只比第 [1] 段——
                // 早先用 substringAfter(':') 在路径含 ':' 或键里带行段后会整体错位。
                val parts = key.split(READ_CACHE_KEY_SEP)
                val tool = parts.getOrNull(0)
                val cachedPath = parts.getOrNull(1)
                // search 是全域查询（path 可缺省，也可能是根目录），任何写都可能让它过期：无条件作废
                if (tool == "search") return@removeAll true
                // 认不出路径就全清（宁可多读一次）
                if (cachedPath == null) return@removeAll true
                val normCached = normalizeCachePath(cachedPath)
                (path == "/" && normCached.startsWith("/")) || normCached == path || normCached.startsWith("$path/")
            }
            return before - keys.size
        }
    }

    private fun normalizeCachePath(raw: String): String {
        var s = raw.trim().replace(MULTI_SLASH_REGEX, "/")
        while (s.startsWith("./")) s = s.removePrefix("./")
        if (s.length > 1 && s.endsWith("/")) s = s.trimEnd('/')
        return s.ifEmpty { "/" }
    }

    /**
     * 技能被覆盖导入后作废技能正文本缓存。
     *
     * 为什么不走 [invalidateByWrite]：那里按「键的第 [1] 段是路径」匹配，而 skill 键的
     * 第 [1] 段是技能名，两者语义不同；且 `install_skill` 的参数里根本没有技能名
     * （名字要解析正文才知道），无法构造路径匹配。所以整类清掉——技能正文本就体量小、
     * 重读一次代价远低于读到旧正文。
     *
     * @return 实际作废的键数
     */
    fun invalidateSkill(): Int {
        // 与 invalidateByWrite 同理：removeAll{谓词} 会迭代 backing set，
        // synchronizedSet 不同步这个默认实现（JDK-8262933），必须自己拿同一把锁抱住
        synchronized(keys) {
            val before = keys.size
            keys.removeAll { key -> key.split(READ_CACHE_KEY_SEP).firstOrNull() == "skill" }
            return before - keys.size
        }
    }

    fun size(): Int = keys.size

    fun clear() = keys.clear()

    private companion object {
        val MULTI_SLASH_REGEX = Regex("/{2,}")
    }
}

/**
 * 重复读取时回给模型的占位文本。
 *
 * 必须明确说出「内容已在上面」，否则模型会以为读取失败而重试。
 * 更要紧的是「怎么拿到被省略的内容」必须**真能执行**：早先这里写的是
 * 「请直接重新 <tool> 该路径读取确认」，但同参重读仍然命中缓存、仍然返回本占位，
 * 模型会原地重试到把轮次耗光。所以按工具分别给真正能绕开缓存的参数。
 */
internal fun repeatedReadNotice(toolName: String, target: String): String =
    "（$toolName 已下发过 $target，本次未重复下发全文：内容见本会话上方同一次调用的结果。" +
        "若上方已被裁剪或压缩省略，可按工具换个参数重新取：" +
        "read_file 换 startLine/endLine 分段；search 换 query 或 max_results；" +
        "skill 换 offset 续读下一段。写操作会自动使本缓存失效。）"
