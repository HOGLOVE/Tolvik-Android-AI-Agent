package com.mobileagent.data.repo

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 按 [keyOf] 取出后被 [item] 覆盖，没有则追加到末尾（保持原顺序）。 */
internal fun <T> replaceOrAppend(list: List<T>, keyOf: (T) -> String, key: String, item: T): List<T> {
    var replaced = false
    val out = ArrayList<T>(list.size + 1)
    for (element in list) {
        if (!replaced && keyOf(element) == key) {
            out.add(item)
            replaced = true
        } else {
            out.add(element)
        }
    }
    if (!replaced) out.add(item)
    return out
}

/** 去掉所有 [keyOf] 等于 [key] 的项。 */
internal fun <T> removeAllBy(list: List<T>, keyOf: (T) -> String, key: String): List<T> =
    list.filterNot { keyOf(it) == key }

/**
 * 一份「内存清单 + 持久化」的组合，写操作整段互斥。
 *
 * 为什么需要它：扩展清单原来是裸 `var servers: List<...>`，每个写方法都是
 * 「读旧值 → filterNot + 追加 → 赋值 → store.setXxx」。两个协程并发进来时后写者
 * 用的是自己读到的**过期快照**，会把前者的新增条目整条抹掉（并发保存两个 MCP 服务只剩一个）。
 *
 * 约定：**持锁期间只做内存合并与落盘**。慢操作（网络 / 起子进程）必须放在
 * [replaceIfPresent] 的 [transform] 里——它在锁外执行。
 */
internal class ExtensionListHolder<T>(
    private val keyOf: (T) -> String,
    private val persist: suspend (List<T>) -> Unit
) {
    @Volatile
    var items: List<T> = emptyList()
        private set

    private val mutex = Mutex()

    /** 无锁读（@Volatile 保证可见性即可，调用方不做读-改-写）。 */
    fun snapshot(): List<T> = items

    /** 用外部来源（磁盘）整体覆盖，同样走锁，避免与写操作交错。 */
    suspend fun reset(next: List<T>) {
        mutex.withLock { items = next }
    }

    /** 存在则替换、不存在则追加，然后落盘。 */
    suspend fun upsert(item: T) {
        val key = keyOf(item)
        mutex.withLock {
            items = replaceOrAppend(items, keyOf, key, item)
            persist(items)
        }
    }

    /** 整表重算后落盘（按名字合并这类需要一次看到全表的写操作用它，避免逐条 persist）。 */
    suspend fun update(transform: (List<T>) -> List<T>) {
        mutex.withLock {
            items = transform(items)
            persist(items)
        }
    }

    /** 删除并返回被删项（不存在返回 null）。 */
    suspend fun remove(key: String): T? = mutex.withLock {
        val old = items.firstOrNull { keyOf(it) == key }
        items = removeAllBy(items, keyOf, key)
        persist(items)
        old
    }

    /**
     * 取出当前项 → **在锁外**算出新值 → 回锁写回。
     *
     * [transform] 里可能等待网络；若持锁执行，一次慢请求会把所有扩展操作串行堵死。
     * 回锁时若该项已被删除，返回 null 且不写回——否则会把用户刚删掉的条目复活。
     */
    suspend fun replaceIfPresent(key: String, transform: suspend (T) -> T): T? {
        val base = mutex.withLock { items.firstOrNull { keyOf(it) == key } } ?: return null
        val next = transform(base)
        return mutex.withLock {
            if (items.none { keyOf(it) == key }) return@withLock null
            items = replaceOrAppend(items, keyOf, key, next)
            persist(items)
            next
        }
    }
}
