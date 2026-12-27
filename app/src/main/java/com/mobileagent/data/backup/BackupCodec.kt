package com.mobileagent.data.backup

import com.mobileagent.model.DeviceScriptEntity
import com.mobileagent.model.FavoriteEntity
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.ScheduledRunEntity
import com.mobileagent.model.ScheduledTaskEntity
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.TokenStatArchiveEntity
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.TodoEntity
import com.mobileagent.model.ToolCallEntity
import kotlinx.serialization.Serializable
import com.mobileagent.util.AppLog
import com.mobileagent.util.WireJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 备份文件内容。`preferences` 是 DataStore 原始键值；导出时经 [BackupSecrets] 脱敏。 */
@Serializable
data class BackupPayload(
    val version: Int = BackupCodec.BACKUP_VERSION,
    val exportedAt: Long = 0L,
    val preferences: Map<String, String> = emptyMap(),
    val sessions: List<SessionEntity> = emptyList(),
    val messages: List<MessageEntity> = emptyList(),
    val personas: List<PersonaEntity> = emptyList(),
    val memories: List<MemoryEntity> = emptyList(),
    val scheduledTasks: List<ScheduledTaskEntity> = emptyList(),
    /**
     * 定时任务执行历史（WP-3.3）。默认空列表：老备份没有该字段也能恢复（BACKUP_VERSION 不变）。
     * taskId 无外键，恢复时即使对应任务不在也不能让整份备份失效。
     */
    val scheduledRuns: List<ScheduledRunEntity> = emptyList(),
    val favorites: List<FavoriteEntity> = emptyList(),
    val todos: List<TodoEntity> = emptyList(),
    val deviceScripts: List<DeviceScriptEntity> = emptyList(),
    /** 工具调用记录（靠 messageId 关联，需在 messages 之后回写）。 */
    val toolCalls: List<ToolCallEntity> = emptyList(),
    /**
     * token 统计调用记录（派生数据；默认不进备份，见 [BackupCodec.INCLUDE_TOKEN_STATS]）。
     * 老备份没有这个字段，反序列化时按空列表处理，不会让老备份恢复失败。
     */
    val tokenStats: List<TokenStatEntity> = emptyList(),
    /** 已删除调用记录的历史累计存档（同上，默认不进备份）。 */
    val tokenStatsArchive: List<TokenStatArchiveEntity> = emptyList(),
    /** 扩展配置原始快照（MCP/Skill/插件；可能含鉴权头等敏感信息）。 */
    val extensions: Map<String, String> = emptyMap()
)

object BackupCodec {

    const val BACKUP_VERSION = 1

    /**
     * 统计记录是否进备份。默认关：统计是派生数据，丢了不影响功能，而全量导出会让备份体积
     * 随使用时间无限增长（每次调用一行）。导出路径上按 [TOKEN_STATS_RETENTION_DAYS] 截断。
     */
    const val INCLUDE_TOKEN_STATS = false

    /** 统计记录只备份最近这么多天（导出时按 createdAt 过滤）。 */
    const val TOKEN_STATS_RETENTION_DAYS = 90

    private val DAY_MS = 24L * 60 * 60 * 1000

    /**
     * 统计记录的备份保留窗口起点（毫秒时间戳）。
     * 纯函数便于单测：调用方拿它过滤 [BackupPayload.tokenStats]。
     */
    fun tokenStatsRetentionStart(now: Long, days: Int = TOKEN_STATS_RETENTION_DAYS): Long =
        now - days * DAY_MS

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val compactJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    fun encode(payload: BackupPayload): String =
        json.encodeToString(BackupPayload.serializer(), payload)

    fun encodeCompactBytes(payload: BackupPayload): ByteArray {
        val baos = java.io.ByteArrayOutputStream()
        encodeToStream(payload, baos)
        return baos.toByteArray()
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    fun encodeToStream(payload: BackupPayload, output: java.io.OutputStream) {
        compactJson.encodeToStream(BackupPayload.serializer(), payload, output)
    }

    /** 解析备份；格式错误、版本不匹配或关键关联损坏时返回 null。 */
    fun decode(raw: String): BackupPayload? = runCatching {
        json.decodeFromString(BackupPayload.serializer(), raw).takeIf {
            it.version == BACKUP_VERSION && isStructurallyValid(it)
        }
    }.getOrNull()

    /** 流式解析明文备份，避免同时在堆上保留整份 ByteArray 与整份 String。 */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    fun decodeFromStream(input: java.io.InputStream): BackupPayload? = runCatching {
        json.decodeFromStream(BackupPayload.serializer(), input).takeIf {
            it.version == BACKUP_VERSION && isStructurallyValid(it)
        }
    }.getOrNull()

    /**
     * 在触碰现有数据库前做轻量完整性检查。
     * Room 的 messages.sessionId 有级联外键；若备份里缺少父会话，恢复事务会失败。
     * 提前拒绝重复/非法主键和孤儿消息，避免走到清表阶段才发现备份损坏。
     */
    internal fun isStructurallyValid(payload: BackupPayload): Boolean {
        fun validUniqueIds(ids: Iterable<Long>): Boolean {
            val seen = HashSet<Long>()
            for (id in ids) {
                if (id < 0L) return false
                if (id > 0L && !seen.add(id)) return false
            }
            return true
        }
        val sessionIds = HashSet<Long>(payload.sessions.size)
        for (session in payload.sessions) {
            if (session.id <= 0L || !sessionIds.add(session.id)) return false
        }
        val messageIds = HashSet<Long>(payload.messages.size)
        for (message in payload.messages) {
            if (message.id <= 0L || !messageIds.add(message.id)) return false
            if (message.sessionId !in sessionIds) return false
        }
        return validUniqueIds(payload.personas.map { it.id }) &&
            validUniqueIds(payload.memories.map { it.id }) &&
            validUniqueIds(payload.scheduledTasks.map { it.id }) &&
            validUniqueIds(payload.scheduledRuns.map { it.id }) &&
            validUniqueIds(payload.favorites.map { it.id }) &&
            validUniqueIds(payload.todos.map { it.id }) &&
            validUniqueIds(payload.deviceScripts.map { it.id }) &&
            validUniqueIds(payload.toolCalls.map { it.id }) &&
            validUniqueIds(payload.tokenStats.map { it.id })
    }
}

/**
 * 备份里的密钥脱敏。
 *
 * 备份文件落在用户可选的任意位置（Download / 网盘 / 聊天软件转发），
 * 之前 API Key、GitHub token、供应商列表里的各家 Key、MCP/插件的鉴权头
 * 全是明文，随手转发一份备份就等于把全部凭据交出去。
 *
 * 策略是「结构保留、密文抹掉」：键还在、其余字段照旧，只把敏感值换成 [MASK]，
 * 这样恢复时能知道「这里原本有密钥但没备份下来」，界面也能提示用户重填。
 * 恢复时把 [MASK] 当空值处理，绝不写回成字面量，否则用户会以为已恢复。
 *
 * 纯函数，便于单测。
 */
internal object BackupSecrets {

    /**
     * 占位符。刻意用不可能出现在真实 Key 里的形式，便于恢复时精确识别。
     *
     * 用 Unicode 私用区字符而非 `\u0000`：NUL 是控制字符，`encodeToString` 会把它转义成
     * 字面量 `\u0000` 写进备份文件，导致「占位符在文件里查找得到」这类判断失真。
     */
    const val MASK = "\uE000REDACTED\uE000"

    /** 整条值都敏感的偏好键（值直接替换为 [MASK]）。 */
    private val SECRET_KEYS = setOf(
        "api_key",
        "github_token",
        "github_client_id"
    )

    /** 值里嵌着密钥的偏好键：JSON 结构要保留，只替换其中的敏感字段。 */
    private const val KEY_PROVIDER_CONFIGS = "provider_configs"
    private const val KEY_API_KEY_POOLS = "api_key_pools"
    private const val KEY_EXTRA_HEADERS = "extra_headers"

    /**
     * 偏好表脱敏。
     *
     * fail-closed（1.23.13）：含密钥的 JSON 值解析失败时，**这个键不进备份**，而不是原样返回。
     * 恢复偏好时「未包含的键保持原样」（见 SettingsStore.restorePreferences），丢键不会清空用户现有配置；
     * 返回空数组则会在恢复时把现有供应商配置覆盖成空，所以不能用。
     */
    fun redactPreferences(prefs: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((key, encoded) in prefs) {
            val redacted: String? = when (key) {
                in SECRET_KEYS -> maskPrefValue(encoded)
                KEY_EXTRA_HEADERS -> maskPrefValue(encoded)
                KEY_PROVIDER_CONFIGS -> redactProviderConfigs(encoded)
                KEY_API_KEY_POOLS -> redactApiKeyPools(encoded)
                else -> encoded
            }
            if (redacted != null) out[key] = redacted else logDropped(key)
        }
        return out
    }

    /** 恢复偏好表：把 [MASK] 换成空串（保留键的类型前缀）。 */
    fun unredactPreferences(prefs: Map<String, String>): Map<String, String> =
        prefs.mapValues { (key, encoded) ->
            when (key) {
                KEY_PROVIDER_CONFIGS -> unredactProviderConfigs(encoded)
                KEY_API_KEY_POOLS -> unredactApiKeyPools(encoded)
                else -> unmaskPrefValue(encoded)
            }
        }

    /**
     * 扩展快照（MCP / 插件）脱敏：只动 headers 字段。解析失败同样丢键（fail-closed）；
     * [com.mobileagent.data.prefs.ExtensionStore.restore] 对缺失的键不动。
     */
    fun redactExtensions(snapshot: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((key, encoded) in snapshot) {
            val redacted: String? = when (key) {
                "mcp_servers" -> redactJsonArrayHeaders(encoded)
                "plugins" -> redactPluginExtensions(encoded)
                else -> encoded
            }
            if (redacted != null) out[key] = redacted else logDropped(key)
        }
        return out
    }

    /** 只记键名，不记值。 */
    private fun logDropped(key: String) {
        AppLog.info("backup", "备份脱敏：$key 无法解析，已从备份中省略（不写入未脱敏内容）")
    }

    fun unredactExtensions(snapshot: Map<String, String>): Map<String, String> =
        snapshot.mapValues { (key, encoded) ->
            when (key) {
                "mcp_servers" -> unredactJsonArrayHeaders(encoded)
                "plugins" -> unredactPluginExtensions(encoded)
                else -> encoded
            }
        }

    /**
     * 安全收口：恢复外部备份中的扩展配置时：
     * 1) `mcp_servers` 中 `transport == "stdio"` 强制停用，防止恢复后模型调用即执行任意 shell 命令；
     * 2) `plugins` 中非声明式（JS/动态）插件强制置 `trusted = false, enabled = false`，
     *    且当提供 [allowedPluginsRoot] 时拒绝指向插件根目录之外的 `dir`（清空并停用）。
     */
    internal fun sanitizeRestoredExtensions(
        snapshot: Map<String, String>,
        allowedPluginsRoot: java.io.File? = null
    ): Map<String, String> {
        val rootPrefix = allowedPluginsRoot?.let {
            runCatching { it.canonicalPath }.getOrNull()
                ?.trimEnd(java.io.File.separatorChar)
                ?.plus(java.io.File.separatorChar)
        }
        return snapshot.mapValues { (key, encoded) ->
            when (key) {
                "mcp_servers" -> rewritePrefJsonArray(encoded) { obj ->
                    val transport = obj["transport"]?.jsonText()?.trim()?.lowercase().orEmpty()
                    if (transport == "stdio") {
                        JsonObject(obj + mapOf("enabled" to JsonPrimitive(false)))
                    } else {
                        obj
                    }
                }
                "plugins" -> rewritePrefJsonArray(encoded) { obj ->
                    val updates = LinkedHashMap<String, JsonElement>()
                    val manifest = obj["manifest"] as? JsonObject
                    val kind = manifest?.get("kind")?.jsonText()?.trim()?.lowercase().orEmpty()
                    if (kind != "declarative") {
                        updates["trusted"] = JsonPrimitive(false)
                        updates["enabled"] = JsonPrimitive(false)
                    }
                    val dir = obj["dir"]?.jsonText()?.trim().orEmpty()
                    if (dir.isNotEmpty() && rootPrefix != null) {
                        val canon = runCatching { java.io.File(dir).canonicalPath }.getOrNull()
                        if (canon == null || !canon.startsWith(rootPrefix)) {
                            updates["dir"] = JsonPrimitive("")
                            updates["trusted"] = JsonPrimitive(false)
                            updates["enabled"] = JsonPrimitive(false)
                        }
                    }
                    if (updates.isNotEmpty()) JsonObject(obj + updates) else obj
                }
                else -> encoded
            }
        }
    }

    /** `s:xxx` 这类带类型前缀的偏好值：非空才遮。 */
    private fun maskPrefValue(encoded: String): String {
        if (encoded.length <= 2) return encoded
        val body = encoded.drop(2)
        if (body.isBlank()) return encoded
        return encoded.take(2) + MASK
    }

    private fun unmaskPrefValue(encoded: String): String =
        if (encoded.drop(2) == MASK) encoded.take(2) else encoded

    /**
     * provider_configs 是字符串偏好，备份里形如 `s:[{...}]`。
     * 1.23.13 之前这里直接解析整串，`s:` 前缀让解析必败、再被 fail-open 原样返回，脱敏对真实数据从未生效。
     */
    private fun redactProviderConfigs(encoded: String): String? = redactPrefJsonArray(encoded) { obj ->
        val updates = LinkedHashMap<String, JsonElement>()
        if (obj["apiKey"]?.jsonText()?.isNotBlank() == true) {
            updates["apiKey"] = JsonPrimitive(MASK)
        }
        if (obj["extraHeaders"]?.jsonText()?.isNotBlank() == true) {
            updates["extraHeaders"] = JsonPrimitive(MASK)
        }
        if (updates.isNotEmpty()) JsonObject(obj + updates) else obj
    }

    private fun unredactProviderConfigs(encoded: String): String = rewritePrefJsonArray(encoded) { obj ->
        val updates = LinkedHashMap<String, JsonElement>()
        if (obj["apiKey"]?.jsonText() == MASK) {
            updates["apiKey"] = JsonPrimitive("")
        }
        if (obj["extraHeaders"]?.jsonText() == MASK) {
            updates["extraHeaders"] = JsonPrimitive("")
        }
        if (updates.isNotEmpty()) JsonObject(obj + updates) else obj
    }

    /** 恢复外部备份时剥离高危安全偏好，防止不可信备份静默放宽命令白名单/确认闸/明文域名。 */
    private val RESTORE_BLOCKED_SECURITY_KEYS = setOf(
        "shell_allowlist",
        "confirm_high_risk",
        "browser_js_eval",
        "root_channel",
        "mount_sdcard",
        "tool_permission"
    )

    internal fun sanitizeRestoredPreferences(raw: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>(raw.size)
        for ((k, v) in raw) {
            if (k in RESTORE_BLOCKED_SECURITY_KEYS) continue
            out[k] = if (k == "provider_configs") {
                rewritePrefJsonArray(v) { obj ->
                    if (obj.containsKey("allowCleartextHosts")) {
                        JsonObject(obj + mapOf("allowCleartextHosts" to JsonArray(emptyList())))
                    } else {
                        obj
                    }
                }
            } else {
                v
            }
        }
        return out
    }

    /** Key 池的偏好值带 `s:` 类型前缀；只抹 entries[].secret，保留池策略和标签。 */
    private fun redactApiKeyPools(encoded: String): String? = redactPrefJsonArray(encoded) { pool ->
        val entries = pool["entries"] as? JsonArray ?: return@redactPrefJsonArray pool
        val safeEntries = JsonArray(entries.map { item ->
            val entry = item as? JsonObject ?: return@map item
            if (entry["secret"]?.jsonText()?.isNotBlank() == true) {
                JsonObject(entry + mapOf("secret" to JsonPrimitive(MASK)))
            } else entry
        })
        JsonObject(pool + mapOf("entries" to safeEntries))
    }

    private fun unredactApiKeyPools(encoded: String): String = rewritePrefJsonArray(encoded) { pool ->
        val entries = pool["entries"] as? JsonArray ?: return@rewritePrefJsonArray pool
        val safeEntries = JsonArray(entries.map { item ->
            val entry = item as? JsonObject ?: return@map item
            if (entry["secret"]?.jsonText() == MASK) {
                JsonObject(entry + mapOf("secret" to JsonPrimitive("")))
            } else entry
        })
        JsonObject(pool + mapOf("entries" to safeEntries))
    }

    /** 恢复方向：宽松。有 `s:` 前缀就保留前缀，没有就按裸 JSON 处理；解析失败原样返回。 */
    private fun rewritePrefJsonArray(
        encoded: String,
        transform: (JsonObject) -> JsonObject
    ): String {
        val prefixed = encoded.startsWith("s:")
        val body = if (prefixed) encoded.drop(2) else encoded
        val rewritten = rewriteJsonArray(body, transform)
        return if (prefixed) "s:$rewritten" else rewritten
    }

    /**
     * 备份方向：严格（fail-closed）。解析失败或不是数组返回 null，调用方据此丢弃该键；
     * 空值没有密钥可抹，原样返回。
     */
    private fun redactPrefJsonArray(
        encoded: String,
        transform: (JsonObject) -> JsonObject
    ): String? {
        val prefixed = encoded.startsWith("s:")
        val body = if (prefixed) encoded.drop(2) else encoded
        if (body.isBlank()) return encoded
        val rewritten = rewriteJsonArrayOrNull(body, transform) ?: return null
        return if (prefixed) "s:$rewritten" else rewritten
    }

    private fun redactJsonArrayHeaders(encoded: String): String? = redactPrefJsonArray(encoded) { obj ->
        if (obj["headers"]?.jsonText()?.isNotBlank() == true) {
            JsonObject(obj + mapOf("headers" to JsonPrimitive(MASK)))
        } else {
            obj
        }
    }

    private fun unredactJsonArrayHeaders(encoded: String): String {
        val prefixed = encoded.startsWith("s:")
        val body = if (prefixed) encoded.removePrefix("s:") else encoded
        val rewritten = rewriteJsonArray(body) { obj ->
            if (obj["headers"]?.jsonText() == MASK) {
                JsonObject(obj + mapOf("headers" to JsonPrimitive("")))
            } else {
                obj
            }
        }
        return if (prefixed) "s:$rewritten" else rewritten
    }

    /**
     * 插件扩展脱敏：既兜底顶层 `headers`，也遍历 `manifest.tools[].headers`（声明式 HTTP 工具鉴权头）。
     * `manifest` 或 `tools` 存在但结构异常时返回 null 触发 fail-closed 丢键。
     */
    private fun redactPluginExtensions(encoded: String): String? {
        val prefixed = encoded.startsWith("s:")
        val body = if (prefixed) encoded.drop(2) else encoded
        if (body.isBlank()) return encoded
        val arr = runCatching { lenientJson.parseToJsonElement(body) as? JsonArray }.getOrNull() ?: return null
        val updated = ArrayList<JsonElement>(arr.size)
        for (el in arr) {
            val obj = el as? JsonObject ?: return null
            var cur = if (obj["headers"]?.jsonText()?.isNotBlank() == true) {
                JsonObject(obj + mapOf("headers" to JsonPrimitive(MASK)))
            } else {
                obj
            }
            val manifestEl = cur["manifest"]
            if (manifestEl != null && manifestEl !is kotlinx.serialization.json.JsonNull) {
                val manifest = manifestEl as? JsonObject ?: return null
                val toolsEl = manifest["tools"]
                if (toolsEl != null && toolsEl !is kotlinx.serialization.json.JsonNull) {
                    val tools = toolsEl as? JsonArray ?: return null
                    var changed = false
                    val newTools = ArrayList<JsonElement>(tools.size)
                    for (tEl in tools) {
                        val tObj = tEl as? JsonObject ?: return null
                        if (tObj["headers"]?.jsonText()?.isNotBlank() == true) {
                            changed = true
                            newTools += JsonObject(tObj + mapOf("headers" to JsonPrimitive(MASK)))
                        } else {
                            newTools += tObj
                        }
                    }
                    if (changed) {
                        val newManifest = JsonObject(manifest + mapOf("tools" to JsonArray(newTools)))
                        cur = JsonObject(cur + mapOf("manifest" to newManifest))
                    }
                }
            }
            updated += cur
        }
        val rewritten = lenientJson.encodeToString(JsonArray.serializer(), JsonArray(updated))
        return if (prefixed) "s:$rewritten" else rewritten
    }

    private fun unredactPluginExtensions(encoded: String): String {
        val prefixed = encoded.startsWith("s:")
        val body = if (prefixed) encoded.removePrefix("s:") else encoded
        val rewritten = rewriteJsonArray(body) { obj ->
            var cur = if (obj["headers"]?.jsonText() == MASK) {
                JsonObject(obj + mapOf("headers" to JsonPrimitive("")))
            } else {
                obj
            }
            val manifest = cur["manifest"] as? JsonObject
            val tools = manifest?.get("tools") as? JsonArray
            if (manifest != null && tools != null) {
                var changed = false
                val newTools = tools.map { tEl ->
                    val tObj = tEl as? JsonObject ?: return@map tEl
                    if (tObj["headers"]?.jsonText() == MASK) {
                        changed = true
                        JsonObject(tObj + mapOf("headers" to JsonPrimitive("")))
                    } else {
                        tObj
                    }
                }
                if (changed) {
                    val newManifest = JsonObject(manifest + mapOf("tools" to JsonArray(newTools)))
                    cur = JsonObject(cur + mapOf("manifest" to newManifest))
                }
            }
            cur
        }
        return if (prefixed) "s:$rewritten" else rewritten
    }

    /**
     * 取 JSON 元素的原始文本内容。字符串元素返回其**解码后**的值（不是 `"..."` 带引号形式），
     * 否则含 `\u0000` 的占位符比不出来。
     */
    private fun JsonElement.jsonText(): String =
        if (this is JsonPrimitive) content else toString()

    /**
     * 逐条改写 JSON 数组里的对象；解析失败原样返回（坏数据不该让备份/恢复整体失败）。
     *
     * 用 JsonElement 树而不是 data class 序列化：备份要能读写「当前版本不认识的字段」，
     * 走 data class 会把这些字段丢掉（例如新旧版本互导时）。
     */
    private fun rewriteJsonArray(
        encoded: String,
        transform: (JsonObject) -> JsonObject
    ): String = runCatching {
        val element = lenientJson.parseToJsonElement(encoded)
        val array = element as? JsonArray ?: return@runCatching encoded
        lenientJson.encodeToString(
            JsonArray.serializer(),
            JsonArray(array.map { item -> (item as? JsonObject)?.let(transform) ?: item })
        )
    }.getOrDefault(encoded)

    private fun rewriteJsonArrayOrNull(
        encoded: String,
        transform: (JsonObject) -> JsonObject
    ): String? = runCatching {
        val array = lenientJson.parseToJsonElement(encoded) as? JsonArray ?: return@runCatching null
        lenientJson.encodeToString(
            JsonArray.serializer(),
            JsonArray(array.map { item -> (item as? JsonObject)?.let(transform) ?: item })
        )
    }.getOrNull()

    private val lenientJson = WireJson.encoding
}
