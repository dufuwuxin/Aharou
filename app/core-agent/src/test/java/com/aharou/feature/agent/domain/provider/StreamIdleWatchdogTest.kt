package com.aharou.feature.agent.domain.provider

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 流式停滞由应用层看门狗按墙钟负责，不靠 OkHttp readTimeout：
 * 底层读超时必须为 0，否则会覆盖这里可配置的间隔阈值。
 *
 * 看门狗计时走真实时间（不继承调用方调度器），所以这里用短阈值实测，不推进虚拟时间。
 */
class StreamIdleWatchdogTest {

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun watchdog(timeoutMs: Long, closes: AtomicInteger) =
        StreamIdleWatchdog(scope, timeoutMs) { closes.incrementAndGet() }

    @Test(timeout = 10_000)
    fun `no close before the configured interval`() {
        val closes = AtomicInteger()
        val watchdog = watchdog(2_000L, closes)
        try {
            watchdog.touch()
            Thread.sleep(300L)
            assertEquals(0, closes.get())
        } finally {
            watchdog.cancel()
        }
    }

    @Test(timeout = 10_000)
    fun `a stalled stream is closed after the configured interval`() {
        val closes = AtomicInteger()
        val closed = CountDownLatch(1)
        val watchdog = StreamIdleWatchdog(scope, 150L) { closes.incrementAndGet(); closed.countDown() }
        try {
            watchdog.touch()
            assertEquals("停滞的流必须被看门狗关闭", true, closed.await(5, TimeUnit.SECONDS))
            assertEquals(1, closes.get())
        } finally {
            watchdog.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun `each chunk restarts the countdown`() {
        val closes = AtomicInteger()
        val closed = CountDownLatch(1)
        val watchdog = StreamIdleWatchdog(scope, 400L) { closes.incrementAndGet(); closed.countDown() }
        try {
            repeat(3) {
                watchdog.touch()
                Thread.sleep(150L)
            }
            assertEquals("持续有数据块的流不应被间隔阈值切断", 0, closes.get())
            assertEquals(true, closed.await(5, TimeUnit.SECONDS))
            assertEquals(1, closes.get())
        } finally {
            watchdog.cancel()
        }
    }

    @Test(timeout = 10_000)
    fun `zero disables the watchdog entirely`() {
        val closes = AtomicInteger()
        val watchdog = watchdog(0L, closes)
        try {
            watchdog.touch()
            Thread.sleep(300L)
            assertEquals("0 表示不限制，不能悄悄回退成某个默认阈值", 0, closes.get())
        } finally {
            watchdog.cancel()
        }
    }

    @Test(timeout = 10_000)
    fun `cancel stops a pending close`() {
        val closes = AtomicInteger()
        val watchdog = watchdog(400L, closes)
        watchdog.touch()
        Thread.sleep(150L)
        watchdog.cancel()
        Thread.sleep(600L)
        assertEquals(0, closes.get())
    }
}
