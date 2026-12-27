package com.mobileagent.agent

import com.mobileagent.model.AppLanguage
import java.util.Locale

/**
 * 生成「输出语言」指令（纯函数，便于单测）。
 *
 * 为什么需要：`Brevity` 里那句「用户用什么语言提问就用什么语言回答」只约束用户可见的
 * 正文。模型与实际用户的可见交互里还有**思考段（reasoning）**——它是折叠的、不经模型
 * 复核，只受 system 提示词影响，所以会出现「正文中文、思考段全英文」的割裂。这里按
 * 用户显式选择的界面语言补一条独立指令，比指望模型从上一轮正文推断更可靠。
 *
 * `SYSTEM`（跟随系统）不能落到「中文」上：英文系统用户会看到中文正文。
 */
object OutputLanguage {

    const val CHINESE = "输出语言：用户界面语言是简体中文。正文与思考段（reasoning）都必须使用简体中文；" +
        "引用代码、命令、文件路径、报错原文时保持原文，不要翻译。"

    const val ENGLISH = "Output language: The UI language is English. Both the response body and reasoning must be in English; " +
        "keep code, commands, file paths, and raw error messages verbatim without translating them."

    /**
     * @param language 用户显式选择的界面语言
     * @param systemLocaleTag 系统语言标签（如 `zh-CN`/`en-US`），仅在 [AppLanguage.SYSTEM] 时使用
     */
    fun instruction(language: AppLanguage, systemLocaleTag: String): String = when (language) {
        AppLanguage.ZH -> CHINESE
        AppLanguage.EN -> ENGLISH
        AppLanguage.SYSTEM -> if (isChineseTag(systemLocaleTag)) CHINESE else ENGLISH
    }

    /** `zh`/`zh-CN`/`zh-Hans-CN` 都算中文；大小写与分隔符不敏感。 */
    fun isChineseTag(tag: String): Boolean {
        val primary = tag.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        return primary == "zh"
    }
}
