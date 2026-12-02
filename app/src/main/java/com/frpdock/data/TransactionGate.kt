package com.frpdock.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 「读当前值 → 算新值 → 提交」这段临界区的唯一实现。
 *
 * 为什么单独抽出来：这段逻辑的正确性只跟「互斥」有关，跟 Android、文件、frpc 都无关，
 * 抽成纯 Kotlin 之后可以直接在 JVM 单测里用真并发压它（`TransactionGateTest`）。
 * 留在 `TunnelRepository` 里的话，验证它就得先造一个 Context，于是这条最容易被并发
 * 破坏的代码反而永远没人测。
 *
 * 旧实现的坑：每条写路径各自 `_state.value` 读一次再 persist，两个 UI 协程并发时
 * 后一次会拿旧快照覆盖前一次（典型：连点两个开关，只有一个生效）。
 *
 * @param read 读当前值的快照
 * @param commit 提交新值（落盘 + 渲染 + 通知 frpc），在锁内、且仅在值真的变化时调用
 */
internal class TransactionGate<T>(
    private val read: () -> T,
    private val commit: suspend (T) -> Unit,
) {
    private val lock = Mutex()

    /**
     * @param block 返回 null 表示放弃这次修改（例如目标不存在、校验不过）；
     *              返回与原值相等的对象表示「什么也没变」，同样不触发 commit。
     * @return true = 已提交或确认无变化；false = 被 block 放弃
     */
    suspend fun run(block: (T) -> T?): Boolean = lock.withLock {
        val before = read()
        val after = block(before) ?: return@withLock false
        if (after == before) return@withLock true
        commit(after)
        true
    }

    /** 不经过 block，直接把整份快照写下去（撤销、外部载入用）。 */
    suspend fun commitDirect(value: T) = lock.withLock { commit(value) }
}
