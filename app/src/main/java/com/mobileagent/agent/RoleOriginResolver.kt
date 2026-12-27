package com.mobileagent.agent

/**
 * 三层角色来源的合并器（1.23.105）。
 *
 * 为什么需要它：内置、分发（技能/插件包里的 `.md`）、用户三层会同时存在同 id 的角色。
 * 如果只是把三个列表拼起来交给 [renderAvailableRoles]，模型会看到两个同名条目、`byIdOrNull`
 * 也只能随机命中一个；更糟的是用户改了「自己的」角色却发现没生效——因为低层那份先被取到了。
 * 所以合并必须集中在一个纯函数里，让「谁盖谁」有唯一答案。
 *
 * 优先级 **USER > DISTRIBUTED > BUILTIN**，理由与 [RoleOrigin] 的写权限边界一致：
 * 用户显式配置的意图最强；分发层是随包来的默认值；内置层是最后的兜底。
 * 反过来（低层优先）会让用户永远改不掉随包带来的角色，设置页就成了摆设。
 */
object RoleOriginResolver {

    /**
     * [roles] 已按「用户 → 分发 → 内置」排好序、按 id 去重且剔除空 id；
     * [shadowedIds] 是被更高层盖掉的 id（供设置页提示「该角色已被你自己的版本覆盖」）。
     */
    data class Resolved(val roles: List<SubAgentRole>, val shadowedIds: Set<String>)

    /**
     * 合并三层角色。
     *
     * 实现是「从高层往低层扫，先到先占 id」：高层先把自己的 id 记进 claimed，低层同 id 的条目
     * 就只能进 [Resolved.shadowedIds]。这样一次遍历就同时得到顺序与遮蔽集，不需要先分组再排序。
     *
     * 空 id（[SubAgentRole.isUsable] 为 false）直接丢弃且**不记入** shadowedIds：
     * 它不是「被遮蔽」，而是本来就无法寻址的脏数据，记进去只会让设置页显示一堆无名提示。
     * 同层内重复 id 同样按先到先得处理（保留第一个），否则 byIdOrNull 的命中结果不确定。
     */
    fun resolve(
        builtin: List<SubAgentRole>,
        distributed: List<SubAgentRole>,
        user: List<SubAgentRole>
    ): Resolved {
        val shadowed = linkedSetOf<String>()
        val claimed = HashSet<String>()

        fun take(layer: List<SubAgentRole>): List<SubAgentRole> {
            val kept = ArrayList<SubAgentRole>(layer.size)
            layer.forEach { role ->
                if (!role.isUsable) return@forEach
                if (claimed.add(role.id)) kept += role else shadowed += role.id
            }
            return kept
        }

        val users = take(user)
        val dist = take(distributed)
        val built = take(builtin)
        return Resolved(roles = users + dist + built, shadowedIds = shadowed)
    }
}
