package com.mobileagent.ui.terminal

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.ServiceLocator
import com.mobileagent.data.linux.TerminalHistory
import com.mobileagent.data.linux.TerminalSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** 终端页：多会话标签 + 当前会话输出 + 输入草稿（历史游标在本地）。 */
class TerminalViewModel(app: Application) : AndroidViewModel(app) {

    private val sessions = ServiceLocator.from(app).terminalSessions

    val allSessions: StateFlow<List<TerminalSession>> = sessions.sessions
    val activeId: StateFlow<Long?> = sessions.activeId

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeUi: StateFlow<TerminalSession.Ui?> = activeId
        .flatMapLatest { id -> sessions.sessions.map { list -> list.firstOrNull { it.id == id } } }
        .flatMapLatest { session -> session?.state ?: flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _input = MutableStateFlow("")
    val input: StateFlow<String> = _input.asStateFlow()

    private val _fontScale = MutableStateFlow(FONT_SCALES.first())
    val fontScale: StateFlow<Float> = _fontScale.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private var historyIndex = -1

    init {
        sessions.ensureSession()
    }

    fun linuxReady(): Boolean = sessions.linuxReady()

    fun ptyReady(): Boolean = sessions.ptyReady()

    fun onInputChange(text: String) {
        historyIndex = -1
        _input.value = text
    }

    fun submit() {
        val command = _input.value
        if (command.isBlank()) return
        sessions.active()?.send(command)
        _input.value = ""
        historyIndex = -1
    }

    /** 上下键翻历史（up=true 取更旧的）。 */
    fun historyStep(up: Boolean) {
        val session = sessions.active() ?: return
        val (index, text) = TerminalHistory.move(session.history, historyIndex, up, _input.value)
        historyIndex = index
        _input.value = text
    }

    fun interrupt() = sessions.active()?.interrupt()

    fun clear() = sessions.active()?.clear()

    fun activeText(): String = sessions.active()?.fullText().orEmpty()

    fun newSession() {
        historyIndex = -1
        sessions.create()
    }

    fun selectSession(id: Long) {
        historyIndex = -1
        sessions.select(id)
    }

    fun closeSession(id: Long) {
        historyIndex = -1
        sessions.close(id)
    }

    fun cycleFontScale() {
        val next = FONT_SCALES[(FONT_SCALES.indexOf(_fontScale.value) + 1) % FONT_SCALES.size]
        _fontScale.value = next
    }

    fun showMessage(text: String) {
        _message.value = text
    }

    fun dismissMessage() {
        _message.value = null
    }

    private companion object {
        val FONT_SCALES = listOf(12f, 14f, 17f)
    }
}
