package com.v2ray.ang.service

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * A stop while a setup step of the root service runs longer than the wait of onDestroy: the teardown follows the
 * step instead of running beside it, and the setup of the next instance follows the teardown.
 */
class RootServiceLateSetupTest {

    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun lifecycle(
        name: String,
        startCore: () -> Boolean,
        startRules: () -> Boolean = {
            events.add("$name rules installed")
            true
        },
        stopCore: () -> Unit = { events.add("$name core stopped") },
        isCoreRunning: () -> Boolean = { false },
        lane: CoroutineDispatcher = Dispatchers.IO,
    ) = RootServiceLifecycle(
        ioDispatcher = lane,
        teardownTimeoutMs = 100L,
        ensureForeground = {},
        isCoreRunning = isCoreRunning,
        startCoreLoop = startCore,
        startRootProxy = startRules,
        stopRootProxy = { events.add("$name rules removed") },
        stopCoreLoop = stopCore,
        stopSelf = {},
        logInfo = {},
        logWarn = {},
        logError = { _, _ -> },
    )

    @Test
    fun aCoreThatComesUpAfterTheWaitGetsNoRulesAndIsStopped() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val tornDown = CountDownLatch(1)
        val service = lifecycle(
            "first",
            startCore = {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                events.add("first core started")
                true
            },
            stopCore = {
                events.add("first core stopped")
                tornDown.countDown()
            },
        )

        service.onStartCommand()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        service.requestStop()
        service.onDestroy()
        assertEquals(emptyList<String>(), events)

        release.countDown()
        assertTrue(tornDown.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("first core started", "first rules removed", "first core stopped"), events)
    }

    @Test
    fun rulesThatGoInAfterTheWaitAreRemovedOnceIn() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val tornDown = CountDownLatch(1)
        val service = lifecycle(
            "first",
            startCore = {
                events.add("first core started")
                true
            },
            startRules = {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                events.add("first rules installed")
                true
            },
            stopCore = {
                events.add("first core stopped")
                tornDown.countDown()
            },
        )

        service.onStartCommand()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        service.requestStop()
        service.onDestroy()
        assertEquals(listOf("first core started"), events)

        release.countDown()
        assertTrue(tornDown.await(5, TimeUnit.SECONDS))
        assertEquals(
            listOf("first core started", "first rules installed", "first rules removed", "first core stopped"),
            events,
        )
    }

    @Test
    fun theNextInstanceSetsUpOnceTheLateTeardownHasStoppedTheCore() {
        // The lane of the service, which its instances share.
        val lane = RootServiceLifecycle.SETUP_LANE
        val coreRunning = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val nextSetUp = CountDownLatch(1)

        // As in CoreServiceManager.stopCoreLoop, the core stops in the background and runs for a while yet.
        fun stopCoreInTheBackground(name: String) {
            events.add("$name core stopping")
            thread {
                Thread.sleep(300)
                coreRunning.set(false)
            }
        }

        val first = lifecycle(
            "first",
            startCore = {
                coreRunning.set(true)
                events.add("first core started")
                true
            },
            startRules = {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                events.add("first rules installed")
                true
            },
            stopCore = { stopCoreInTheBackground("first") },
            isCoreRunning = coreRunning::get,
            lane = lane,
        )
        val next = lifecycle(
            "next",
            startCore = {
                coreRunning.set(true)
                events.add("next core started")
                true
            },
            startRules = {
                events.add("next rules installed")
                nextSetUp.countDown()
                true
            },
            stopCore = { stopCoreInTheBackground("next") },
            isCoreRunning = coreRunning::get,
            lane = lane,
        )

        first.onStartCommand()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        first.requestStop()
        first.onDestroy()
        // The next start comes while the rules of the first are still going in, over a core that runs.
        next.onStartCommand()
        release.countDown()

        assertTrue(nextSetUp.await(5, TimeUnit.SECONDS))
        assertEquals(
            listOf(
                "first core started",
                "first rules installed",
                "first rules removed",
                "first core stopping",
                "next core started",
                "next rules installed",
            ),
            events,
        )
    }
}
