package com.mobileagent.ui.panels

import com.mobileagent.model.ModelOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelPickerFilterTest {

    private val options = listOf(
        ModelOption("openai", "OpenAI", "gpt-4o"),
        ModelOption("openai", "OpenAI", "gpt-4o-mini"),
        ModelOption("deepseek", "DeepSeek", "deepseek-chat"),
        ModelOption("custom:1", "我的自建", "My-LLM-Pro")
    )

    @Test
    fun groupsByProviderKeepingInputOrder() {
        val groups = ModelPickerFilter.filterAndGroup(options, "")
        assertEquals(3, groups.size)
        assertEquals(listOf("OpenAI", "DeepSeek", "我的自建"), groups.map { it.first })
        assertEquals(listOf("gpt-4o", "gpt-4o-mini"), groups[0].second.map { it.model })
    }

    @Test
    fun blankQueryKeepsAllOptions() {
        val groups = ModelPickerFilter.filterAndGroup(options, "   ")
        assertEquals(options, groups.flatMap { it.second })
    }

    @Test
    fun matchesModelNameIgnoringCase() {
        val groups = ModelPickerFilter.filterAndGroup(options, "GPT-4O")
        assertEquals(1, groups.size)
        assertEquals(listOf("gpt-4o", "gpt-4o-mini"), groups[0].second.map { it.model })
    }

    @Test
    fun matchesProviderNameOnly() {
        val groups = ModelPickerFilter.filterAndGroup(options, "自建")
        assertEquals(1, groups.size)
        assertEquals("我的自建", groups[0].first)
        assertEquals("My-LLM-Pro", groups[0].second.single().model)
    }

    @Test
    fun matchesProviderNameIgnoringCase() {
        val groups = ModelPickerFilter.filterAndGroup(options, "openai")
        assertEquals(1, groups.size)
        assertEquals("OpenAI", groups[0].first)
    }

    @Test
    fun noMatchReturnsEmpty() {
        assertTrue(ModelPickerFilter.filterAndGroup(options, "zzz").isEmpty())
    }

    @Test
    fun favoriteKeyCombinesProviderAndModel() {
        assertEquals("openai|gpt-4o", options[0].favoriteKey())
    }

    // ---- isCurrent：同名模型不能跨供应商一起点亮 ----

    private val sameNameOptions = listOf(
        ModelOption("juflow", "JuFlow", "glm-5.3"),
        ModelOption("zhipu", "智谱 GLM", "glm-5.3"),
        ModelOption("ollama", "Ollama（本地）", "glm-5.3"),
        ModelOption("ollama", "Ollama（本地）", "glm-5.3-flash")
    )

    @Test
    fun isCurrentMatchesProviderAndModel() {
        val current = sameNameOptions.filter {
            ModelPickerFilter.isCurrent(it, currentModel = "glm-5.3", currentProviderId = "ollama")
        }
        // 只有 Ollama 那一行亮，JuFlow / 智谱的同名行不亮
        assertEquals(listOf("ollama"), current.map { it.providerId })
    }

    @Test
    fun isCurrentIgnoresSameNameInOtherProviders() {
        assertTrue(
            sameNameOptions
                .filter { it.providerId == "zhipu" }
                .none { ModelPickerFilter.isCurrent(it, "glm-5.3", "ollama") }
        )
    }

    @Test
    fun isCurrentFallsBackToModelOnlyWhenProviderUnknown() {
        // 调用方不知道当前供应商时保持旧行为（只比模型名）
        val current = sameNameOptions.filter {
            ModelPickerFilter.isCurrent(it, currentModel = "glm-5.3", currentProviderId = null)
        }
        assertEquals(3, current.size)
    }

    @Test
    fun isCurrentBlankProviderIdAlsoFallsBack() {
        val current = sameNameOptions.filter {
            ModelPickerFilter.isCurrent(it, "glm-5.3", "")
        }
        assertEquals(3, current.size)
    }

    @Test
    fun isCurrentRejectsDifferentModelName() {
        // 列表里没有这个模型名，谁都不该亮
        assertTrue(
            sameNameOptions.none { ModelPickerFilter.isCurrent(it, "glm-9.9", "ollama") }
        )
    }

    @Test
    fun isCurrentRejectsBlankModel() {
        // 空模型名的行（例如「使用对话模型」默认项）永远不该被点亮
        assertTrue(
            ModelOption("ollama", "Ollama（本地）", "").let {
                !ModelPickerFilter.isCurrent(it, "glm-5.3", "ollama")
            }
        )
    }

    @Test
    fun filterAndGroupPinsCurrentProviderFirst() {
        val groups = ModelPickerFilter.filterAndGroup(sameNameOptions, "", currentProviderId = "zhipu")
        assertEquals("智谱 GLM", groups.first().first)
    }

    @Test
    fun favoriteOptionsOnlyShowWhenQueryBlank() {
        val favs = listOf("zhipu|glm-5.3")
        val shown = ModelPickerFilter.favoriteOptions(sameNameOptions, favs, "")
        assertEquals(1, shown.size)
        assertEquals("zhipu", shown.first().providerId)
        assertTrue(ModelPickerFilter.favoriteOptions(sameNameOptions, favs, "glm").isEmpty())
    }
}
