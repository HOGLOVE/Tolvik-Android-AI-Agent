package com.mobileagent.agent.tools

import com.mobileagent.agent.currentForRun

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.currentRunSessionId
import com.mobileagent.agent.stringArg
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.ToolResult
import com.mobileagent.net.OpenAiClient
import com.mobileagent.util.AppLog
import com.mobileagent.util.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File

/**
 * 文生图：调用供应商的 /images/generations，结果存到工作区 images/ 目录。
 *
 * ## 双基准（1.23.77 P2②，并发隔离）
 * 图像请求涉及两件互相独立的东西，分别由两个闭包提供，**永不互换**：
 * - **模型名**来自 run 生效设置（[settingsProvider]，含会话覆盖 / 助手默认 / run 覆盖）：
 *   用户在会话里覆盖了 `openai@gpt-image-1`，发出去的模型名就是 `gpt-image-1`。
 * - **供应商槽基准**（apiKey / baseUrl / apiPath / extraHeaders 整槽）来自 run 启动时的
 *   全局快照（[globalSettingsProvider]）：run 跑着的时候用户在设置里换了图像供应商，
 *   本轮后续的图仍然打启动时那一槽，不会半路换端点（槽基准冻结）。
 *
 * 于是「A 会话覆盖 openai@gpt-image-1、B 会话无覆盖」并发出图时，A 打 openai、B 打全局槽，
 * 两组请求不串槽；会话 A 主模型是 kimi 但图像覆盖成无前缀的 `sora-2` 时，请求打的是
 * **全局图像供应商**，不是 kimi 的槽——无前缀＝不切槽，只换模型名。
 *
 * 判定本身抽在同包文件末尾的 [chooseImageModelSettings] / [chooseRoleModelSettings]（图像 /
 * 翻译 / OCR 三个工具共用一份，JVM 单测可直接测，不需要伪造 WorkspaceProvider）。
 *
 * 生产构造必须显式传 [globalSettingsProvider]；默认值仅非 run 上下文（测试 / 直调）使用。
 */
class ImageTool(
    private val settingsProvider: suspend () -> AppSettings,
    private val workspaceProvider: WorkspaceProvider,
    private val clientFactory: (AppSettings) -> OpenAiClient,
    private val globalSettingsProvider: suspend () -> AppSettings = settingsProvider,
    private val attachmentsDir: File? = null
) : AgentTool {

    override val name = "generate_image"
    override val description =
        "根据文字描述生成图片，保存到工作区 images/ 目录并返回路径；" +
            "需先在 设置 → 默认模型 → 图像模型 里指定模型，且供应商需支持 /images/generations。"

    override val requiredArgs = listOf("prompt")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("prompt") {
            put("type", "string")
            put("description", "图片的文字描述（越具体越好）")
        }
        putJsonObject("size") {
            put("type", "string")
            put("description", "尺寸，如 1024x1024、1024x1792；留空用供应商默认")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val prompt = args.stringArg("prompt")
        if (prompt.isBlank()) return@withContext ToolResult.error("generate_image 需要 prompt")
        val size = args.stringArg("size").trim()

        // 模型名看 run 快照，槽基准看启动快照；判定细节见 [chooseImageModelSettings]。
        val runSettings = settingsProvider()
        val base = globalSettingsProvider()
        val choice = chooseImageModelSettings(runSettings, base)
        if (choice is RoleModelChoice.Invalid) return@withContext ToolResult.error(choice.message)
        val ok = choice as RoleModelChoice.Ok
        if (needsSwitchLog(ok.ref, base.providerId)) {
            AppLog.info(
                "image",
                "image model explicit provider switch base=${base.providerId} -> target=${ok.ref!!.providerId}, model=${ok.ref.model}"
            )
        }
        val targetCfg = ok.settings.providerConfigs.firstOrNull { it.providerId == ok.settings.providerId }
        val imageSettings = targetCfg?.imageBaseUrl?.takeIf { it.isNotBlank() }?.let { overrideUrl ->
            ok.settings.copy(baseUrl = overrideUrl)
        } ?: ok.settings
        val imagePath = targetCfg?.imageApiPath?.takeIf { it.isNotBlank() } ?: "/images/generations"
        val model = imageSettings.model

        val bytes = runCatchingCancellable {
            clientFactory(imageSettings).generateImage(prompt, model, size, imagePath)
        }.getOrElse { e ->
            return@withContext ToolResult.error(
                "生成图片失败：${e.message}（供应商可能不支持 $imagePath，或模型名不对）"
            )
        }

        val workspace = workspaceProvider.currentForRun()
        // 产物名带会话 id 前缀：两个会话并发出图时各写各的文件，不会互相覆盖。
        val name = imageArtifactPath()
        val saved = workspace.writeBytes(name, bytes)
        if (saved.isFailure) {
            return@withContext ToolResult.error("保存图片失败：${saved.exceptionOrNull()?.message}")
        }

        val local = resolveChatMediaAttachmentPath(workspace, name, bytes, attachmentsDir)
        ToolResult.ok(
            text = "已生成图片并保存到 $name（${bytes.size / 1024} KB）",
            attachments = local?.let {
                listOf(
                    Attachment(
                        path = it,
                        name = name.substringAfterLast('/'),
                        mime = "image/png",
                        kind = Attachment.KIND_IMAGE
                    )
                )
            }.orEmpty()
        )
    }
}

/**
 * 图像产物的相对路径：`images/<sessionId>-<timestamp>.png`。
 *
 * 会话 id 取协程作用域（[currentRunSessionId]）：两个会话并发出图各写各的文件，互不覆盖；
 * 非 run 上下文（插件桥 / 单测直调）拿不到 sessionId，用 0 占位，保证路径形状恒定、可被匹配。
 */
internal suspend fun imageArtifactPath(now: Long = System.currentTimeMillis()): String =
    "images/${currentRunSessionId() ?: 0L}-$now.png"

/** 边界①（未配置图像模型）的用户可见文案；抽成常量，测试可精确比对。 */
internal const val IMAGE_MODEL_NOT_CONFIGURED =
    "未配置图像模型：请在 设置 → 默认模型 → 图像模型 里指定（如 dall-e-3、gpt-image-1）"

/**
 * 图像模型的生效判定：run 快照优先、启动快照兜底；边界① 未配置直接报错，
 * 绝不回退会话主模型供应商（那会把图发到聊天端点）。
 *
 * 边界②（未知前缀 / `@` 在首尾 / 空模型名）与边界③（引用不完整）由
 * [chooseRoleModelSettings] 统一拦下：畸形引用当纯模型名发出去只会 400，静默出图不允许。
 */
internal fun chooseImageModelSettings(run: AppSettings, base: AppSettings): RoleModelChoice {
    val modelRaw = run.imageModel.ifBlank { base.imageModel }.trim()
    if (modelRaw.isBlank()) return RoleModelChoice.Invalid(IMAGE_MODEL_NOT_CONFIGURED)
    // 边界②③ 的错误统一带「图像模型」前缀（与工具对外文案一致，便于用户判断是哪个槽出错）。
    return when (val choice = chooseRoleModelSettings(run, base, modelRaw)) {
        is RoleModelChoice.Invalid -> RoleModelChoice.Invalid("图像模型${choice.message}")
        is RoleModelChoice.Ok -> choice
    }
}
