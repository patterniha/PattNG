package com.v2ray.ang.service

import android.content.Context
import com.v2ray.ang.core.AetherDelayTester
import com.v2ray.ang.core.CoreConfigContextBuilder
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.dto.RealPingEvent
import com.v2ray.ang.dto.entities.ProfileEntry
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal object RealPingExecutionLimiter {
    private val customConfigMutex = Mutex()

    suspend fun <T> run(configType: EConfigType, block: () -> T): T {
        // Custom profiles bypass speed-test trimming and start complete Xray configs.
        // Parallel teardown can abort the native probe process, so serialize their
        // JNI measurements globally across batches.
        return if (configType == EConfigType.CUSTOM) {
            customConfigMutex.withLock { block() }
        } else {
            block()
        }
    }
}

/**
 * Worker that runs a batch of real-ping tests independently.
 * Each batch owns its own CoroutineScope/dispatcher and can be cancelled separately.
 */
class RealPingWorkerService(
    private val context: Context,
    private val guids: List<String>,
    private val onlyTcp: Boolean = false,
    private val onEvent: (RealPingEvent) -> Unit = {}
) {
    private val job = SupervisorJob()
    private val concurrency = SettingsManager.getRealPingConcurrency()
    private val dispatcher = Executors.newFixedThreadPool(if (onlyTcp) concurrency * 2 else concurrency).asCoroutineDispatcher()
    private val scope = CoroutineScope(job + dispatcher + CoroutineName("RealPingBatchWorker"))

    // Names the measurements of this batch in the native core, so that cancel() ends them and no other batch's
    private val batch = UUID.randomUUID().toString()

    private val runningCount = AtomicInteger(0)
    private val totalCount = AtomicInteger(0)

    fun start() {
        val jobs = guids.map { guid ->
            totalCount.incrementAndGet()
            scope.launch {
                runningCount.incrementAndGet()
                try {
                    val result = if (onlyTcp) startTcping(guid) else startRealPing(guid)
                    if (scope.isActive) {
                        onEvent(RealPingEvent.Result(guid, result))
                    }
                } catch (_: Throwable) {
                    // ignore
                } finally {
                    val count = totalCount.decrementAndGet()
                    val left = runningCount.decrementAndGet()
                    if (scope.isActive) {
                        onEvent(RealPingEvent.Progress("$left / $count"))
                    }
                }
            }
        }

        scope.launch {
            try {
                joinAll(*jobs.toTypedArray())
                if (isActive) {
                    onEvent(RealPingEvent.Finish("0"))
                }
            } catch (_: CancellationException) {
                // If cancelled, don't send finish event to avoid confusion
            } finally {
                close()
            }
        }
    }

    fun cancel() {
        job.cancel()
        // A measurement blocks its thread in the native core, where a cancelled coroutine does not reach it. The
        // native call runs on a thread of its own: cancel() is often called on the main thread of a service.
        thread(name = "RealPingCancel") { CoreNativeManager.cancelOutboundDelays(batch) }
    }

    private fun close() {
        try {
            dispatcher.close()
        } catch (_: Throwable) {
            // ignore
        }
    }

    private suspend fun startRealPing(guid: String): Long =
        ProfileDelayTester.measure(context, guid, batch)

    private fun startTcping(guid: String): Long {
        val retFailure = -1L

        val config = MmkvManager.decodeServerConfig(guid) ?: return retFailure
        if (config.configType == EConfigType.AETHER) {
            return AetherDelayTester.reachability(config)
        }
        if (!config.configType.isComplexType()
            && config.configType != EConfigType.HYSTERIA2
            && config.configType != EConfigType.WIREGUARD
            && config.alpn?.split(',')?.all { it.trim().startsWith("h3") } != true
            && config.server.isNotNullEmpty()
            && config.serverPort?.toIntOrNull() != null
        ) {
            val url = config.server.orEmpty()
            val port = config.serverPort.orEmpty().toInt()
            val tcpTime = SpeedtestManager.socketConnectTime(url, port, 1000)

            return tcpTime
        }

        return retFailure
    }
}


/**
 * Runs the same isolated profile test used by the manual real-ping screen.
 * The daemon uses it to validate a replacement before changing the live selection.
 */
internal object ProfileDelayTester {
    suspend fun measure(context: Context, guid: String, batch: String): Long {
        val retFailure = -1L
        return try {
            val config = MmkvManager.decodeServerConfig(guid) ?: return retFailure
            val testUrls = listOf(
                SettingsManager.getDelayTestUrl(),
                SettingsManager.getDelayTestUrl(true),
            ).filter { it.isNotBlank() }.distinct()
            if (testUrls.isEmpty()) return retFailure

            // Standalone Aether profiles use their own tester; chained Aether profiles are measured
            // as the complete chain below.
            if (config.configType == EConfigType.AETHER &&
                !CoreConfigContextBuilder.isChained(ProfileEntry(guid, config))
            ) {
                for (url in testUrls) {
                    val delay = AetherDelayTester.measure(context, guid, config, url)
                    if (delay >= 0L) return delay
                }
                return retFailure
            }

            val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
            if (!configResult.status) return retFailure

            val aether = configResult.aetherCore
            if (aether != null) {
                for (url in testUrls) {
                    val delay = AetherDelayTester.measureVia(context, guid, aether, configResult.content) { _, _ ->
                        RealPingExecutionLimiter.run(config.configType) {
                            CoreNativeManager.measureOutboundDelay(configResult.content, url, batch)
                        }
                    }
                    if (delay >= 0L) return delay
                }
                return retFailure
            }

            if (!config.configType.isComplexType()
                && config.configType != EConfigType.HYSTERIA2
                && config.configType != EConfigType.WIREGUARD
                && config.alpn?.startsWith("h3") != true
                && config.server.isNotNullEmpty()
                && config.serverPort?.toIntOrNull() != null
            ) {
                val tcpTime = SpeedtestManager.socketConnectTime(
                    config.server.orEmpty(),
                    config.serverPort.orEmpty().toInt(),
                    1000,
                )
                if (tcpTime <= -1L) return retFailure
            }

            for (url in testUrls) {
                val delay = RealPingExecutionLimiter.run(config.configType) {
                    CoreNativeManager.measureOutboundDelay(configResult.content, url, batch)
                }
                if (delay >= 0L) return delay
            }
            retFailure
        } catch (e: CancellationException) {
            // Native measurements do not stop merely because their calling coroutine was cancelled.
            CoreNativeManager.cancelOutboundDelays(batch)
            throw e
        }
    }
}
