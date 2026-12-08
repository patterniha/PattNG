package com.v2ray.ang.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.v2ray.ang.AppConfig
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.root.RootProxyManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.SoftReference
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service for the root (system-wide) run modes. Unlike [CoreVpnService] it
 * does not use Android VpnService — traffic is routed by iptables instead
 * (see [RootProxyManager]).
 *
 * The foreground notification is posted on the main thread first, then the in-process core
 * and root routing rules are started sequentially off the main thread. On teardown the rules
 * are removed before the core stops.
 */
class CoreRootService : Service(), ServiceControl {

    private val lifecycle = RootServiceLifecycle(
        ensureForeground = { NotificationManager.ensureForeground() },
        // A reload has Xray stopped for a moment; a start on top of it would run beside the reload and
        // take the root rules and the tunnel down to install them again, with the traffic unrouted meanwhile.
        isCoreRunning = { CoreServiceManager.isServiceRunning() },
        startCoreLoop = { CoreServiceManager.startCoreLoop(null) },
        startRootProxy = { RootProxyManager.start(this) },
        stopRootProxy = { RootProxyManager.stop(this) },
        stopCoreLoop = { CoreServiceManager.stopCoreLoop() },
        stopSelf = { stopSelf() },
    )

    override fun onCreate() {
        super.onCreate()
        LogUtil.i(AppConfig.TAG, "StartCore-Root: Service created")
        CoreServiceManager.serviceControl = SoftReference(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return lifecycle.onStartCommand()
    }

    override fun onDestroy() {
        super.onDestroy()
        lifecycle.onDestroy()
    }

    override fun getService(): Service = this

    override fun startService() {
        // do nothing
    }

    override fun stopService() {
        lifecycle.requestStop()
    }

    override fun vpnProtect(socket: Int): Boolean = true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun attachBaseContext(newBase: Context?) {
        val context = newBase?.let(AppLocaleManager::localizedContext)
        super.attachBaseContext(context)
    }
}

/**
 * Coordinates [CoreRootService] start/stop transitions and keeps core startup and root
 * routing setup off the main thread while preserving foreground-first and teardown invariants.
 */
internal class RootServiceLifecycle(
    private val ioDispatcher: CoroutineDispatcher = SETUP_LANE,
    private val teardownTimeoutMs: Long = SETUP_TEARDOWN_TIMEOUT_MS,
    private val ensureForeground: () -> Unit,
    private val isCoreRunning: () -> Boolean,
    private val startCoreLoop: () -> Boolean,
    private val startRootProxy: () -> Boolean,
    private val stopRootProxy: () -> Unit,
    private val stopCoreLoop: () -> Unit,
    private val stopSelf: () -> Unit,
    private val logInfo: (String) -> Unit = { LogUtil.i(AppConfig.TAG, it) },
    private val logWarn: (String) -> Unit = { LogUtil.w(AppConfig.TAG, it) },
    private val logError: (String, Throwable?) -> Unit = { message, error ->
        if (error != null) LogUtil.e(AppConfig.TAG, message, error) else LogUtil.e(AppConfig.TAG, message)
    },
) {
    private val stateLock = Any()
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + ioDispatcher)
    private val hasTornDown = AtomicBoolean(false)

    @Volatile
    private var isStopping = false
    private var setupJob: Job? = null

    fun onStartCommand(): Int {
        ensureForeground()
        logInfo("StartCore-Root: command received")

        synchronized(stateLock) {
            if (isStopping) {
                logWarn("StartCore-Root: start ignored while service is stopping")
                return Service.START_NOT_STICKY
            }

            if (setupJob?.isActive == true) {
                logInfo("StartCore-Root: start already in progress")
                return Service.START_STICKY
            }

            // PattNG: whether the core runs already is asked in runSetup, once the setup's turn on the lane has come.
            setupJob = serviceScope.launch {
                runSetup()
            }
        }

        return Service.START_STICKY
    }

    fun requestStop() {
        synchronized(stateLock) {
            isStopping = true
            setupJob?.cancel()
        }
        stopSelf()
    }

    fun onDestroy() {
        synchronized(stateLock) {
            isStopping = true
        }
        // Wait for any in-flight async setup to finish before tearing down. The rules are
        // installed off the main thread and can take seconds (the setup script waits for the
        // tun to appear); if a stop arrives during that window, teardown would run first and
        // the setup would then re-install the rules + tun pointing at a now-dead core,
        // blackholing all traffic until the next start/stop cycle clears it. Bound the wait
        // to avoid an ANR if su or setup hangs during traffic-leak-safe teardown.
        val setupEnded = runBlocking {
            withTimeoutOrNull(teardownTimeoutMs) {
                serviceJob.cancelAndJoin()
            }
        } != null
        if (setupEnded) {
            tearDownOnce()
        } else {
            // PattNG: a teardown now would run beside the setup step. A core that comes up after it stays running,
            // and the next start takes it for one that runs and installs no rules, so traffic bypasses the proxy;
            // rules that go in after it send traffic to a core that is gone. The teardown follows the step instead.
            logWarn("StartCore-Root: setup still running after $teardownTimeoutMs ms, tearing down once it ends")
            CoroutineScope(ioDispatcher).launch {
                serviceJob.join()
                tearDownAfterLateSetup()
            }
        }
    }

    private fun tearDownOnce() {
        if (hasTornDown.compareAndSet(false, true)) {
            // Remove routing rules BEFORE stopping the core so traffic is never redirected
            // to a dead listener. Synchronous on purpose — leaving rules behind breaks the net.
            stopRootProxy()
            stopCoreLoop()
        }
    }

    /**
     * PattNG: the teardown of a setup that outlived the wait of [onDestroy], on the lane once the setup is over. It
     * holds the lane until the core is gone: the core stops in the background, and the setup of the next instance,
     * next on the lane, would find it still running and set up nothing.
     */
    private fun tearDownAfterLateSetup() {
        logInfo("StartCore-Root: setup ended after the service was destroyed, tearing down")
        tearDownOnce()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CORE_STOP_WAIT_MS)
        while (isCoreRunning() && System.nanoTime() < deadline) {
            Thread.sleep(CORE_STOP_POLL_MS)
        }
    }

    private fun CoroutineScope.runSetup() {
        try {
            if (!isActive || isStopping) {
                return
            }

            // PattNG: asked here rather than in onStartCommand. Until the lane runs this setup, the instance before may
            // still have a late teardown due, and its core, about to stop, would pass for one that runs.
            if (isCoreRunning()) {
                logInfo("StartCore-Root: Core is already running")
                return
            }

            if (!startCoreLoop()) {
                logError("StartCore-Root: setup failed to start core loop", null)
                stopOnSetupFailure()
                return
            }

            if (!isActive || isStopping) {
                logInfo("StartCore-Root: setup cancelled before installing root routing")
                return
            }

            if (!startRootProxy()) {
                logError("StartCore-Root: setup failed to install root routing", null)
                stopOnSetupFailure()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError("StartCore-Root: setup failed unexpectedly during core startup", e)
            stopOnSetupFailure()
        }
    }

    private fun stopOnSetupFailure() {
        synchronized(stateLock) {
            if (isStopping) {
                return
            }
            isStopping = true
        }
        stopSelf()
    }

    companion object {
        internal const val SETUP_TEARDOWN_TIMEOUT_MS = 10_000L

        /**
         * PattNG: one lane for the setups and the late teardowns of every instance, run in the order they come. The
         * next start creates the service again, and its setup must not run before, or beside, the setup and the
         * teardown of the instance before.
         */
        internal val SETUP_LANE: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

        /** PattNG: how long a late teardown waits for the core to stop. */
        private const val CORE_STOP_WAIT_MS = 10_000L
        private const val CORE_STOP_POLL_MS = 50L
    }
}
