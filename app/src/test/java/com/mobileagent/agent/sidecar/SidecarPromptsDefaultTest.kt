package com.mobileagent.agent.sidecar

import com.mobileagent.agent.ContextCompressor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SidecarPrompts.Default] 的锚点回归网。
 *
 * 这四段文案直接决定旁路任务的产出形态（标题长短、候选条数、摘要小节、步骤粒度），
 * 却没有任何类型能约束「结构锚点还在不在」：有人顺手改一个标点或删一行，
 * 编译照样过、主对话照样能聊，只有线上才表现为「标题变成一段解释」「摘要反复校验失败」。
 * 所以这里对**锚点词**做断言，而不是做整段快照比对——整段快照会把「措辞优化」也变成红灯。
 *
 * 另两条口径单独覆盖：
 * 1. `strict` 重试措辞只能出现在**末尾且一次**（位置错了会被后面的大段转录冲淡）；
 * 2. 入参素材（用户问题 / 助手回答 / 既有记忆块 / 转录 / 任务原文）必须原样出现在产物里，
 *    否则模型拿到的只有指令、没有材料。
 */
class SidecarPromptsDefaultTest {

    private val prompts = SidecarPrompts.Default

    @Test
    fun `四段默认文本的关键锚点存在`() {
        val title = prompts.title("用户问题原文", "助手回答原文")
        assertTrue(
            "标题提示词必须仍然在要一个「标题」，否则模型会回一段解释：\n$title",
            title.contains("标题")
        )

        val memory = prompts.memory("【已有记忆】无", "用户: 你好")
        assertTrue(
            "候选行格式（类别 | 内容）靠这句话约束，删了解析口径就全落到 other：\n$memory",
            memory.contains("类别只能是 fact")
        )
        assertTrue(
            "没有可记内容时必须回 NONE，否则解析出噪声候选：\n$memory",
            memory.contains("没有值得记的内容时只回复 NONE")
        )

        val summary = prompts.summary(null, "用户: 你好", false)
        assertTrue(
            "「【新增对话】」是新增转录块的唯一分隔锚点：\n$summary",
            summary.contains("【新增对话】")
        )
        // 小节标题必须带「## 」前缀：validateSummary 是按 `## $section` 存的。
        ContextCompressor.SUMMARY_SECTIONS.forEach { section ->
            assertTrue(
                "摘要小节「$section」是 validateSummary 的结构锚点，缺一个就永远校验不过：\n$summary",
                summary.contains("## $section")
            )
        }

        val plan = prompts.plan("把台灯打开")
        assertTrue("规划提示词必须仍然在要「步骤」：\n$plan", plan.contains("步骤"))
    }

    @Test
    fun `strict 措辞只在末尾出现一次`() {
        val hint = ContextCompressor.STRICT_HINT
        val loose = prompts.summary(null, "用户: 你好", false)
        assertFalse(
            "非 strict 也追加重试措辞，会让模型误以为上次已经失败过：\n$loose",
            loose.endsWith(hint)
        )
        assertEquals("非 strict 一次都不该出现", 0, loose.split(hint).size - 1)

        val strict = prompts.summary(null, "用户: 你好", true)
        assertTrue(
            "重试措辞必须在末尾：放到转录前面会被大段正文冲淡：\n$strict",
            strict.endsWith(hint)
        )
        assertEquals(
            "只能出现一次；重复追加会让同一句话自我稀释，也白烧长度",
            1,
            strict.split(hint).size - 1
        )
    }

    /**
     * L2 易变事实禁令：实测库内 278/1260 条（22.1%）正文带具体版本号，是过期记忆最大单一来源。
     * 这几句一旦被删掉，抽取模型会重新开始记录版本号/行数这类快照。
     */
    @Test
    fun `记忆抽取提示词禁止易变事实`() {
        val memory = prompts.memory("【已有记忆】无", "用户: 1.23.102 修好了")
        assertTrue(
            "必须明确禁止版本号/提交号等易变值，否则记忆库会重新堆满会过期的快照：\n$memory",
            memory.contains("不要记录会随时间变化的具体值")
        )
        assertTrue(
            "必须点名版本号与提交号，只说「易变」模型不一定懂：\n$memory",
            memory.contains("版本号") && memory.contains("提交号")
        )
        assertTrue(
            "行数/md5/用例数这类构建产物快照也要点名：\n$memory",
            memory.contains("文件行数") && memory.contains("md5") && memory.contains("测试用例数")
        )
        assertTrue(
            "「进行中/尚未完成」的过程状态不是长期结论，必须排除：\n$memory",
            memory.contains("正在进行中") && memory.contains("尚未完成")
        )
        assertTrue(
            "要给正例：记录可复用结论与判据而非当次快照：\n$memory",
            memory.contains("优先记录可复用的结论与判据")
        )
    }

    @Test
    fun `入参素材原样出现在产物里`() {        val userText = "帮我把 SidecarPrompts 的默认文案补成单测"
        val assistantText = "先断言锚点，再断言 strict 的追加位置。"
        val title = prompts.title(userText, assistantText)
        assertTrue("标题产物必须含用户问题原文（模型要据此概括）", title.contains(userText))
        assertTrue("标题产物必须含助手回答原文", title.contains(assistantText))

        val existingBlock = "fact | 用户偏好深色主题"
        val transcript = "用户: 我们改用侧栏导航\n助手: 好，我改"
        val memory = prompts.memory(existingBlock, transcript)
        assertTrue("既有记忆块必须进产物，否则模型无法判重/判覆盖", memory.contains(existingBlock))
        assertTrue("本次转录必须进产物", memory.contains(transcript))

        val goal = "给 sidecar 包补齐单测"
        val plan = prompts.plan(goal)
        assertTrue("任务原文必须进规划产物，否则拆出来的是别的任务", plan.contains(goal))
    }
}