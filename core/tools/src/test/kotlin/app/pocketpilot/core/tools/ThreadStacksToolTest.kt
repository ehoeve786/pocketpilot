package app.pocketpilot.core.tools

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ThreadStacksToolTest {
    private val spin = listOf("app.pocketpilot.Spin.loop(Spin.kt:10)", "kotlinx.coroutines.DispatchedTask.run(DispatchedTask.kt:1)")
    private val other = listOf("app.pocketpilot.Other.work(Other.kt:5)")
    private val parked = listOf("jdk.internal.misc.Unsafe.park(Native Method)")

    private fun t(
        name: String,
        state: Thread.State,
        frames: List<String>,
    ) = ThreadSnapshot(name, state, frames)

    private val samples =
        listOf(
            listOf(
                t("DefaultDispatcher-worker-1", Thread.State.RUNNABLE, spin),
                t("DefaultDispatcher-worker-2", Thread.State.TIMED_WAITING, parked),
                t("main", Thread.State.RUNNABLE, other),
            ),
            listOf(
                t("DefaultDispatcher-worker-1", Thread.State.TIMED_WAITING, parked),
                t("DefaultDispatcher-worker-2", Thread.State.RUNNABLE, spin),
                t("main", Thread.State.RUNNABLE, other),
            ),
            listOf(
                t("DefaultDispatcher-worker-1", Thread.State.RUNNABLE, other),
                t("DefaultDispatcher-worker-2", Thread.State.RUNNABLE, spin),
            ),
        )

    @Test
    fun `running pool stacks are grouped, most seen first, across threads`() {
        val text = ThreadStacksTool.report(samples, ThreadStacksTool.DEFAULT_PREFIX, frames = 25)

        val header = "3 samples of threads named DefaultDispatcher*: 2 threads seen, 4 running thread-samples (1.3 per sample)."
        assertTrue(text.startsWith(header), text)
        val first = text.indexOf("#1: seen 3 times on 2 threads (RUNNABLE)")
        val second = text.indexOf("#2: seen 1 times on 1 threads (RUNNABLE)")
        assertTrue(first in 0 until second, text)
        assertTrue(text.indexOf("at app.pocketpilot.Spin.loop(Spin.kt:10)") in first until second, text)
        assertFalse(text.contains("Unsafe.park"), "waiting threads are left out by default")
    }

    @Test
    fun `other threads are left out by the prefix and all threads are read with an empty one`() {
        val pool = ThreadStacksTool.report(samples, ThreadStacksTool.DEFAULT_PREFIX, frames = 25)
        assertEquals(1, Regex("Other.work").findAll(pool).count(), "worker-1's Other.work counts, main's does not")

        val everything = ThreadStacksTool.report(samples, "", frames = 25)
        assertTrue(everything.contains("3 threads seen"), everything)
        assertTrue(everything.contains("seen 3 times on 2 threads"), everything)
    }

    @Test
    fun `stacks that differ only below the frame limit are grouped together`() {
        val deep =
            listOf(
                listOf(t("DefaultDispatcher-worker-1", Thread.State.RUNNABLE, listOf("a", "b", "c1"))),
                listOf(t("DefaultDispatcher-worker-1", Thread.State.RUNNABLE, listOf("a", "b", "c2"))),
            )
        val text = ThreadStacksTool.report(deep, ThreadStacksTool.DEFAULT_PREFIX, frames = 2)
        assertTrue(text.contains("#1: seen 2 times on 1 threads"), text)
        assertFalse(text.contains("c1"), text)
    }

    @Test
    fun `a quiet pool says so, and all lists the waiting threads`() {
        val quiet = listOf(listOf(t("DefaultDispatcher-worker-1", Thread.State.TIMED_WAITING, parked)))
        assertTrue(ThreadStacksTool.report(quiet, ThreadStacksTool.DEFAULT_PREFIX, 25).contains("No matching thread was running"))
        assertTrue(ThreadStacksTool.report(quiet, ThreadStacksTool.DEFAULT_PREFIX, 25, all = true).contains("Unsafe.park"))
    }

    @Test
    fun `live threads include the one calling`() {
        val names = ThreadStacksTool.liveThreads().map { it.name }
        assertTrue(Thread.currentThread().name in names)
    }
}
