package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.model.ProviderConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class RunScopeSettingsRefreshTest {

    @Test
    fun updateSettingsFromGlobal_refreshesVideoModelAndProviderConfigsWhilePreservingSessionChatProvider() {
        val initialGlobal = AppSettings(
            providerId = "tokenplan",
            baseUrl = "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
            model = "qwen4-max",
            videoModel = "tokenplan@wan3.0-video",
            providerConfigs = listOf(
                ProviderConfig(
                    providerId = "tokenplan",
                    baseUrl = "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
                    videoBaseUrl = "https://token-plan.cn-beijing.maas.aliyuncs.com",
                    videoApiPath = "/api/v1/services/aigc/video-generation/video-synthesis"
                ),
                ProviderConfig(
                    providerId = "zhipu",
                    baseUrl = "https://open.bigmodel.cn/api/paas/v4",
                    videoApiPath = "/videos/generations",
                    videoResultPath = "/async-result/{id}"
                )
            )
        )
        // 当前会话聊天锁定了独立供应商 workbuddy，但未单独覆盖 videoModel
        val sessionRunSettings = initialGlobal.copy(
            providerId = "workbuddy",
            baseUrl = "https://www.workbuddy.ai/v1",
            model = "wb-pro"
        )
        val scope = RunScope(
            sessionId = 42L,
            settings = sessionRunSettings,
            globalSettingsAtStart = initialGlobal
        )

        // 本轮内 settings 工具切换视频模型到 zhipu 并更新 tokenplan 的 videoResultPath
        val updatedGlobal = initialGlobal.copy(
            videoModel = "zhipu@cogvideox-flash",
            providerConfigs = listOf(
                initialGlobal.providerConfigs[0].copy(videoResultPath = "/api/v1/tasks/{task_id}"),
                initialGlobal.providerConfigs[1]
            )
        )

        scope.updateSettingsFromGlobal(updatedGlobal)

        // 全局快照与 run.settings 均立刻看到新视频模型与新 providerConfigs
        assertEquals("zhipu@cogvideox-flash", scope.globalSettingsAtStart?.videoModel)
        assertEquals("zhipu@cogvideox-flash", scope.settings?.videoModel)
        assertEquals(
            "/api/v1/tasks/{task_id}",
            scope.globalSettingsAtStart?.providerConfigs?.first { it.providerId == "tokenplan" }?.videoResultPath
        )
        // 会话锁定的聊天供应商与模型保持不动
        assertEquals("workbuddy", scope.settings?.providerId)
        assertEquals("wb-pro", scope.settings?.model)
    }
}
