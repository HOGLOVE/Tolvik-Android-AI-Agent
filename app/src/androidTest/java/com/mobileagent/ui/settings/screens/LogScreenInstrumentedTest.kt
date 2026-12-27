package com.mobileagent.ui.settings.screens

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobileagent.R
import com.mobileagent.util.LogEntry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 错误日志页的真实 Compose UI 交互测试（设备或模拟器执行）。
 *
 * 取代原 LogScreenLogicTest 中「读源码判断代码里有没有某段字符串」的形式化守卫，
 * 直接执行筛选、搜索、单条删除确认与清空确认。
 */
@RunWith(AndroidJUnit4::class)
class LogScreenInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun string(id: Int): String =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    private fun entry(level: String, module: String, message: String): LogEntry = LogEntry(
        id = "$module-$level-$message",
        level = level,
        module = module,
        date = "2026-03-10",
        time = "10:00:00",
        tag = "Tag",
        message = message,
        file = File("unused.log"),
        start = 0L,
        end = 0L
    )

    private val entries = listOf(
        entry("ERROR", "agent", "ERROR_UNIQUE_BOOM"),
        entry("INFO", "system", "INFO_UNIQUE_OK"),
        entry("ERROR", "chat", "CHAT_UNIQUE_FAILURE")
    )

    private fun render(
        logEntries: List<LogEntry> = entries,
        onDeleteEntry: (LogEntry) -> Unit = {},
        onClear: () -> Unit = {}
    ) {
        composeRule.setContent {
            LogScreen(
                entries = logEntries,
                content = logEntries.joinToString("\n") { it.message },
                onCopy = {},
                onCopyEntry = {},
                onDeleteEntry = onDeleteEntry,
                onShare = {},
                onClear = onClear,
                onBack = {}
            )
        }
    }

    @Test
    fun defaultErrorFilterShowsOnlyErrorsAndAllShowsEverything() {
        render()

        composeRule.onNodeWithText("ERROR_UNIQUE_BOOM").assertIsDisplayed()
        composeRule.onNodeWithText("CHAT_UNIQUE_FAILURE").assertIsDisplayed()
        composeRule.onNodeWithText("INFO_UNIQUE_OK").assertDoesNotExist()

        composeRule.onNodeWithText(string(R.string.logs_level_all)).performClick()
        composeRule.onNodeWithText("INFO_UNIQUE_OK").assertIsDisplayed()
    }

    @Test
    fun searchQueryNarrowsVisibleEntries() {
        render()
        composeRule.onNodeWithText(string(R.string.logs_level_all)).performClick()

        composeRule.onNodeWithText(string(R.string.logs_search))
            .performTextInput("CHAT_UNIQUE")

        composeRule.onNodeWithText("CHAT_UNIQUE_FAILURE").assertIsDisplayed()
        composeRule.onNodeWithText("ERROR_UNIQUE_BOOM").assertDoesNotExist()
        composeRule.onNodeWithText("INFO_UNIQUE_OK").assertDoesNotExist()
    }

    @Test
    fun deleteEntryRequiresConfirmationAndCancellationDoesNothing() {
        val deleted = mutableListOf<LogEntry>()
        render(logEntries = listOf(entries.first()), onDeleteEntry = { deleted += it })

        composeRule.onNodeWithContentDescription(string(R.string.logs_entry_delete)).performClick()
        composeRule.onNodeWithText(string(R.string.logs_delete_confirm_title)).assertIsDisplayed()
        assertEquals(0, deleted.size)

        composeRule.onNodeWithText(string(R.string.common_cancel)).performClick()
        assertEquals("取消删除不得回调", 0, deleted.size)

        composeRule.onNodeWithContentDescription(string(R.string.logs_entry_delete)).performClick()
        composeRule.onNodeWithText(string(R.string.common_delete)).performClick()
        assertEquals("确认删除应回调一次", 1, deleted.size)
        assertEquals("ERROR_UNIQUE_BOOM", deleted.first().message)
    }

    @Test
    fun clearAllRequiresConfirmation() {
        var clears = 0
        render(onClear = { clears++ })

        composeRule.onNodeWithContentDescription(string(R.string.logs_clear)).performClick()
        composeRule.onNodeWithText(string(R.string.logs_clear_confirm_title)).assertIsDisplayed()
        assertEquals(0, clears)

        composeRule.onNodeWithText(string(R.string.common_cancel)).performClick()
        assertEquals("取消清空不得回调", 0, clears)

        composeRule.onNodeWithContentDescription(string(R.string.logs_clear)).performClick()
        composeRule.onNodeWithText(string(R.string.logs_clear)).performClick()
        assertEquals("确认清空应回调一次", 1, clears)
    }
}
