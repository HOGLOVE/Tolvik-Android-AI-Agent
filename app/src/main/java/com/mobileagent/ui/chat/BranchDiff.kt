package com.mobileagent.ui.chat

import com.mobileagent.model.MessageEntity

/** 两个会话的消息差异：公共前缀条数 + 各自独有的尾部。 */
data class MessageDiff(
    val commonCount: Int,
    val baseOnly: List<MessageEntity>,
    val branchOnly: List<MessageEntity>
) {
    val hasDifference: Boolean get() = baseOnly.isNotEmpty() || branchOnly.isNotEmpty()
}

/** 分支对比页的状态。 */
data class BranchDiffState(
    val baseTitle: String,
    val branchTitle: String,
    val diff: MessageDiff
)

/**
 * 对齐两个会话的消息序列：先求出「角色 + 内容」都相同的公共前缀，
 * 其余各自归到一侧（分支通常就是从前缀之后开始分叉）。
 */
fun diffMessages(base: List<MessageEntity>, branch: List<MessageEntity>): MessageDiff {
    var common = 0
    while (common < base.size && common < branch.size) {
        val a = base[common]
        val b = branch[common]
        if (a.role == b.role && a.content == b.content) common++ else break
    }
    return MessageDiff(
        commonCount = common,
        baseOnly = base.drop(common),
        branchOnly = branch.drop(common)
    )
}
