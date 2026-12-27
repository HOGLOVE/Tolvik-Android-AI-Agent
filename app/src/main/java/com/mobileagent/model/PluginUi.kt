package com.mobileagent.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import com.mobileagent.util.WireJson
import com.mobileagent.util.asBooleanOrNull
import com.mobileagent.util.asTextOrNull

/** 按钮语气；决定渲染成哪种按钮，缺省 [Secondary]。 */
enum class PluginButtonVariant {
    Primary,
    Danger,
    Secondary;

    companion object {
        /** 认不出的取值一律回落 secondary，保证旧插件与写错的插件都能正常显示。 */
        fun fromRaw(raw: String?): PluginButtonVariant = when (raw?.trim()?.lowercase()) {
            "primary" -> Primary
            "danger" -> Danger
            else -> Secondary
        }
    }
}

/** 插件声明的界面元素。 */
sealed interface PluginUiItem {
    data class Heading(val text: String) : PluginUiItem
    data class Text(val text: String) : PluginUiItem
    data class Input(val key: String, val label: String, val value: String, val sensitive: Boolean = false) : PluginUiItem
    data class Toggle(val key: String, val label: String, val value: Boolean) : PluginUiItem
    data class Select(val key: String, val label: String, val options: List<String>, val value: String) :
        PluginUiItem

    data class Button(
        val label: String,
        val action: String,
        val variant: PluginButtonVariant = PluginButtonVariant.Secondary
    ) : PluginUiItem

    /**
     * 卡片式分区：标题 + 可选描述 + 一组内部元素。
     *
     * 内层只支持 text/input/toggle/select/button/divider；嵌套 section 会被忽略
     * （见 [parseItem] 的 allowSection 参数），避免无限嵌套把界面撑爆。
     */
    data class Section(
        val title: String,
        val description: String,
        val items: List<PluginUiItem>
    ) : PluginUiItem

    data object Divider : PluginUiItem
}

data class PluginUiScreen(val title: String, val items: List<PluginUiItem>)

private val uiJson = WireJson.tolerant

/** 解析插件 `ui()` 返回的 JSON；未知元素忽略，解析失败返回 null。 */
fun parsePluginUi(raw: String): PluginUiScreen? {
    val root = runCatching { uiJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
    val title = root["title"].asTextOrNull().orEmpty()
    val items = parseItems(root["items"], allowSection = true)
    return PluginUiScreen(title, items)
}

/** 逐个解析数组元素；单个坏元素只丢掉自己，不影响同层其他元素。 */
private fun parseItems(element: kotlinx.serialization.json.JsonElement?, allowSection: Boolean): List<PluginUiItem> =
    (element as? JsonArray).orEmpty()
        .mapNotNull { child ->
            runCatching { (child as? JsonObject)?.let { parseItem(it, allowSection) } }.getOrNull()
        }

private fun parseItem(obj: JsonObject, allowSection: Boolean = true): PluginUiItem? {
    fun str(key: String): String = obj[key].asTextOrNull().orEmpty()
    return when (str("type")) {
        "heading" -> PluginUiItem.Heading(str("text"))
        "text" -> PluginUiItem.Text(str("text"))
        "input" -> PluginUiItem.Input(str("key"), str("label"), str("value"), obj["sensitive"].asBooleanOrNull() == true)
        "toggle" -> PluginUiItem.Toggle(str("key"), str("label"), obj["value"].asBooleanOrNull() == true)
        "select" -> PluginUiItem.Select(
            key = str("key"),
            label = str("label"),
            options = (obj["options"] as? JsonArray).orEmpty().mapNotNull { it.asTextOrNull() },
            value = str("value")
        )

        "button" -> PluginUiItem.Button(
            label = str("label"),
            action = str("action"),
            variant = PluginButtonVariant.fromRaw(obj["variant"].asTextOrNull())
        )

        "section" -> if (!allowSection) {
            // 只允许一层 section：在内层出现的 section 直接忽略
            null
        } else {
            PluginUiItem.Section(
                title = str("title"),
                description = str("description"),
                items = parseItems(obj["items"], allowSection = false)
            )
        }

        "divider" -> PluginUiItem.Divider
        else -> null
    }
}
