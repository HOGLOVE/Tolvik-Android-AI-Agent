package com.mobileagent.device

/** 以较高权限执行 shell 命令的执行器（Shizuku / Root 各自实现）。 */
interface ShellExecutor {

    fun isReady(): Boolean

    /** 返回退出码与合并后的 stdout/stderr。 */
    suspend fun exec(command: String): Pair<Int, String>
}
