package com.mobileagent.model

/**
 * 常用模型收藏（1.23.74）：解析 / 编码 / 切换的纯函数。
 *
 * 存储形态是 `favorite_models` 单键里的逗号串（与 [AppSettings.favoriteModels] 同源）。
 * 切换必须在一次 DataStore 事务内「读原值 → 切换 → 写回」：旧写法先在界面侧读一份快照、
 * 算完再整体覆盖，连点两次会拿到同一份旧值，后写覆盖前写，表现为丢一次收藏。
 */
object FavoriteModels {

    /** 与 SettingsStore 读取 `favorite_models` 的口径一致：按逗号切、去首尾空白、丢空项。 */
    fun decode(raw: String?): List<String> =
        raw?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

    fun encode(ids: List<String>): String = ids.joinToString(",")

    /**
     * 已存在则移除，不存在则追加（保持既有顺序，不引入重复项）。
     * 空 id 视为无效点击，原样返回，不写脏数据。
     */
    fun toggle(ids: List<String>, id: String): List<String> {
        val key = id.trim()
        if (key.isEmpty()) return ids
        return if (key in ids) ids.filterNot { it == key } else ids + key
    }
}