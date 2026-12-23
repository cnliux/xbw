package com.xbw.tv

import com.xbw.tv.util.runSuspendCatching
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [runSuspendCatching] 的核心契约：普通异常进 Result，取消异常必须原样抛出
 * （被吞掉会让已取消的任务回写 UI 状态）。
 */
class CoroutinesTest {

    @Test
    fun `success keeps value`() {
        assertEquals(2, runSuspendCatching { 1 + 1 }.getOrNull())
    }

    @Test
    fun `ordinary exception becomes failure`() {
        val r = runSuspendCatching<Int> { throw IllegalStateException("boom") }
        assertTrue(r.isFailure)
        assertEquals("boom", r.exceptionOrNull()?.message)
    }

    @Test
    fun `cancellation is rethrown`() {
        try {
            runSuspendCatching<Int> { throw CancellationException("cancelled") }
            fail("CancellationException 必须原样抛出")
        } catch (expected: CancellationException) {
            assertEquals("cancelled", expected.message)
        }
    }
}
