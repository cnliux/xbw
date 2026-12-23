package com.xbw.tv.util

import kotlinx.coroutines.CancellationException

/**
 * 与 [runCatching] 相同，但把 [CancellationException] 原样抛出。
 *
 * 协程被取消时，Kotlin 的取消也是以 CancellationException 形式从挂起点抛出的；
 * [runCatching] 会把它当成普通失败吞掉，于是：
 *  - 已取消的旧任务继续走 `onFailure`，把「已取消」写成 UI 错误提示；
 *  - 新任务已经开始的加载/搜索状态被旧任务覆盖（闪错误、结果回跳）。
 *
 * 所有「协程里包一层 runCatching 再 onFailure 改 UI」的地方都应改用本函数。
 */
inline fun <T> runSuspendCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }
