package com.mobileagent.agent.sidecar

import com.mobileagent.agent.ContextCompressor
import com.mobileagent.agent.NativeToolTraceArchive

/**
 * 主对话之外「旁路跑一趟模型」的四项能力（自动标题 / 记忆抽取 / 上下文压缩 / 任务规划）
 * 的**唯一提示词出口**。
 *
 * 这些提示词不影响主对话的回复质量，只决定旁路任务的产出形态（标题长短、候选条数、
 * 摘要小节、步骤粒度），所以单独收在一处，便于审阅与本地单测。
 *
 * 改动 [SidecarPrompts.Default] 里的默认文本会**直接改变模型输出**：非必要不微调格式——
 * 换行位置、全角标点、破折号「–」、方头括号「」都是模型识别结构的锚点，动一个字符就可能
 * 让输出从「只输出标题」变成带解释的段落。要改语言/措辞请新增一份实现，不要就地改写。
 */
enum class SidecarKind(val key: String) {
    TITLE("title"),
    MEMORY("memory"),
    SUMMARY("summary"),
    PLAN("plan"),
}

/**
 * 四种旁路能力的提示词构造器。
 *
 * 全部是纯字符串函数：不引用 Android 类型、不引用 `AppSettings` / `ChatViewModel` 等 UI 或配置对象，
 * 保持纯 JVM 可测（JVM 单测直接调用 [Default] 断言产物即可）。
 *
 * @property title 自动会话标题；参数是首轮用户问题与助手回答原文。
 * @property memory 记忆抽取；参数是既有记忆块与本次对话 transcript。
 * @property summary 上下文压缩；参数是已有摘要、本次新增对话 transcript、是否追加校验失败重试措辞。
 * @property plan 任务规划；参数是任务原文（目标）。
 */
data class SidecarPrompts(
    val title: (userText: String, assistantText: String) -> String,
    val memory: (existingBlock: String, transcript: String) -> String,
    val summary: (previousSummary: String?, transcript: String, strict: Boolean) -> String,
    val plan: (goal: String) -> String,
) {
    companion object {
        /**
         * 默认（中文）实现。
         *
         * 摘要的两个可变部分仍然取自 [ContextCompressor]：固定小节 [ContextCompressor.SUMMARY_SECTIONS]
         * 与重试措辞 [ContextCompressor.STRICT_HINT]。这两处必须与 `validateSummary` 的校验口径
         * 保持一致，故只在此处引用、不复制文本，避免两份文案各自漂移。
         */
        val Default: SidecarPrompts = SidecarPrompts(
            title = { userText, assistantText ->
                buildString {
                    append("请根据下面的首轮用户问题和助手回答，为这个会话生成一个简短、准确的标题。\n")
                    append("要求：使用与对话主要语言相同的语言；中文不超过 32 个汉字，其他语言不超过 7 个词；")
                    append("概括核心主题，不要复述整句话，不要加引号、编号、Markdown 或解释；只输出标题。\n\n")
                    append("用户问题：\n").append(userText.trim().take(1800)).append("\n\n")
                    append("助手回答：\n").append(assistantText.trim().take(2200))
                }
            },
            memory = { existingBlock, transcript ->
                buildString {
                    // 候选条数上限历史上来自 MEMORY_MAX_CANDIDATES（= 3），此处内联成字面量，
                    // 避免 sidecar 包反向依赖 data.repo / UI 层。
                    append("你的任务是从下面的对话里抽取值得长期记住的信息（0–3 条）。\n")
                    append("格式（每行一条，不要编号、不要解释）：类别 | 内容\n")
                    append("类别只能是 fact（客观事实）、pref（用户偏好）、project（项目状态）、other。\n")
                    append("只写有长期价值、下次对话还用得上的信息；寒暄、一次性任务、与当前记忆库重复的内容都不要写。")
                    append("与已有记忆是同一件事的新状态时，直接写新状态，不用管旧的怎么删。")
                    // 易变事实禁令（L2）：实测库内 278/1260 条（22.1%）正文带具体版本号，
                    // 这类快照几天就假，是「过期无用记忆」最大的单一来源。
                    append("不要记录会随时间变化的具体值：版本号、提交号、文件行数、大小、md5、")
                    append("测试用例数、耗时、内存占用等——这些应当查代码或现场实测，写进记忆只会很快过期。")
                    append("不要记录「正在进行中」「尚未完成」「待办」这类过程状态，它们不是长期结论。")
                    append("优先记录可复用的结论与判据（例如某工具的限制、某接口的口径），而不是某一次的结果快照。")
                    append("没有值得记的内容时只回复 NONE。\n\n")
                    append(existingBlock).append("\n\n对话：\n").append(transcript)
                }
            },
            summary = { previousSummary, transcript, strict ->
                buildString {
                    append("把下面这段对话压缩成结构化摘要，供后续对话作为背景参考。\n\n")
                    append("严格按下列小节输出，标题原样保留（含「## 」），顺序不要调整；")
                    append("没有内容的小节写「无」，不要省略、不要新增小节、不要写前言和后记：\n")
                    ContextCompressor.SUMMARY_SECTIONS.forEach { append("## ").append(it).append('\n') }
                    append("\n各小节要求：\n")
                    append("- 用户目标：用户最终要达成什么，含明确说出的偏好与约束。\n")
                    append("- 关键背景：继续干活必须先知道的事实（项目、环境、既有约定）。\n")
                    append("- 决定与结论：已经确认并采纳的做法；没确认的不要写进这一节。\n")
                    append("- 工具结果与产物：具体的文件名/函数名/路径/命令与关键输出行，产物指纹（版本号、md5 等）。\n")
                    append("- 错误与解决：报错原文与对应修法；没修好的写明现状。\n")
                    append("- 待办事项：尚未完成的事项，逐条列出。\n")
                    append("- 当前状态：一句话说明进展到哪一步。\n")
                    append("丢弃：寒暄、重复内容、进度提示、与结论无关的完整 stdout。\n")
                    val hasPrevious = !previousSummary.isNullOrBlank()
                    if (hasPrevious) {
                        append("已有摘要按同一小节结构合并重写，不要原样保留旧格式、不要把旧摘要整段复述。\n\n")
                        append("【已有摘要】\n").append(NativeToolTraceArchive.visibleSummary(previousSummary)).append("\n\n")
                        // 已归档的原生工具轨迹以可读形式进入摘要输入（签名等不透明字段已剥离），
                        // 让摘要模型保留「做过什么检索/读了什么页面」的上下文（1.23.32 补齐）。
                        NativeToolTraceArchive.readableActions(previousSummary).takeIf { it.isNotBlank() }?.let {
                            append("【已有摘要中的服务端原生工具调用（保留动作与查询词，供摘要参考）】\n")
                                .append(it).append("\n\n")
                        }
                    } else {
                        append('\n')
                    }
                    append("【新增对话】\n").append(transcript)
                    // strict = 上一次摘要校验失败后重试：末尾追加强约束措辞（位置与调用方拼接一致）。
                    if (strict) append(ContextCompressor.STRICT_HINT)
                }
            },
            plan = { goal ->
                buildString {
                    append("把下面这个任务拆成可执行的步骤清单。\n\n")
                    append("任务：\n").append(goal).append("\n\n")
                    append("要求：\n")
                    append("1. 只输出 JSON 数组，元素是步骤描述字符串；不要输出任何解释文字，也不要加 Markdown 代码围栏。\n")
                    append("2. 步骤按执行顺序排列，3 到 8 条；每条一句话，以动词开头，")
                    append("粒度到「一次工具调用」或「一次可交付的动作」。\n")
                    append("3. 不要重复任务原文，不要写总结性废话。\n")
                }
            }
        )
    }
}