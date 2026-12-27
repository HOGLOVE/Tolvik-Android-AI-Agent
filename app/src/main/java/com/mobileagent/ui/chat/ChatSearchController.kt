@file:OptIn(kotlinx.coroutines.FlowPreview::class)

package com.mobileagent.ui.chat

import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.model.MessageEntity
import com.mobileagent.util.SearchQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 全局消息搜索控制器：归一化输入、250ms 防抖并落库查询。
 *
 * 从 `ChatViewModel` 抽出，与主会话状态流解耦。
 */
internal class ChatSearchController(
    private val repository: ChatRepository,
    scope: CoroutineScope
) {
    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _results = MutableStateFlow<List<MessageEntity>>(emptyList())
    val results: StateFlow<List<MessageEntity>> = _results.asStateFlow()

    init {
        scope.launch {
            _query
                .map { SearchQuery.normalize(it) }
                .distinctUntilChanged()
                .debounce(SEARCH_DEBOUNCE_MS)
                .collectLatest { normalized ->
                    if (normalized.isEmpty()) {
                        _results.value = emptyList()
                        return@collectLatest
                    }
                    _results.value = try {
                        repository.searchMessages(normalized)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
        }
    }

    fun onQueryChange(text: String) {
        _query.value = text
    }

    fun clear() {
        _query.value = ""
        _results.value = emptyList()
    }

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 250L
    }
}
