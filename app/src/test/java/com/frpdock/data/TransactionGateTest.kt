package com.frpdock.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 写事务的门必须真的互斥。
 *
 * 这段是审计里最容易「看着没问题、实际丢更新」的一处：旧实现每条写路径各自读一次
 * `_state.value` 再 persist，两个协程并发时后一次用旧快照覆盖前一次（UI 上的表现是
 * 连点两个隧道开关只有一个生效）。所以这里不用 mock、不用假 Dispatcher，直接开真并发压。
 *
 * 用 AtomicReference 模拟 `_state.value`（真身是 MutableStateFlow，同样是并发安全的读快照）。
 */
class TransactionGateTest {

    private data class Counter(val n: Int = 0, val tag: String = "")

    @Test
    fun `concurrent read-modify-write loses nothing`() = runBlocking {
        val state = AtomicReference(Counter())
        val committed = AtomicInteger(0)
        val gate = TransactionGate(
            read = { state.get() },
            commit = { next ->
                // commit 里在锁内累加并写回；锁若失效，这里的计数就会小于操作次数。
                committed.incrementAndGet()
                state.set(next)
            },
        )

        val workers = 64
        val perWorker = 25
        (1..workers).map {
            async(Dispatchers.Default) {
                repeat(perWorker) {
                    gate.run { cur -> cur.copy(n = cur.n + 1) }
                }
            }
        }.awaitAll()

        assertEquals(workers * perWorker, state.get().n)
        assertEquals(workers * perWorker, committed.get())
    }

    @Test
    fun `block returning null neither commits nor changes value`() = runBlocking {
        val state = AtomicReference(Counter(n = 7))
        val committed = AtomicInteger(0)
        val gate = TransactionGate(read = { state.get() }, commit = { state.set(it); committed.incrementAndGet() })

        val ok = gate.run { null }

        assertFalse(ok)
        assertEquals(0, committed.get())
        assertEquals(7, state.get().n)
    }

    @Test
    fun `block returning an equal value does not commit`() = runBlocking {
        val state = AtomicReference(Counter(n = 3, tag = "a"))
        val committed = AtomicInteger(0)
        val gate = TransactionGate(read = { state.get() }, commit = { state.set(it); committed.incrementAndGet() })

        // 复制一份等值对象：data class 的 equals 为真 → 视为「什么也没变」，不该写盘。
        val ok = gate.run { it.copy() }

        assertTrue(ok)
        assertEquals(0, committed.get())
        assertEquals(3, state.get().n)
    }

    @Test
    fun `concurrent writers on different fields both survive`() = runBlocking {
        // 比"计数器 +1"更贴近真实场景：两个协程改同一对象的不同部分，
        // 谁拿旧快照覆盖谁就会让另一方凭空消失。
        val state = AtomicReference(Counter())
        val gate = TransactionGate(read = { state.get() }, commit = { state.set(it) })

        val a = async(Dispatchers.Default) {
            repeat(50) { gate.run { cur -> cur.copy(n = cur.n + 1) } }
        }
        val b = async(Dispatchers.Default) {
            repeat(50) { i -> gate.run { cur -> cur.copy(tag = "t$i") } }
        }
        a.await(); b.await()

        assertEquals(50, state.get().n)
        assertEquals("t49", state.get().tag)
    }
}
