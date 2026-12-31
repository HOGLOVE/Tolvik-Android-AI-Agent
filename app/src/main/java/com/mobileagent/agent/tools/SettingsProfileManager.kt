package com.mobileagent.agent.tools

import com.mobileagent.agent.stringArg
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@Serializable
internal data class SettingsProfile(
    val name: String,
    val values: Map<String, String>
)

/**
 * 非凭证配置方案的存取管理协作者（从 [SettingsTool] 抽出）。
 */
internal class SettingsProfileManager(
    private val localBridge: LocalSettingsBridge?,
    private val stateJson: Json,
    private val currentValues: suspend () -> Map<String, String>,
    private val applyValue: suspend (String, String) -> Unit,
    private val recordSettingsUndo: (List<Pair<String, String>>, String) -> Unit
) {
    private fun readProfiles(): List<SettingsProfile> {
        val raw = localBridge?.readProfilesJson().orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            stateJson.decodeFromString(ListSerializer(SettingsProfile.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    private fun writeProfiles(profiles: List<SettingsProfile>): Boolean {
        val bridge = localBridge ?: return false
        val encoded = stateJson.encodeToString(ListSerializer(SettingsProfile.serializer()), profiles)
        bridge.writeProfilesJson(encoded)
        return true
    }

    /** 配置方案仅收录非凭证、非 PROPOSE、非 strictConfirm 的安全偏好键。 */
    private fun profileSafeKeys(): Set<String> = SettingsKeys.all
        .filter { !it.secret && it.level != SettingsKeys.Level.PROPOSE && it.key !in SettingsPatch.strictConfirmKeys }
        .filter { it.key != "app_language" || localBridge != null }
        .filter { it.key != "container_compat_mode" || localBridge != null }
        .map { it.key }
        .toSet()

    fun findProfile(name: String): SettingsProfile? = synchronized(PROFILE_LOCK) {
        readProfiles().firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    suspend fun saveProfile(args: JsonObject): ToolResult {
        if (localBridge == null) return ToolResult.error("当前运行环境未接入配置方案存储")
        val name = args.stringArg("name").trim()
        if (name.isEmpty()) return ToolResult.error("save_profile 需要提供 name")
        val safeKeys = profileSafeKeys()
        val requested = SettingsPatch.parseRequestedKeys("", args.stringArg("keys"))
        val selected = if (requested.isEmpty()) safeKeys else requested.filter { it in safeKeys }.toSet()
        if (selected.isEmpty()) {
            return ToolResult.error("没有可保存的非敏感配置键（权限/凭证/网络路由键不会写入配置方案）")
        }
        val current = currentValues()
        val snapshot = selected.associateWith { current[it].orEmpty() }
        synchronized(PROFILE_LOCK) {
            val updated = readProfiles().filterNot { it.name.equals(name, ignoreCase = true) } +
                SettingsProfile(name = name, values = snapshot)
            writeProfiles(updated)
        }
        return ToolResult.ok("已保存配置方案「$name」（共 ${snapshot.size} 项非敏感设置）")
    }

    fun listProfiles(): ToolResult {
        if (localBridge == null) return ToolResult.error("当前运行环境未接入配置方案存储")
        val profiles = synchronized(PROFILE_LOCK) { readProfiles() }
        if (profiles.isEmpty()) return ToolResult.ok("（当前没有已保存的配置方案）")
        return ToolResult.ok(profiles.joinToString("\n") { "- ${it.name}（${it.values.size} 项）" })
    }

    suspend fun loadProfile(args: JsonObject): ToolResult {
        if (localBridge == null) return ToolResult.error("当前运行环境未接入配置方案存储")
        val name = args.stringArg("name").trim()
        if (name.isEmpty()) return ToolResult.error("load_profile 需要提供 name")
        val profile = synchronized(PROFILE_LOCK) { readProfiles() }.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: return ToolResult.error("未找到配置方案「$name」")
        val safeKeys = profileSafeKeys()
        val before = currentValues()
        val applied = mutableListOf<Pair<String, String>>()
        for ((k, v) in profile.values) {
            if (k !in safeKeys) continue
            val spec = SettingsKeys.writableSpec(k) ?: continue
            val parsed = SettingsKeys.parse(spec, v)
            if (parsed is SettingsKeys.Result.Ok) {
                try {
                    applyValue(k, parsed.normalized)
                    applied += k to before[k].orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 单项跳过，其余继续应用
                }
            }
        }
        if (applied.isEmpty()) return ToolResult.error("配置方案「$name」中没有可应用的设置项")
        recordSettingsUndo(applied, "载入配置方案「$name」（${applied.size} 项）")
        return ToolResult.ok("已载入配置方案「$name」（已应用 ${applied.size} 项，可用 undo 撤回）")
    }

    fun deleteProfile(args: JsonObject): ToolResult {
        if (localBridge == null) return ToolResult.error("当前运行环境未接入配置方案存储")
        val name = args.stringArg("name").trim()
        if (name.isEmpty()) return ToolResult.error("delete_profile 需要提供 name")
        val removed = synchronized(PROFILE_LOCK) {
            val existing = readProfiles()
            val next = existing.filterNot { it.name.equals(name, ignoreCase = true) }
            if (next.size == existing.size) {
                false
            } else {
                writeProfiles(next)
                true
            }
        }
        if (!removed) return ToolResult.error("未找到配置方案「$name」")
        return ToolResult.ok("已删除配置方案「$name」")
    }

    companion object {
        private val PROFILE_LOCK = Any()
    }
}
