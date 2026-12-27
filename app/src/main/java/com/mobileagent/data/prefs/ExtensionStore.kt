package com.mobileagent.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.McpServerConfig
import com.mobileagent.model.SkillConfig
import com.mobileagent.security.ApiKeyStore
import com.mobileagent.security.CryptoBox
import com.mobileagent.util.WireJson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer

private val Context.extensionDataStore by preferencesDataStore(name = "extensions")

/** 扩展（MCP 服务 / 技能）的持久化，独立于 settings。 */
class ExtensionStore(private val context: Context) {

    private val json = WireJson.encoding

    private object Keys {
        val MCP_SERVERS = stringPreferencesKey("mcp_servers")
        val SKILLS = stringPreferencesKey("skills")
        val PLUGINS = stringPreferencesKey("plugins")
    }

    val mcpServers: Flow<List<McpServerConfig>> = context.extensionDataStore.data.map { prefs ->
        decode(prefs[Keys.MCP_SERVERS], McpServerConfig.serializer()).map(::unsealMcpServer)
    }

    val skills: Flow<List<SkillConfig>> = context.extensionDataStore.data.map { prefs ->
        decode(prefs[Keys.SKILLS], SkillConfig.serializer())
    }

    val plugins: Flow<List<InstalledPlugin>> = context.extensionDataStore.data.map { prefs ->
        decode(prefs[Keys.PLUGINS], InstalledPlugin.serializer()).map(::unsealPlugin)
    }

    suspend fun setMcpServers(servers: List<McpServerConfig>) {
        val sealed = servers.map(::sealMcpServer)
        val encoded = json.encodeToString(ListSerializer(McpServerConfig.serializer()), sealed)
        context.extensionDataStore.edit { it[Keys.MCP_SERVERS] = encoded }
    }

    suspend fun setSkills(skills: List<SkillConfig>) {
        val encoded = json.encodeToString(ListSerializer(SkillConfig.serializer()), skills)
        context.extensionDataStore.edit { it[Keys.SKILLS] = encoded }
    }

    /** 备份用：原始 JSON 快照（键名与 [Keys] 一致）。 */
    suspend fun snapshot(): Map<String, String> {
        val prefs = context.extensionDataStore.data.first()
        return listOfNotNull(
            prefs[Keys.MCP_SERVERS]?.let { "mcp_servers" to it },
            prefs[Keys.SKILLS]?.let { "skills" to it },
            prefs[Keys.PLUGINS]?.let { "plugins" to it }
        ).toMap()
    }

    /** 恢复：写回快照（缺失的键不动）。注意其中可能含 MCP 鉴权头等敏感信息。 */
    suspend fun restore(snapshot: Map<String, String>) {
        if (snapshot.isEmpty()) return
        val sealedMcp = snapshot["mcp_servers"]?.let { raw ->
            val parsed = decodeOrNull(raw, McpServerConfig.serializer()) ?: return@let null
            json.encodeToString(ListSerializer(McpServerConfig.serializer()), parsed.map(::sealMcpServer))
        }
        val validSkills = snapshot["skills"]?.let { raw ->
            val parsed = decodeOrNull(raw, SkillConfig.serializer()) ?: return@let null
            json.encodeToString(ListSerializer(SkillConfig.serializer()), parsed)
        }
        val sealedPlugins = snapshot["plugins"]?.let { raw ->
            val parsed = decodeOrNull(raw, InstalledPlugin.serializer()) ?: return@let null
            json.encodeToString(ListSerializer(InstalledPlugin.serializer()), parsed.map(::sealPlugin))
        }
        context.extensionDataStore.edit { prefs ->
            sealedMcp?.let { prefs[Keys.MCP_SERVERS] = it }
            validSkills?.let { prefs[Keys.SKILLS] = it }
            sealedPlugins?.let { prefs[Keys.PLUGINS] = it }
        }
    }

    suspend fun setPlugins(plugins: List<InstalledPlugin>) {
        val sealed = plugins.map(::sealPlugin)
        val encoded = json.encodeToString(ListSerializer(InstalledPlugin.serializer()), sealed)
        context.extensionDataStore.edit { it[Keys.PLUGINS] = encoded }
    }

    private fun sealHeaderBlob(headers: String): String {
        if (headers.isBlank() || CryptoBox.isEncrypted(headers)) return headers
        val key = ApiKeyStore.key()
            ?: throw IllegalStateException("安全密钥不可用，拒绝以明文保存扩展鉴权请求头")
        return CryptoBox.encryptOrThrow(headers, key)
    }

    private fun unsealHeaderBlob(headers: String): String {
        if (headers.isBlank() || !CryptoBox.isEncrypted(headers)) return headers
        val key = ApiKeyStore.key() ?: return ""
        return CryptoBox.decrypt(headers, key).orEmpty()
    }

    private fun sealMcpServer(server: McpServerConfig): McpServerConfig =
        if (server.headers.isBlank()) server else server.copy(headers = sealHeaderBlob(server.headers))

    private fun unsealMcpServer(server: McpServerConfig): McpServerConfig =
        if (server.headers.isBlank()) server else server.copy(headers = unsealHeaderBlob(server.headers))

    private fun sealPlugin(plugin: InstalledPlugin): InstalledPlugin {
        val tools = plugin.manifest.tools
        if (tools.none { it.headers.isNotBlank() }) return plugin
        return plugin.copy(
            manifest = plugin.manifest.copy(
                tools = tools.map { tool ->
                    if (tool.headers.isBlank()) tool else tool.copy(headers = sealHeaderBlob(tool.headers))
                }
            )
        )
    }

    private fun unsealPlugin(plugin: InstalledPlugin): InstalledPlugin {
        val tools = plugin.manifest.tools
        if (tools.none { it.headers.isNotBlank() }) return plugin
        return plugin.copy(
            manifest = plugin.manifest.copy(
                tools = tools.map { tool ->
                    if (tool.headers.isBlank()) tool else tool.copy(headers = unsealHeaderBlob(tool.headers))
                }
            )
        )
    }

    private fun <T> decodeOrNull(raw: String?, serializer: KSerializer<T>): List<T>? {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(ListSerializer(serializer), raw) }.getOrNull()
    }

    private fun <T> decode(raw: String?, serializer: KSerializer<T>): List<T> =
        decodeOrNull(raw, serializer).orEmpty()
}
