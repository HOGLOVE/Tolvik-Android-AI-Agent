package com.mobileagent.ui.chat

import com.mobileagent.agent.SubAgentRun

/**
 * 气泡内要渲染的一张子代理卡片。
 *
 * 1.21.45：卡片从对话列表尾部搬进发起它的助手气泡，所以先要把「全局 run 流」
 * 切成「这条消息名下的卡片」。团队仍按 teamId 收成一张（一次 run_team 出 6 张卡
 * 会把消息顶飞），独立子代理各占一张。
 */
sealed interface SubAgentCardRef {
    /** 独立子代理（spawn_agent）。 */
    data class Single(val run: SubAgentRun) : SubAgentCardRef

    /** 一次 run_team 的全部成员，合成一张卡；[title] 取首个成员的任务首行。 */
    data class Team(
        val teamId: Long,
        val title: String,
        val members: List<SubAgentRun>
    ) : SubAgentCardRef
}

/**
 * 取某条助手消息名下应显示的卡片：属于这条消息的 run 再按 [toCards] 分组。
 *
 * 只认 [SubAgentRun.ownerMessageId] 严格相等的 run；归属未知（null）的不在这里出现，
 * 由 [orphanCards] 兜底渲染在列表尾部——宁可位置旧，也不要错挂到别人气泡下。
 */
fun List<SubAgentRun>.cardsFor(messageId: Long): List<SubAgentCardRef> =
    filter { it.ownerMessageId == messageId }.toCards()

/**
 * 取一组助手消息（同一 AssistantRun 的全部轮次）名下的卡片。
 *
 * 合并组必须按整组裁：逐条裁完再拼会把同一个 teamId 的成员拆成多张团队卡。
 */
fun List<SubAgentRun>.cardsForAll(messageIds: List<Long>): List<SubAgentCardRef> {
    if (messageIds.isEmpty()) return emptyList()
    val ids = messageIds.toSet()
    return filter { it.ownerMessageId != null && it.ownerMessageId in ids }.toCards()
}

/**
 * 归属未知的卡片（[SubAgentRun.ownerMessageId] 为 null）。
 *
 * 出现在两种情况：卡片功能上线前的旧运行、以及直接构造 [SubAgentRun] 的测试。
 * 它们仍按老办法渲染在列表尾部，因为无法判断属于哪条消息。
 */
fun List<SubAgentRun>.orphanCards(): List<SubAgentCardRef> =
    filter { it.ownerMessageId == null }.toCards()

/**
 * 把一组 run 切成卡片：[Single] 在前、[Team] 在后，各自按 id 升序。
 *
 * 固定排序的原因：[SubAgentRun] 流按完成顺序收缩（旧条目会被裁掉），
 * 直接沿用列表顺序会让卡片在运行中「换位」。
 */
internal fun List<SubAgentRun>.toCards(): List<SubAgentCardRef> {
    if (isEmpty()) return emptyList()
    val singles = filter { it.teamId == null }
        .sortedBy { it.id }
        .map { SubAgentCardRef.Single(it) }
    val teams = mapNotNull { run -> run.teamId?.let { it to run } }
        .groupBy({ it.first }, { it.second })
        .toSortedMap()
        .map { (teamId, members) ->
            val sorted = members.sortedBy { it.id }
            SubAgentCardRef.Team(
                teamId = teamId,
                title = sorted.firstOrNull()?.task?.lineSequence()
                    ?.firstOrNull { it.isNotBlank() }
                    ?.trim()
                    .orEmpty(),
                members = sorted
            )
        }
    return singles + teams
}

/** 列表项稳定 key（仅兜底渲染用）。 */
internal fun SubAgentCardRef.listKey(): String = when (this) {
    is SubAgentCardRef.Single -> "subagent-${run.id}"
    is SubAgentCardRef.Team -> "team-$teamId"
}

/** 某张子代理卡片归属的发起消息 ID 集合。 */
internal fun SubAgentCardRef.ownerMessageIds(): Set<Long> = when (this) {
    is SubAgentCardRef.Single -> setOfNotNull(run.ownerMessageId)
    is SubAgentCardRef.Team -> members.mapNotNull { it.ownerMessageId }.toSet()
}

/** 按 [ToolBlock] 切分后的子代理卡片分布。 */
internal data class BlockSubAgentPartition(
    val byBlockIndex: Map<Int, List<SubAgentCardRef>>,
    val unmatched: List<SubAgentCardRef>
)

/**
 * 将整组消息派出的子代理卡片按发起它们的 [ToolBlock] 归属分桶：
 * - 每张卡片按 [ownerMessageIds] 匹配首个包含该消息的 [ToolBlock]，保证同一卡片只归属一个块；
 * - 未命中任何块（如 finalRound 发起或归属消息不在中间块）的卡片进入 [BlockSubAgentPartition.unmatched] 兜底。
 */
internal fun partitionSubAgentCardsByBlock(
    blocks: List<ToolBlock>,
    cards: List<SubAgentCardRef>
): BlockSubAgentPartition {
    if (cards.isEmpty() || blocks.isEmpty()) {
        return BlockSubAgentPartition(byBlockIndex = emptyMap(), unmatched = cards)
    }
    val blockMessageIds = blocks.associate { block ->
        block.index to block.rounds.map { it.message.id }.toSet()
    }
    val grouped = LinkedHashMap<Int, MutableList<SubAgentCardRef>>()
    val unmatched = mutableListOf<SubAgentCardRef>()
    for (card in cards) {
        val owners = card.ownerMessageIds()
        val matchedBlock = if (owners.isEmpty()) null else {
            blocks.firstOrNull { block ->
                val ids = blockMessageIds[block.index].orEmpty()
                owners.any { it in ids }
            }
        }
        if (matchedBlock != null) {
            grouped.getOrPut(matchedBlock.index) { mutableListOf() }.add(card)
        } else {
            unmatched.add(card)
        }
    }
    return BlockSubAgentPartition(
        byBlockIndex = grouped.mapValues { it.value.toList() },
        unmatched = unmatched
    )
}
