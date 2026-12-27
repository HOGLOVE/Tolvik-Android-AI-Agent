package com.mobileagent.ui.chat

import com.mobileagent.data.prefs.*
import com.mobileagent.data.repo.FavoriteRepository
import com.mobileagent.model.MessageEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 收藏（1.23.43 从 ChatViewModel 抽出）：消息收藏 + 常用模型收藏。
 *
 * 两者存储介质不同（消息进 favorite 表、模型进设置偏好），但都是「一次点击写一条」的
 * 单表操作，放在一起比散落在 1800 行的 ViewModel 里更容易找到。
 */
internal class ChatFavoritesController(
    private val favoriteRepository: FavoriteRepository,
    private val settingsStore: SettingsStore,
    private val scope: CoroutineScope
) {

    /** 收藏一条消息（跨会话保存）。 */
    fun addMessage(message: MessageEntity) {
        scope.launch {
            favoriteRepository.add(
                content = message.content,
                role = message.role,
                model = message.model
            )
        }
    }

    /**
     * 模型浮层里的收藏切换（与设置页共用同一份偏好）。
     *
     * 1.23.74 起走 [toggleFavoriteModel] 的原子读改写：旧写法先读一份偏好快照再整体写回，
     * 连点两次会互相覆盖、丢掉一次收藏。
     */
    fun toggleModel(id: String) {
        scope.launch { settingsStore.toggleFavoriteModel(id) }
    }
}