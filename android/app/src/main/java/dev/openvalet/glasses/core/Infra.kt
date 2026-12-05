package dev.openvalet.glasses.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

interface Logger {
    fun d(tag: String, msg: String)
    fun i(tag: String, msg: String)
    fun w(tag: String, msg: String, t: Throwable? = null)
    fun e(tag: String, msg: String, t: Throwable? = null)
}

interface Clock {
    /** Wall clock, epoch ms (frame_captured_at). */
    fun nowMs(): Long
    /** Monotonic ms (timelines, timeouts). */
    fun elapsedMs(): Long
}

interface DispatcherProvider {
    val main: CoroutineDispatcher
    val core: CoroutineDispatcher      // single-threaded actor dispatcher
    val default: CoroutineDispatcher
    val io: CoroutineDispatcher
}

object DefaultDispatchers : DispatcherProvider {
    override val main: CoroutineDispatcher = Dispatchers.Main.immediate
    override val core: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)
    override val default: CoroutineDispatcher = Dispatchers.Default
    override val io: CoroutineDispatcher = Dispatchers.IO
}
