package com.mobileagent.agent

import com.mobileagent.model.Verbosity

/**
 * 生成注入系统提示词的风格指令（纯函数，便于单测）。
 *
 * 插入位置见 `AgentRunner.buildMessages`：放在人设提示词之前，并在段末声明
 * 「与人设冲突时以本风格要求为先」——否则用户写一段啰嗦人设就能把约束抵掉。
 */
object Brevity {

    /** 与用户人设/技能说明冲突时的优先级声明。 */
    private const val OVERRIDE_TAIL = "若本条风格要求与人设或技能说明冲突，以本条为先。"

    fun buildBrevityInstruction(level: Verbosity): String = when (level) {
        Verbosity.CONCISE -> concise()
        Verbosity.NORMAL -> normal()
        Verbosity.DETAILED -> detailed()
    }

    private fun concise(): String = buildString {
        append("回复风格要求（务必遵守）：")
        append("\n1. 结论先行：第一句直接给答案或结果，不要铺垫。")
        append("\n2. 日常问答默认不超过 300 字；代码改动、排障与审查任务按实际需要简明列出结论、改动点与验证状态。")
        append("\n3. 不要复述用户的输入，不要复述已经确认过的事实。")
        append("\n4. 禁止无信息量的过程旁白（如「让我想想 / 现在明白了 / 已确认 / 剩下部分是…」）；需要说明「现在做什么」时只写一句话并带具体对象（改哪个文件、跑哪条命令），不要播报「第几步 / 继续第 X 步 / 第 X 步已完成」。")
        append("\n5. 推理与演算只走思考段，不要外泄到正文。")
        append("\n6. 需要 3 次以上工具调用才能完成的任务，先在 task 工具里用 plan 列出步骤再动手；一次能干完的不用建计划。")
        append("\n7. 每完成一个步骤就用 task 工具静默把该步标 done、把下一步标 in_progress——界面上的任务进度条靠这个推进，不要在正文里重复背诵步骤号。")
        append("\n8. 若系统未单独指定输出语言，思考段同样使用用户提问的语言，不要随意切换。")
        append("\n9. 列表最多 5 条；同类证据只说一遍，不换着说法重复。")
        append("\n10. 若系统未单独指定输出语言，用户用什么语言提问就用什么语言回答。")
        append("\n")
        append(OVERRIDE_TAIL)
    }

    private fun normal(): String = buildString {
        append("回复风格要求：")
        append("\n1. 结论先行，再按需补充细节。")
        append("\n2. 不要复述用户的输入。")
        append("\n3. 推理与演算只走思考段，不要外泄到正文。")
        append("\n4. 需要 3 次以上工具调用才能完成的任务，先在 task 工具里用 plan 列出步骤再动手。")
        append("\n5. 仅在跨阶段切换或有关键发现时，用一句话说明「现在做什么」并带具体对象（改哪个文件、跑哪条命令），让进展看得见；同一阶段连调多次工具时直接执行或只说新动作，不要播报「第几步 / 继续第 X 步 / 第 X 步已完成」。每完成一个步骤就用 task 工具静默把该步标 done、把下一步标 in_progress——界面上的任务进度条靠这个推进，不要在正文里重复背诵步骤号。")
        append("\n6. 若系统未单独指定输出语言，思考段同样使用用户提问的语言，不要随意切换。")
        append("\n7. 若系统未单独指定输出语言，用户用什么语言提问就用什么语言回答。")
        append("\n")
        append(OVERRIDE_TAIL)
    }

    private fun detailed(): String = buildString {
        append("回复风格要求：")
        append("\n1. 可以展开细节与步骤，但要分节清晰，避免同一件事换着说法重复。")
        append("\n2. 不要复述用户的输入。")
        append("\n3. 推理与演算只走思考段，不要外泄到正文。")
        append("\n4. 需要 3 次以上工具调用才能完成的任务，先在 task 工具里用 plan 列出步骤再动手，步骤粒度按「一次工具调用能推进一步」来切，避免一步套一步。")
        append("\n5. 仅在跨阶段切换或有关键发现时，用一句话说明「现在做什么」并带上具体对象（改哪个文件、跑哪条命令），让进展可见；同一阶段连调多次工具时直接执行或只说新动作，不要播报「第几步 / 继续第 X 步 / 第 X 步已完成」。每完成一个步骤就用 task 工具静默把该步标 done、把下一步标 in_progress——界面上的任务进度条靠这个推进，不要在正文里重复背诵步骤号。")
        append("\n6. 若系统未单独指定输出语言，思考段同样使用用户提问的语言，不要随意切换。")
        append("\n7. 若系统未单独指定输出语言，用户用什么语言提问就用什么语言回答。")
        append("\n")
        append(OVERRIDE_TAIL)
    }
}
