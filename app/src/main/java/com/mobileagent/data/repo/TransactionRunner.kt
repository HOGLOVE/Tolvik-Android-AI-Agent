package com.mobileagent.data.repo

import androidx.room.RoomDatabase
import androidx.room.withTransaction

/**
 * 仓库层的事务入口（1.23.13）。
 *
 * ChatRepository 只持有 DAO、没有数据库句柄，却有「先插会话再逐条复制消息」「删会话连带清任务状态」
 * 这类必须原子完成的多步写。这里把事务抽成接口：单测默认 [Direct] 直通，不依赖 Room；
 * 生产由 [RoomTransactionRunner] 落到 `withTransaction`。
 */
interface TransactionRunner {
    suspend fun <T> run(block: suspend () -> T): T

    /** 不开事务，直接执行（单测默认）。 */
    object Direct : TransactionRunner {
        override suspend fun <T> run(block: suspend () -> T): T = block()
    }
}

class RoomTransactionRunner(private val database: RoomDatabase) : TransactionRunner {
    override suspend fun <T> run(block: suspend () -> T): T = database.withTransaction { block() }
}
