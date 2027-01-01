package com.v2ray.ang.core

import android.content.Context
import androidx.annotation.StringRes
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.IDN
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * PattNG: owns the embedded Arman (Mozilla IP Protection) core process, `libarman.so` in the
 * native library directory, run as a child process the way [AetherCoreManager] runs the Aether
 * core. The core is started with `-app -embedded -data-dir <filesDir/arman>` and an open stdin
 * pipe; closing stdin stops it. It announces `ARMAN_EMBEDDED_READY {...}` on stdout once its
 * dashboard and SOCKS listeners are up.
 *
 * Before each start the Arman `config.json` in the data directory is patched in place, keeping
 * the user's accounts and other settings: random free loopback ports for the SOCKS proxy and
 * the dashboard, a fresh random SOCKS username/password, and every path that could carry the
 * chained traffic around Mozilla switched off (routing, WARP for other ports, upstream proxy,
 * API relay, system proxy, TUN, idle sleep). WARP as the core's own way to Mozilla stays on,
 * as in the standalone Arman app: without it the Mozilla sign-in page cannot load on a network
 * that blocks Mozilla's servers, while chained traffic still leaves through Mozilla alone.
 * The dashboard API is called over loopback with the local
 * token from `local-api.token` in the data directory, sent as `X-Local-Token`.
 *
 * Chain mode is fail-closed: [connect] validates the selected profile's server port against
 * Mozilla's limits, turns the tunnel on through the dashboard, waits for a real connection,
 * and probes the selected server through the authenticated SOCKS listener before it reports
 * success. A process exit that was not asked for is reported through the callback set with
 * [setOnProcessExit], so the service can stop as a whole instead of continuing direct.
 *
 * Ownership is explicit and unique. The UI process may borrow the core only transiently for
 * Mozilla sign-in or a settings connection test and must [release] it when that flow ends;
 * it never owns the VPN session. The `:daemon` process owns the core for the whole chain
 * VPN/proxy/root session. The data-directory file lock still refuses a second core in
 * another Android process with a clear error instead of sharing accounts or config.
 */
object ArmanCoreManager {

    /** Who owns this Android process's Arman core; see the ownership note above. */
    enum class Owner { UI_SIGN_IN, UI_SETTINGS_TEST, DAEMON, TEST }

    /**
     * How Firefox VPN is used: off; FIREFOX, Mozilla only with Mozilla's exit
     * IP; or CHAIN, the selected profile chained through Mozilla so the exit
     * IP is the profile's. Persisted in MMKV; the old chain boolean migrates
     * to CHAIN.
     */
    enum class Mode { OFF, FIREFOX, CHAIN }

    /** One Mozilla location as the dashboard lists it, with its measured delay. */
    data class Location(
        val code: String,
        val name: String,
        val city: String,
        val recommended: Boolean,
        val pingMs: Long?,
        val pingError: String?,
    )

    /** A location list, and whether its delays were measured through WARP. */
    data class LocationResult(
        val locations: List<Location>,
        val throughWarp: Boolean,
    )

    /** A user-facing Arman error as a string resource, resolved where a [Context] is available. */
    data class LocalizedError(
        @StringRes val messageRes: Int,
        val args: List<Any> = emptyList(),
    ) {
        fun resolve(context: Context): String =
            if (args.isEmpty()) context.getString(messageRes)
            else context.getString(messageRes, *args.toTypedArray())
    }

    /** Carries a [LocalizedError] out of helpers that have no [Context] of their own. */
    class ArmanException(
        val localized: LocalizedError,
        cause: Throwable? = null,
    ) : IllegalStateException("Arman error ${localized.messageRes}", cause)

    private fun armanError(@StringRes messageRes: Int, vararg args: Any): Nothing =
        throw ArmanException(LocalizedError(messageRes, args.toList()))

    /** Where the running Arman core can be reached; the credentials are fresh for every process. */
    data class Endpoint(
        val socksHost: String,
        val socksPort: Int,
        val socksUsername: String,
        val socksPassword: String,
        val dashboardUrl: String,
        val localToken: String,
    )

    /** The Arman core as the UI shows it: process up, Mozilla tunnel up, exit country, last error. */
    data class ArmanState(
        val running: Boolean = false,
        val connected: Boolean = false,
        val exitCountry: String? = null,
        val error: String? = null,
    )

    private const val BINARY_NAME = "libarman.so"
    private const val DATA_DIR_NAME = "arman"
    private const val CONFIG_FILE_NAME = "config.json"
    private const val LOCK_FILE_NAME = "embedded.lock"
    private const val LOCAL_TOKEN_FILE_NAME = "local-api.token"
    private const val LOCAL_TOKEN_HEADER = "X-Local-Token"
    private const val READY_PREFIX = "ARMAN_EMBEDDED_READY "

    private const val READY_TIMEOUT_MS = 30_000L
    private const val TOKEN_TIMEOUT_MS = 5_000L
    private const val CONNECT_TIMEOUT_MS = 150_000L // includes the fresh fastest-location measurement
    private const val STATUS_POLL_MS = 500L
    private const val PROBE_TIMEOUT_MS = 25_000
    private const val STOP_WAIT_MS = 5_000L
    private const val DESTROY_WAIT_MS = 3_000L

    /** Mozilla carries TCP only to these ports (Arman `session.go: upstreamPorts`). */
    private val mozillaTcpPorts = setOf(80, 443, 8080, 8443)

    /** Mozilla carries UDP only to these ports and the high range below. */
    private val mozillaUdpPorts = setOf(80, 443, 3478, 8080, 8443)
    private val mozillaUdpHighRange = 49152..65534

    private val _state = MutableStateFlow(ArmanState())
    val state: StateFlow<ArmanState> = _state.asStateFlow()

    /** Serializes starts; [stop] does not take it, it only signals the process. */
    private val startMutex = Mutex()

    /** Serializes whole connects, so two callers do not power and probe the core at once. */
    private val connectMutex = Mutex()
    private val lock = Any()
    private var session: Session? = null

    /**
     * Release epoch per owner, guarded by [lock]. [release] advances it, so a start or
     * connect still in flight for that owner notices its owner went away and stops the
     * session it just made instead of leaving an orphan core holding the data directory.
     */
    private val ownerEpochs = mutableMapOf<Owner, Long>()

    /** A process [stop] signalled that may still be dying; a new start waits for it, one data directory. */
    private var stopping: Process? = null
    private var onProcessExit: (() -> Unit)? = null
    private val random = SecureRandom()

    /**
     * The mode the user picked (Firefox only or chain), kept even while
     * the drawer switch is off so turning it back on restores exactly
     * this choice and country. Migrates the old chain boolean; a stored
     * OFF from before the switch existed means no pick yet, so the
     * default pick is the chain.
     */
    fun chosenMode(): Mode {
        val stored = MmkvManager.decodeSettingsString(AppConfig.PREF_FIREFOX_MODE)
        val parsed = stored?.let {
            Mode.entries.firstOrNull { mode -> mode.name.equals(it, ignoreCase = true) }
        }
        return when {
            parsed != null && parsed != Mode.OFF -> parsed
            MmkvManager.decodeSettingsBool(AppConfig.PREF_ARMAN_CHAIN_ENABLED, false) -> Mode.CHAIN
            else -> Mode.CHAIN
        }
    }

    /**
     * Whether the Firefox VPN switch is on. Before the switch existed a
     * stored non-OFF mode (or the old chain boolean) meant on.
     */
    fun isEnabled(): Boolean {
        MmkvManager.decodeSettingsString(AppConfig.PREF_FIREFOX_ENABLED)?.let {
            return it.equals("true", ignoreCase = true)
        }
        val stored = MmkvManager.decodeSettingsString(AppConfig.PREF_FIREFOX_MODE)
        if (stored != null) return !stored.equals(Mode.OFF.name, ignoreCase = true)
        return MmkvManager.decodeSettingsBool(AppConfig.PREF_ARMAN_CHAIN_ENABLED, false)
    }

    /** Flips the switch without touching the picked mode or country. */
    fun setEnabled(enabled: Boolean) {
        MmkvManager.encodeSettings(AppConfig.PREF_FIREFOX_ENABLED, enabled.toString())
        MmkvManager.encodeSettings(
            AppConfig.PREF_ARMAN_CHAIN_ENABLED,
            enabled && chosenMode() == Mode.CHAIN
        )
    }

    /** The effective Firefox VPN [Mode]: the pick while on, OFF while off. */
    fun mode(): Mode = if (isEnabled()) chosenMode() else Mode.OFF

    fun setMode(mode: Mode) {
        if (mode == Mode.OFF) {
            setEnabled(false)
            return
        }
        MmkvManager.encodeSettings(AppConfig.PREF_FIREFOX_MODE, mode.name.lowercase())
        setEnabled(true)
    }

    /** Whether the selected profile is chained through Mozilla. */
    fun isChainEnabled(): Boolean = mode() == Mode.CHAIN

    /** Whether Firefox VPN is used at all (Mozilla only or chain). */
    fun isFirefoxEnabled(): Boolean = mode() != Mode.OFF

    fun setChainEnabled(enabled: Boolean) = setMode(if (enabled) Mode.CHAIN else Mode.OFF)

    /**
     * The chosen Mozilla location: a country code, "fastest" (the lowest
     * measured delay at each connect, the default so the exit is near), or
     * "" for Mozilla's recommended location.
     */
    fun country(): String =
        MmkvManager.decodeSettingsString(AppConfig.PREF_FIREFOX_COUNTRY) ?: "fastest"

    fun setCountry(country: String) {
        MmkvManager.encodeSettings(AppConfig.PREF_FIREFOX_COUNTRY, country)
    }

    /**
     * Registers the callback for a process exit nobody asked for. In chain mode the service
     * stops as a whole on it; continuing without Arman would send the profile direct.
     */
    internal fun setOnProcessExit(callback: (() -> Unit)?) {
        synchronized(lock) { onProcessExit = callback }
    }

    /** The endpoint of the running process, null when none is up, ready and tokened. */
    internal fun currentEndpoint(): Endpoint? = synchronized(lock) {
        session?.takeIf { it.ready && it.localToken.isNotBlank() && isAlive(it.process) }
            ?.endpoint()
    }

    private fun ownerEpoch(owner: Owner): Long = synchronized(lock) { ownerEpochs[owner] ?: 0L }

    /**
     * Starts the Arman process and its dashboard if they are not up yet, without turning the
     * Mozilla tunnel on; the Mozilla sign-in flow needs the dashboard first. [owner] is the
     * only owner this process's core may have until it is released.
     */
    suspend fun ensureRunning(context: Context, owner: Owner): Result<Endpoint> =
        ensureRunning(context, owner, ownerEpoch(owner))

    private suspend fun ensureRunning(context: Context, owner: Owner, epoch: Long): Result<Endpoint> {
        return try {
            val endpoint = withContext(Dispatchers.IO) {
                startMutex.withLock {
                    ensureRunningLocked(context.applicationContext, owner, epoch)
                }
            }
            if (ownerEpoch(owner) != epoch) {
                // Released while starting (the sign-in page closed, say): the
                // session just made is this start's, so stop exactly it.
                stop(owner, epoch)
                throw CancellationException("Arman owner released while starting")
            }
            Result.success(endpoint)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(context, e)
        }
    }

    /**
     * [ensureRunning], then turns the Mozilla tunnel on through the dashboard, waits until it
     * is really connected, and probes the selected profile's server through the authenticated
     * SOCKS listener. Only a passed probe is success; the selected profile is validated first,
     * so an incompatible port fails before anything starts.
     */
    suspend fun connect(context: Context, owner: Owner): Result<Endpoint> = connectMutex.withLock {
        val epoch = ownerEpoch(owner)
        try {
            val mode = mode()
            val profile = if (mode == Mode.CHAIN) {
                selectedProfile().also { chainProfileError(it)?.let { error -> throw ArmanException(error) } }
            } else {
                null
            }
            val endpoint = ensureRunning(context, owner, epoch).getOrThrow()
            withContext(Dispatchers.IO) {
                api(endpoint, "POST", "/api/power", """{"on":true}""")
                awaitConnected(endpoint)
                if (profile != null) {
                    probeSocksConnect(endpoint, profile)
                } else {
                    // Firefox only: a plain CONNECT through Mozilla proves
                    // the exit works without any profile server.
                    socksConnect(endpoint, "www.google.com", 443, udp = false)
                }
                refreshState(endpoint)
            }
            if (ownerEpoch(owner) != epoch) {
                stop(owner, epoch)
                throw CancellationException("Arman owner released while connecting")
            }
            Result.success(endpoint)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(context, e)
        }
    }

    /**
     * Connects Mozilla for a batch delay test (RealPing/tcping through the
     * chain): no selected profile is validated or probed, each tested
     * profile is measured through the SOCKS listener itself, and the core
     * always runs strict, so a tested server is reached through Mozilla
     * alone even in Firefox-only mode. The caller owns [Owner.TEST] and
     * releases it after the batch.
     */
    suspend fun connectForPing(context: Context): Result<Endpoint> = connectMutex.withLock {
        val epoch = ownerEpoch(Owner.TEST)
        try {
            val endpoint = ensureRunning(context, Owner.TEST, epoch).getOrThrow()
            withContext(Dispatchers.IO) {
                api(endpoint, "POST", "/api/power", """{"on":true}""")
                awaitConnected(endpoint)
                refreshState(endpoint)
            }
            if (ownerEpoch(Owner.TEST) != epoch) {
                stop(Owner.TEST, epoch)
                throw CancellationException("Arman owner released while connecting")
            }
            Result.success(endpoint)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(context, e)
        }
    }

    /**
     * The Mozilla locations with their last measured delays, from the
     * core's dashboard. The core is borrowed as [Owner.UI_SETTINGS_TEST]
     * and released again, so an active VPN session (which owns it in the
     * daemon process) makes this fail with a clear error instead of
     * disturbing the session.
     */
    suspend fun fetchLocations(context: Context): Result<LocationResult> {
        return try {
            val endpoint = ensureRunning(context, Owner.UI_SETTINGS_TEST).getOrThrow()
            try {
                val json = withContext(Dispatchers.IO) { api(endpoint, "GET", "/api/locations", null) }
                Result.success(parseLocations(json))
            } finally {
                release(Owner.UI_SETTINGS_TEST)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(context, e)
        }
    }

    /**
     * Measures every Mozilla location's delay through the real path to
     * Mozilla's edge (the core's own location test: a CONNECT through
     * each location's proxy; through WARP first on a network that needs
     * it, which the result reports). Never direct user traffic, and the
     * borrowed core is released afterwards.
     */
    suspend fun pingLocations(context: Context): Result<LocationResult> {
        return try {
            val endpoint = ensureRunning(context, Owner.UI_SETTINGS_TEST).getOrThrow()
            try {
                val json = withContext(Dispatchers.IO) {
                    api(endpoint, "POST", "/api/locations/ping", """{"fresh":true}""", readTimeoutMs = 240_000)
                }
                Result.success(parseLocations(json))
            } finally {
                release(Owner.UI_SETTINGS_TEST)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(context, e)
        }
    }

    private fun parseLocations(json: JsonObject): LocationResult {
        val array = json.getAsJsonArray("locations")
        val locations = mutableListOf<Location>()
        if (array != null) {
            for (element in array) {
                val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val ping = obj.get("ping_ms")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                    ?.asLong?.takeIf { it >= 0 }
                locations += Location(
                    code = obj.string("code"),
                    // Mozilla's locations are countries; the list's name
                    // and city repeat each other ("Germany, Frankfurt"
                    // with city Frankfurt, or the country twice), so
                    // only the clean country name is kept for display.
                    name = cleanCountryName(obj.string("name"), obj.string("city"), obj.string("code")),
                    city = obj.string("city"),
                    recommended = obj.get("recommended")?.takeIf { it.isJsonPrimitive }?.asBoolean == true,
                    pingMs = ping,
                    pingError = obj.string("ping_error").takeIf { it.isNotBlank() },
                )
            }
        }
        // Fastest first; unmeasured and failed locations keep their order
        // after the measured ones.
        val sorted = locations.sortedWith(compareBy<Location> { it.pingMs ?: Long.MAX_VALUE })
        val throughWarp = json.get("pinged_through_warp")
            ?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        return LocationResult(sorted, throughWarp)
    }

    /**
     * A Mozilla location's display name: the country alone. The server
     * list gives name and city that repeat ("Germany, Frankfurt" with
     * city Frankfurt, "Germany" with city Germany); the city part and
     * any repeated part are dropped, and a blank name falls back to
     * the country code.
     */
    internal fun cleanCountryName(name: String, city: String, code: String): String {
        val parts = name.split(",").map { it.trim() }.filter { it.isNotBlank() }
        val kept = parts.filter { part ->
            !part.equals(city.trim(), ignoreCase = true)
        }.distinctBy { it.lowercase() }
        val cleaned = when {
            kept.isNotEmpty() -> kept.last()
            parts.isNotEmpty() -> parts.first()
            else -> ""
        }
        return cleaned.ifBlank { code.trim() }
    }

    /**
     * The tail of the embedded core's own log file
     * (`filesDir/arman/logs/arman-vpn-YYYY-MM-DD.log`), for the log
     * export: without it an operator-specific failure cannot be told
     * apart from a chain failure, since logcat only carries Xray's
     * side. The core log is non-verbose (no CONNECT destinations) and
     * redacts accounts itself; the local token and any token-shaped
     * value are masked again here, so no secret leaves in an export.
     */
    internal fun coreLogTail(context: Context, maxLines: Int = 600): String {
        return try {
            val dataDir = File(context.filesDir, DATA_DIR_NAME)
            val logsDir = File(dataDir, "logs")
            val files = logsDir.listFiles { file ->
                file.isFile && file.name.startsWith("arman-vpn-") && file.name.endsWith(".log")
            }?.sortedBy { it.name } ?: return ""
            val latest = files.lastOrNull() ?: return ""
            var text = latest.readLines().takeLast(maxLines).joinToString("\n")
            val token = try {
                File(dataDir, LOCAL_TOKEN_FILE_NAME).readText().trim()
            } catch (_: Exception) {
                ""
            }
            if (token.isNotEmpty()) text = text.replace(token, "***")
            text = text.replace(
                Regex("(?i)(token|password|secret|session[_-]?token|authorization)([\"'\\s:=]+)[^\\s\"',}]+"),
                "$1$2***",
            )
            text = text.replace(Regex("\\b[0-9a-fA-F]{48,}\\b"), "***")
            text
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Releases [owner]'s core: the UI flow that borrowed it ended, or the daemon session
     * stopped. A start or connect still in flight for [owner] is invalidated by the epoch
     * advance and stops its own session; another owner's core is never touched.
     */
    fun release(owner: Owner) = stop(owner)

    /**
     * Stops [owner]'s Arman process: stdin closes first, which is the embedded core's stop
     * signal, then the process is destroyed if it stays. Returns at once; a following start
     * waits for the process to be gone, as both would share the data directory. With
     * [onlyEpoch], only the session that start made is stopped.
     */
    fun stop(owner: Owner, onlyEpoch: Long? = null) {
        var callback: (() -> Unit)? = null
        val current = synchronized(lock) {
            if (onlyEpoch == null) {
                ownerEpochs[owner] = (ownerEpochs[owner] ?: 0L) + 1L
            }
            val found = session?.takeIf {
                it.owner == owner && (onlyEpoch == null || it.epoch == onlyEpoch)
            }
            if (found != null) {
                session = null
                found.intentionalStop = true
                stopping = found.process
                // A callback still registered means a chain session owns this core and
                // it is being stopped under that session: the session must stop as a
                // whole, not dial a dead listener. The session's own stops clear the
                // callback first, so they do not re-enter.
                callback = onProcessExit
            }
            found
        }
        if (current == null) return
        _state.value = ArmanState()
        thread(name = "arman-core-stop", isDaemon = true) { endProcess(current.process) }
        callback?.invoke()
    }

    /**
     * Tells a running core the network changed under it, the way the
     * standalone Android app reports it (Daemon.NetworkChanged): the
     * operator cache, the WARP gateway kept for the old operator and
     * the edge failures are forgotten, so a session that worked on one
     * operator does not keep trying that operator's way on another
     * where it is blocked. A plain proxy restart does none of that.
     * Best effort: a failure here is the reconnect's to report, not a
     * reason to drop the chain.
     */
    internal fun onNetworkChanged() {
        val endpoint = currentEndpoint() ?: return
        thread(name = "arman-core-network", isDaemon = true) {
            try {
                api(endpoint, "POST", "/api/network", """{"connected":true}""")
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "ArmanCore: telling the core about the network change failed", e)
            }
        }
    }

    private fun <T> fail(context: Context, e: Exception): Result<T> {
        val message = when (e) {
            is ArmanException -> e.localized.resolve(context)
            else -> context.getString(
                R.string.arman_error_unexpected,
                e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName,
            )
        }
        LogUtil.e(AppConfig.TAG, "ArmanCore: $message", e)
        val running = currentEndpoint() != null
        _state.value = _state.value.copy(
            running = running,
            connected = running && _state.value.connected,
            error = message,
        )
        // The resolved message travels with the failure, so callers that show
        // it (settings, the service's start failure) show resource text.
        return Result.failure(IllegalStateException(message, e))
    }

    //region process lifecycle

    private class Session(
        val process: Process,
        val socksPort: Int,
        val dashboardPort: Int,
        val socksUsername: String,
        val socksPassword: String,
        /** The data-directory lock this process holds; see [acquireDataDirLock]. */
        val lockChannel: FileChannel,
        val fileLock: FileLock,
        /** The one owner of this core in this Android process. */
        val owner: Owner,
        /** The owner's epoch when this session was started; see [ownerEpochs]. */
        val epoch: Long,
        /** Application context, for resolving resource errors after the start returned. */
        val context: Context,
        /** Whether this run serves general traffic (Firefox-only) or only the chain. */
        val general: Boolean,
    ) {
        @Volatile
        var ready = false

        @Volatile
        var readySocksPort = 0

        @Volatile
        var readyDashboardPort = 0

        @Volatile
        var localToken = ""

        @Volatile
        var intentionalStop = false

        fun endpoint(): Endpoint = Endpoint(
            socksHost = AppConfig.LOOPBACK,
            socksPort = readySocksPort.takeIf { it > 0 } ?: socksPort,
            socksUsername = socksUsername,
            socksPassword = socksPassword,
            dashboardUrl = "http://${AppConfig.LOOPBACK}:${readyDashboardPort.takeIf { it > 0 } ?: dashboardPort}",
            localToken = localToken,
        )
    }

    private suspend fun ensureRunningLocked(context: Context, owner: Owner, epoch: Long): Endpoint {
        // General traffic only for the daemon's Firefox-only session and a
        // settings test in that mode; sign-in and delay tests stay strict.
        val general = mode() == Mode.FIREFOX && owner != Owner.TEST && owner != Owner.UI_SIGN_IN
        synchronized(lock) { session }?.let { existing ->
            if (existing.owner != owner) {
                armanError(R.string.arman_error_already_running_elsewhere)
            }
            if (isAlive(existing.process) && existing.general != general) {
                // The mode changed under a borrowed core: restart it in the
                // mode this start needs instead of serving the wrong rule.
                stopSession(existing)
            } else if (isAlive(existing.process)) {
                try {
                    awaitReady(existing)
                } catch (e: Exception) {
                    // A core that never became ready would fail every later start the
                    // same way; end it so the next start is a fresh process.
                    stopSession(existing)
                    throw e
                }
                if (existing.localToken.isNotBlank()) return existing.endpoint()
                // Ready but tokenless (its first start was interrupted between the two):
                // every dashboard call would be refused, so it is restarted below.
                stopSession(existing)
            } else {
                synchronized(lock) { if (session === existing) session = null }
            }
        }
        awaitStoppingGone()

        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.isFile || !binary.canExecute()) {
            armanError(R.string.arman_error_core_not_bundled, BINARY_NAME)
        }
        val dataDir = File(context.filesDir, DATA_DIR_NAME).apply { mkdirs() }
        // This manager is a singleton per Android process, and the app has several
        // (the UI, the :daemon services, the :tasks tests) sharing one data
        // directory: a second core on it would rewrite config.json and the token
        // under the first. One owner at a time, refused clearly instead.
        val (lockChannel, fileLock) = acquireDataDirLock(dataDir)
        var sessionCreated = false
        try {
            val prepared = patchConfig(dataDir, general)
            // A token of an earlier process must not be read as this one's.
            File(dataDir, LOCAL_TOKEN_FILE_NAME).delete()

            val builder = ProcessBuilder(
                binary.absolutePath, "-app", "-embedded", "-data-dir", dataDir.absolutePath
            )
                .directory(dataDir)
                .redirectErrorStream(true)
            builder.environment().apply {
                put("HOME", dataDir.absolutePath)
                put("TMPDIR", context.cacheDir.absolutePath)
                // The embedded core reads its timezone from TZ; without it the
                // separate process stays on UTC (usage day boundary and logs).
                put("TZ", java.util.TimeZone.getDefault().id)
            }
            val process = builder.start()
            val next = Session(
                process, prepared.socksPort, prepared.dashboardPort,
                prepared.username, prepared.password, lockChannel, fileLock,
                owner, epoch, context, general,
            )
            synchronized(lock) { session = next }
            sessionCreated = true
            thread(name = "arman-core-output", isDaemon = true) { watch(next) }
            try {
                awaitReady(next)
                next.localToken = awaitLocalToken(dataDir)
                val endpoint = next.endpoint()
                // The dashboard answering is part of ready: the sign-in flow and connect use it next.
                val status = api(endpoint, "GET", "/api/status", null)
                updateStateFromStatus(status)
                LogUtil.i(AppConfig.TAG, "ArmanCore: running, dashboard ${endpoint.dashboardUrl}")
                return endpoint
            } catch (e: Exception) {
                stopSession(next)
                throw e
            }
        } catch (e: Exception) {
            // Once a session exists its watch thread releases the lock when the
            // process is gone; before that, this start still owns it.
            if (!sessionCreated) releaseDataDirLock(lockChannel, fileLock)
            throw e
        }
    }

    /**
     * The exclusive lock on the Arman data directory, held for the core's whole
     * life and released by [watch] once the process is gone. Waits briefly, as a
     * core that was just stopped releases it as its watch thread notices the
     * exit; a core owned by another Android process keeps it, and the start is
     * refused rather than run a second core on the same accounts and config.
     */
    private suspend fun acquireDataDirLock(dataDir: File): Pair<FileChannel, FileLock> {
        val channel = RandomAccessFile(File(dataDir, LOCK_FILE_NAME), "rw").channel
        val deadline = System.currentTimeMillis() + DESTROY_WAIT_MS
        try {
            while (true) {
                val fileLock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (fileLock != null) return channel to fileLock
                if (System.currentTimeMillis() >= deadline) {
                    armanError(R.string.arman_error_already_running_elsewhere)
                }
                delay(100L)
            }
        } catch (e: Exception) {
            try {
                channel.close()
            } catch (_: IOException) {
                // The failure above is the one to report.
            }
            throw e
        }
    }

    private fun releaseDataDirLock(channel: FileChannel, fileLock: FileLock) {
        try {
            if (fileLock.isValid) fileLock.release()
        } catch (_: IOException) {
            // Closing the channel releases it as well.
        }
        try {
            channel.close()
        } catch (_: IOException) {
            // Nothing else can be done with a lock file that will not close.
        }
    }

    private suspend fun awaitReady(target: Session) {
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (target.ready) return
            if (!isAlive(target.process)) {
                armanError(R.string.arman_error_exited_before_ready, exitCodeOf(target.process))
            }
            delay(100L)
        }
        armanError(R.string.arman_error_ready_timeout, READY_TIMEOUT_MS / 1000)
    }

    private suspend fun awaitLocalToken(dataDir: File): String {
        val file = File(dataDir, LOCAL_TOKEN_FILE_NAME)
        val deadline = System.currentTimeMillis() + TOKEN_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val token = try {
                if (file.isFile) file.readText().trim() else ""
            } catch (_: IOException) {
                ""
            }
            if (token.isNotEmpty()) return token
            delay(100L)
        }
        armanError(R.string.arman_error_no_local_token)
    }

    private suspend fun awaitStoppingGone() {
        val process = synchronized(lock) { stopping } ?: return
        val deadline = System.currentTimeMillis() + STOP_WAIT_MS + DESTROY_WAIT_MS
        while (isAlive(process) && System.currentTimeMillis() < deadline) delay(100L)
        if (isAlive(process)) armanError(R.string.arman_error_previous_still_stopping)
        synchronized(lock) { if (stopping === process) stopping = null }
    }

    /** Relays the core's output to the log, takes its ready line, and reports an unasked exit. */
    private fun watch(target: Session) {
        try {
            target.process.inputStream.bufferedReader().forEachLine { line ->
                if (line.startsWith(READY_PREFIX)) {
                    parseReady(target, line.removePrefix(READY_PREFIX).trim())
                } else if (line.isNotBlank()) {
                    LogUtil.i(AppConfig.TAG, "[arman] ${maskSecrets(target, line.trim())}")
                }
            }
        } catch (e: IOException) {
            LogUtil.d(AppConfig.TAG, "ArmanCore: output closed: ${e.message}")
        }
        val exitCode = try {
            target.process.waitFor()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            -1
        }
        var wasCurrent = false
        val callback = synchronized(lock) {
            wasCurrent = session === target
            if (wasCurrent) session = null
            if (stopping === target.process) stopping = null
            if (target.intentionalStop || !wasCurrent) null else onProcessExit
        }
        releaseDataDirLock(target.lockChannel, target.fileLock)
        if (target.intentionalStop) {
            LogUtil.i(AppConfig.TAG, "ArmanCore: stopped (code $exitCode)")
            return
        }
        LogUtil.e(AppConfig.TAG, "ArmanCore: exited on its own with code $exitCode")
        // An exit noticed only after a newer core replaced this one is that core's
        // history, not a reason to stop the session the newer core serves.
        if (!wasCurrent) return
        _state.value = ArmanState(
            error = target.context.getString(R.string.arman_error_core_exited, exitCode)
        )
        callback?.invoke()
    }

    private fun parseReady(target: Session, json: String) {
        try {
            val ready = JsonParser.parseString(json).asJsonObject
            // The announced SOCKS endpoint is the strict listener Xray must use.
            // Without a valid one the core is not ready: falling back to the
            // configured proxy port would chain through the non-strict listener.
            val socksPort = loopbackPort(ready.get("socks")?.asString)
            if (socksPort == null) {
                LogUtil.e(AppConfig.TAG, "ArmanCore: ready line without a loopback SOCKS endpoint")
                return
            }
            target.readySocksPort = socksPort
            target.readyDashboardPort =
                loopbackPort(ready.get("dashboard")?.asString) ?: target.dashboardPort
            target.ready = true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "ArmanCore: unreadable ready line", e)
        }
    }

    /** The port of a `127.0.0.1:PORT` the core announced, null for anything else. */
    private fun loopbackPort(address: String?): Int? {
        val host = address?.substringBeforeLast(':') ?: return null
        val port = address.substringAfterLast(':').toIntOrNull() ?: return null
        return port.takeIf { host == AppConfig.LOOPBACK && it in 1..65535 }
    }

    private fun maskSecrets(target: Session, line: String): String {
        var masked = line
            .replace(target.socksPassword, "***")
            .replace(target.socksUsername, "***")
        if (target.localToken.isNotEmpty()) masked = masked.replace(target.localToken, "***")
        return masked
    }

    private fun stopSession(target: Session) {
        synchronized(lock) {
            if (session === target) session = null
            target.intentionalStop = true
            stopping = target.process
        }
        endProcess(target.process)
    }

    /** Closes stdin, the embedded core's stop signal, and destroys the process if it stays. */
    private fun endProcess(process: Process) {
        try {
            process.outputStream.close()
        } catch (_: IOException) {
            // Already gone; the waits below tell.
        }
        if (awaitGone(process, STOP_WAIT_MS)) return
        process.destroy()
        if (awaitGone(process, DESTROY_WAIT_MS)) return
        process.destroyForcibly()
        awaitGone(process, DESTROY_WAIT_MS)
    }

    private fun awaitGone(process: Process, waitMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + waitMs
        while (isAlive(process) && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return !isAlive(process)
            }
        }
        return !isAlive(process)
    }

    private fun isAlive(process: Process): Boolean = try {
        process.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    private fun exitCodeOf(process: Process): Int = try {
        process.exitValue()
    } catch (_: IllegalThreadStateException) {
        -1
    }

    //endregion

    //region config.json

    private data class PreparedConfig(
        val socksPort: Int,
        val dashboardPort: Int,
        val username: String,
        val password: String,
    )

    /**
     * Patches `config.json` in [dataDir] for one embedded run, keeping the accounts and the
     * user's other settings. Fields the file omits keep Arman's defaults when it loads, and
     * several defaults (warp_other_ports, the relays) would carry chained traffic around
     * Mozilla, so every one of them is written off explicitly here.
     */
    private fun patchConfig(dataDir: File, general: Boolean): PreparedConfig {
        val file = File(dataDir, CONFIG_FILE_NAME)
        val root = if (file.isFile) {
            val text = file.readText()
            if (text.isBlank()) {
                JsonObject()
            } else {
                try {
                    JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject
                        ?: armanError(R.string.arman_error_config_not_object)
                } catch (e: IllegalStateException) {
                    throw e
                } catch (e: Exception) {
                    armanError(R.string.arman_error_config_unreadable, e.message.orEmpty())
                }
            }
        } else {
            JsonObject()
        }

        val socksPort = Utils.findRandomFreePort()
        var dashboardPort = Utils.findRandomFreePort()
        while (dashboardPort == socksPort) dashboardPort = Utils.findRandomFreePort()
        val username = "arman-" + randomToken(8)
        val password = randomToken(24)

        child(root, "proxy").apply {
            addProperty("listen", "${AppConfig.LOOPBACK}:$socksPort")
            addProperty("username", username)
            addProperty("password", password)
            // A duration string in Arman's config; 0 keeps the tunnel awake while chained.
            addProperty("idle_sleep", "0s")
            // The chosen Mozilla location, applied before the tunnel
            // starts; an exact pinned server never overrides it.
            addProperty("country", country())
            addProperty("server", "")
            // Several upstream sessions instead of one: with a single
            // HTTP/2 session every chained connection shares one TCP
            // connection to Mozilla, so one lost packet stalls them all
            // (head-of-line blocking on the filtered, WARP-carried path).
            addProperty("upstream_connections", 4)
            // The standalone app's defaults for reaching Mozilla, written
            // explicitly so a config file left by an older build cannot
            // carry a transport or IP version that one operator blocks.
            addProperty("transport", "h2")
            addProperty("ip_version", "auto")
            addProperty("max_connections", 256)
            // Firefox-only serves general traffic; chain serves only the
            // selected profile's server, strict.
            addProperty("embedded_general", general)
        }
        child(root, "dashboard").apply {
            addProperty("enabled", true)
            addProperty("listen", "${AppConfig.LOOPBACK}:$dashboardPort")
        }
        child(root, "routing").apply {
            addProperty("enabled", false)
            // Only Firefox-only general traffic may leave through WARP on
            // ports Mozilla does not carry, as in the standalone app;
            // chained traffic is refused there instead.
            addProperty("warp_other_ports", general)
            add("warp_services", JsonArray())
            add("warp", JsonArray())
        }
        child(root, "network").apply {
            // WARP carries only the core's own connections to Mozilla when
            // they do not get through directly (the sign-in page included);
            // warp_only/warp_always and routing.warp_other_ports stay off, so
            // chained traffic never leaves through WARP instead of Mozilla.
            addProperty("warp_enabled", true)
            addProperty("warp_only", false)
            addProperty("warp_always", false)
            addProperty("upstream_proxy_enabled", false)
            // The control-plane relays stay on, as in the standalone
            // app: they carry only FxA/Guardian/server-list requests
            // when Mozilla's own endpoints are blocked, never chained
            // traffic. hello_split auto is the standalone default
            // against SNI filtering of the connections to Mozilla.
            addProperty("api_relay_enabled", true)
            addProperty("shared_relay_enabled", true)
            addProperty("hello_split", "auto")
            // The control plane goes to Mozilla's own Guardian endpoint, and
            // Mozilla's servers are reached at the addresses their names
            // resolve to: no configured endpoint or edge address redirects it.
            addProperty("guardian_endpoint", "https://vpn.mozilla.org")
            addProperty("edge", "")
        }
        child(root, "dns").apply {
            // The core's own lookups (Mozilla/FxA/Guardian names) use the
            // default DoH servers, with the system resolver as fallback as
            // in the standalone app: where the DoH servers are blocked the
            // sign-in page must still resolve Mozilla's names.
            add("servers", JsonArray().apply {
                add("https://1.1.1.1/dns-query")
                add("https://8.8.8.8/dns-query")
                add("https://9.9.9.9/dns-query")
            })
            addProperty("fallback_to_system", true)
        }
        child(root, "system_proxy").addProperty("mode", "clear")
        child(root, "tun").addProperty("quic", false)
        // Verbose logs name CONNECT destinations.
        child(root, "logging").addProperty("verbose", false)

        val tmp = File(dataDir, "$CONFIG_FILE_NAME.tmp")
        tmp.writeText(root.toString())
        tmp.setReadable(true, true)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(file)) {
            file.writeText(root.toString())
            tmp.delete()
        }
        file.setReadable(true, true)
        file.setWritable(true, true)
        return PreparedConfig(socksPort, dashboardPort, username, password)
    }

    private fun child(root: JsonObject, name: String): JsonObject {
        val existing = root.get(name)?.takeIf { it.isJsonObject }?.asJsonObject
        if (existing != null) return existing
        return JsonObject().also { root.add(name, it) }
    }

    private fun randomToken(bytes: Int): String {
        val buffer = ByteArray(bytes)
        random.nextBytes(buffer)
        return buffer.joinToString("") { "%02x".format(it) }
    }

    //endregion

    //region dashboard API

    /**
     * One dashboard call over loopback, never through a proxy: the app's own proxy settings
     * must not carry it, and in chain mode the TUN must not either (the app is excluded from
     * it, and NO_PROXY keeps the HTTP stack from asking).
     */
    private fun api(endpoint: Endpoint, method: String, path: String, body: String?, readTimeoutMs: Int = 10_000): JsonObject {
        val connection = URL(endpoint.dashboardUrl + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 5_000
            connection.readTimeout = readTimeoutMs
            connection.setRequestProperty(LOCAL_TOKEN_HEADER, endpoint.localToken)
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                // The body is the core's words and goes to the log and the screen;
                // the chain credentials and the local token never do.
                var safeText = text.take(200).replace("Arman", "Firefox VPN")
                    .replace(endpoint.socksPassword, "***")
                    .replace(endpoint.socksUsername, "***")
                if (endpoint.localToken.isNotEmpty()) {
                    safeText = safeText.replace(endpoint.localToken, "***")
                }
                armanError(R.string.arman_error_dashboard_failed, method, path, code, safeText)
            }
            if (text.isBlank()) return JsonObject()
            return JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Waits for the tunnel to be really connected, not merely switched on: the dashboard
     * reports phase `running` while the proxy still sleeps, so connected is that phase with
     * no `sleeping_since` and no connect attempt still pending. A given-up connect
     * (`connect_failure`) and a missing account fail at once with the core's own words.
     */
    private suspend fun awaitConnected(endpoint: Endpoint) {
        val deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
        var lastMessage = ""
        while (System.currentTimeMillis() < deadline) {
            if (currentEndpoint() == null) armanError(R.string.arman_error_stopped_while_connecting)
            val status = api(endpoint, "GET", "/api/status", null)
            updateStateFromStatus(status)
            if (isConnected(status)) return
            val failure = status.string("connect_failure")
            val phase = status.obj("state")?.string("phase").orEmpty()
            val code = status.obj("state")?.string("code").orEmpty()
            lastMessage = status.obj("proxy")?.string("wake_error")?.takeIf { it.isNotBlank() }
                ?: status.obj("state")?.string("message").orEmpty()
            if (failure.isNotBlank()) {
                armanError(R.string.arman_error_connect_failed, failure, lastMessage)
            }
            if (code == "no_accounts" || code == "no_usable_account") {
                if (lastMessage.isBlank()) armanError(R.string.arman_error_no_account) else armanError(R.string.arman_error_connect_detail, lastMessage)
            }
            if (phase == "off") armanError(R.string.arman_error_proxy_turned_off)
            delay(STATUS_POLL_MS)
        }
        armanError(R.string.arman_error_connect_timeout, CONNECT_TIMEOUT_MS / 1000, lastMessage)
    }

    private fun isConnected(status: JsonObject): Boolean {
        if (status.obj("state")?.string("phase") != "running") return false
        val pending = status.get("connect_pending")?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
        if (pending?.isBoolean == true && pending.asBoolean) return false
        val proxy = status.obj("proxy") ?: return false
        return proxy.string("sleeping_since").isBlank()
    }

    private fun refreshState(endpoint: Endpoint) {
        try {
            updateStateFromStatus(api(endpoint, "GET", "/api/status", null))
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "ArmanCore: reading the status after connecting failed", e)
        }
    }

    private fun updateStateFromStatus(status: JsonObject) {
        val exitCountry = status.obj("exit")?.let {
            cleanCountryName(it.string("country_name"), "", it.string("country_code"))
        }?.takeIf { it.isNotBlank() } ?: status.obj("proxy")?.let {
            cleanCountryName(it.string("country_name"), "", it.string("country_code"))
        }?.takeIf { it.isNotBlank() }
        _state.value = ArmanState(
            running = true,
            connected = isConnected(status),
            exitCountry = exitCountry ?: _state.value.exitCountry,
            error = null,
        )
    }

    private fun JsonObject.obj(name: String): JsonObject? =
        get(name)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.string(name: String): String =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()

    //endregion

    //region profile validation and probe

    private fun selectedProfile(): ProfileItem {
        val guid = MmkvManager.getSelectServer() ?: armanError(R.string.arman_error_no_server_selected)
        return MmkvManager.decodeServerConfig(guid) ?: armanError(R.string.arman_error_decode_selected_failed)
    }

    /** True for the profile types whose server connection is UDP, so Mozilla's UDP ports apply. */
    internal fun isUdpProfile(profile: ProfileItem): Boolean = when (profile.configType) {
        EConfigType.WIREGUARD, EConfigType.HYSTERIA, EConfigType.HYSTERIA2, EConfigType.MASQUE -> true
        else -> profile.network.orEmpty().lowercase() in setOf("kcp", "hysteria", "masque", "quic")
    }

    /**
     * Why [profile] cannot be chained through Arman, null when it can. Mozilla only carries
     * the ports in [mozillaTcpPorts] over TCP and [mozillaUdpPorts] plus the high range over
     * UDP; anything else would be refused by Mozilla, so it is refused here, clearly, and
     * never connected direct. A private or loopback server would be sent direct by Arman
     * itself (its LocalAddress rule), so it is refused too.
     */
    internal fun chainProfileError(profile: ProfileItem): LocalizedError? {
        when (profile.configType) {
            EConfigType.CUSTOM, EConfigType.CUSTOM_OUTBOUND ->
                return LocalizedError(R.string.arman_error_custom_unsupported)
            EConfigType.PROXYCHAIN ->
                return LocalizedError(R.string.arman_error_proxy_chain_unsupported)
            EConfigType.POLICYGROUP ->
                return LocalizedError(R.string.arman_error_policy_group_unsupported)
            EConfigType.AETHER ->
                return LocalizedError(R.string.arman_error_aether_unsupported)
            else -> Unit
        }
        if (!profile.echOutbound.isNullOrBlank()) {
            return LocalizedError(R.string.arman_error_ech_outbound_unsupported)
        }
        // The query form of an ECH config list (name+https://…) makes Xray fetch the
        // ECH config itself, outside the chain; a static base64 list fetches nothing.
        val echConfigList = profile.echConfigList.orEmpty()
        if (listOf("+https://", "+http://", "+udp://", "+tcp://").any { it in echConfigList }) {
            return LocalizedError(R.string.arman_error_ech_query_unsupported)
        }
        if (!profile.browserDialerMode.isNullOrBlank()) {
            return LocalizedError(R.string.arman_error_browser_dialer_unsupported)
        }
        // dialMode tricks (oob/ttl/decoy packets) act on a directly dialed socket;
        // through the chain there is none, and a decoy could leave outside it.
        if (!profile.dialMode.isNullOrBlank()) {
            return LocalizedError(R.string.arman_error_dial_mode_unsupported)
        }
        if (profile.network.orEmpty().lowercase() == "xdrive") {
            return LocalizedError(R.string.arman_error_xdrive_unsupported)
        }
        // Port hopping moves the UDP destination off the validated port, onto
        // ports Mozilla does not carry.
        if (!profile.portHopping.isNullOrBlank() ||
            profile.finalMask.orEmpty().contains("\"udphop\"")
        ) {
            return LocalizedError(R.string.arman_error_port_hopping_unsupported)
        }
        val host = profile.server?.trim().orEmpty()
        if (host.isEmpty()) return LocalizedError(R.string.arman_error_no_server_address)
        if (isMalformedNumericHost(host)) {
            return LocalizedError(R.string.arman_error_invalid_server_address, listOf(host))
        }
        val literal = host.removeSurrounding("[", "]")
        if (literal.contains(':') && !isValidIpv6Literal(literal)) {
            return LocalizedError(R.string.arman_error_invalid_server_address, listOf(host))
        }
        if (isLocalAddress(host)) {
            return LocalizedError(R.string.arman_error_private_server, listOf(host))
        }
        val port = profile.serverPort?.trim()?.toIntOrNull()
            ?: return LocalizedError(R.string.arman_error_no_valid_port)
        if (isUdpProfile(profile)) {
            if (port !in mozillaUdpPorts && port !in mozillaUdpHighRange) {
                return LocalizedError(R.string.arman_error_udp_port_not_carried, listOf(port))
            }
        } else if (port !in mozillaTcpPorts) {
            return LocalizedError(R.string.arman_error_tcp_port_not_carried, listOf(port))
        }
        return null
    }

    /**
     * A host written as a number that is not a plain IPv4 literal: `127.1`,
     * `2130706433`, `0x7f000001`, `999.1.1.1`. Resolvers disagree on these, and
     * some read them as loopback, so the chain refuses them instead of guessing.
     */
    private fun isMalformedNumericHost(host: String): Boolean {
        val literal = host.removeSurrounding("[", "]").trimEnd('.')
        if (literal.contains(':')) return false
        val numeric = literal.all { it.isDigit() || it == '.' } ||
            literal.startsWith("0x", ignoreCase = true)
        return numeric && parseIpv4(literal) == null
    }

    /** The four octets of a plain IPv4 literal, null for anything else. No resolver is asked. */
    private fun parseIpv4(literal: String): IntArray? {
        val parts = literal.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for ((index, part) in parts.withIndex()) {
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
            // A leading zero reads as octal to some resolvers and decimal to others.
            if (part.length > 1 && part.startsWith("0")) return null
            octets[index] = part.toInt().takeIf { it in 0..255 } ?: return null
        }
        return octets
    }

    /**
     * Arman's LocalAddress rule: a private, loopback or link-local literal goes
     * direct there, so the chain refuses it here. Only literals are judged, and
     * without asking a resolver: a domain is resolved at Mozilla's exit, where
     * the strict listener refuses a private answer. Java's isSiteLocalAddress
     * misses CGNAT and IPv6 unique-local, so those ranges are spelled out.
     */
    private fun isLocalAddress(host: String): Boolean {
        val literal = host.removeSurrounding("[", "]").trimEnd('.')
        if (literal.equals("localhost", ignoreCase = true)) return true
        parseIpv4(literal)?.let { (a, b) ->
            return a == 0 || a == 10 || a == 127 ||
                (a == 100 && b in 64..127) || // CGNAT shared address space
                (a == 169 && b == 254) || // link-local
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 192 && b == 0) || // IETF special registry /24
                (a == 198 && b in 18..19) || // benchmarking
                a >= 224 // multicast and reserved, incl. the broadcast address
        }
        if (!isIpv6Literal(literal)) return false
        val address = try {
            InetAddress.getByName(literal.substringBefore('%'))
        } catch (_: Exception) {
            return false
        }
        val bytes = address.address
        if (bytes.size == 4) return isLocalAddress(address.hostAddress.orEmpty())
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        return address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isAnyLocalAddress ||
            address.isMulticastAddress ||
            (first and 0xFE) == 0xFC || // unique-local fc00::/7
            // IPv4-mapped ::ffff:a.b.c.d of a local IPv4 address
            (bytes.copyOfRange(0, 10).all { it.toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF &&
                isLocalAddress("${bytes[12].toInt() and 0xFF}.${bytes[13].toInt() and 0xFF}." +
                    "${bytes[14].toInt() and 0xFF}.${bytes[15].toInt() and 0xFF}")) ||
            (first == 0x20 && second == 0x01 && (bytes[2].toInt() and 0xFF) == 0x0D &&
                (bytes[3].toInt() and 0xFF) == 0xB8) // documentation 2001:db8::/32
    }

    /**
     * Whether [literal] can only be an IPv6 literal, so that [InetAddress.getByName]
     * parses it instead of resolving it as a name: hex, colons, an embedded IPv4
     * tail and a zone, with at least two colons (a `host:port` has one).
     */
    private fun isIpv6Literal(literal: String): Boolean =
        literal.count { it == ':' } >= 2 &&
            literal.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it in ":.%_" }

    /** Whether [literal] parses as an IPv6 address, zone aside; no resolver is asked. */
    private fun isValidIpv6Literal(literal: String): Boolean {
        if (!isIpv6Literal(literal)) return false
        return try {
            InetAddress.getByName(literal.substringBefore('%')).address.size in 4..16
        } catch (_: Exception) {
            false
        }
    }

    /**
     * A real authenticated SOCKS5 probe through Arman to the selected profile's server:
     * CONNECT for TCP profiles (the domain form is sent as a domain, so Mozilla's exit
     * resolves it, as Xray's dial through the same listener will), UDP ASSOCIATE for
     * UDP profiles, whose servers may not listen on TCP at all and would refuse a
     * CONNECT probe even when the chain is healthy. The associate reply proves the
     * authenticated listener accepts UDP relaying; reachability of the UDP server
     * itself is Xray's handshake to prove once the chain is up.
     */
    private fun probeSocksConnect(endpoint: Endpoint, profile: ProfileItem) {
        val host = profile.server?.trim().orEmpty().removeSurrounding("[", "]")
        val port = profile.serverPort?.trim()?.toIntOrNull() ?: armanError(R.string.arman_error_no_valid_port)
        socksConnect(endpoint, host, port, isUdpProfile(profile))
        LogUtil.i(
            AppConfig.TAG,
            if (isUdpProfile(profile)) {
                "ArmanCore: UDP associate probe through Mozilla for $host:$port succeeded"
            } else {
                "ArmanCore: probe through Mozilla to $host:$port succeeded"
            }
        )
    }

    /**
     * Times a TCP CONNECT to [host]:[port] through the running core's
     * authenticated SOCKS listener (Mozilla to the server), for tcping in
     * Firefox/chain mode; -1 when it does not connect. Never direct.
     */
    internal fun tcpProbeTimeMs(host: String, port: Int, timeoutMs: Int = PROBE_TIMEOUT_MS): Long {
        val endpoint = currentEndpoint() ?: return -1L
        val started = System.currentTimeMillis()
        return try {
            socksConnect(endpoint, host.trim().removeSurrounding("[", "]"), port, udp = false, timeoutMs = timeoutMs)
            (System.currentTimeMillis() - started).coerceAtLeast(1L)
        } catch (_: Exception) {
            -1L
        }
    }

    private fun socksConnect(endpoint: Endpoint, host: String, port: Int, udp: Boolean, timeoutMs: Int = PROBE_TIMEOUT_MS) {
        Socket().use { socket ->
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(endpoint.socksHost, endpoint.socksPort), 5_000)
            val out = socket.getOutputStream()
            val input = socket.getInputStream()

            out.write(byteArrayOf(5, 1, 2))
            out.flush()
            val greeting = readFully(input, 2)
            if (greeting[0].toInt() != 5 || greeting[1].toInt() != 2) {
                armanError(R.string.arman_error_socks_auth_not_accepted)
            }
            val user = endpoint.socksUsername.toByteArray(Charsets.UTF_8)
            val pass = endpoint.socksPassword.toByteArray(Charsets.UTF_8)
            out.write(byteArrayOf(1, user.size.toByte()))
            out.write(user)
            out.write(byteArrayOf(pass.size.toByte()))
            out.write(pass)
            out.flush()
            val auth = readFully(input, 2)
            if (auth[1].toInt() != 0) armanError(R.string.arman_error_socks_credentials_rejected)

            // UDP ASSOCIATE asks for a relay with an unspecified client address
            // (0.0.0.0:0); CONNECT dials the profile's server itself.
            val request = mutableListOf<Byte>(5, if (udp) 3 else 1, 0)
            when {
                udp -> {
                    request.add(1)
                    repeat(4) { request.add(0) }
                }
                isIpv6Literal(host) -> {
                    request.add(4)
                    InetAddress.getByName(host.substringBefore('%')).address
                        .forEach { request.add(it) }
                }
                parseIpv4(host) != null -> {
                    request.add(1)
                    parseIpv4(host)!!.forEach { request.add(it.toByte()) }
                }
                else -> {
                    // The same IDN form Xray's outbound carries, so the probe and
                    // the chain ask Mozilla's exit for the same name.
                    val asciiHost = if (host.all { it.code < 128 }) {
                        host
                    } else {
                        try {
                            IDN.toASCII(host, IDN.ALLOW_UNASSIGNED)
                        } catch (_: IllegalArgumentException) {
                            armanError(R.string.arman_error_invalid_server_name)
                        }
                    }
                    val name = asciiHost.toByteArray(Charsets.UTF_8)
                    if (name.size > 255) armanError(R.string.arman_error_server_name_too_long)
                    request.add(3)
                    request.add(name.size.toByte())
                    name.forEach { request.add(it) }
                }
            }
            request.add((if (udp) 0 else port shr 8).toByte())
            request.add((if (udp) 0 else port).toByte())
            out.write(request.toByteArray())
            out.flush()

            val reply = readFully(input, 4)
            if (reply[0].toInt() != 5) armanError(R.string.arman_error_socks_bad_reply)
            val result = reply[1].toInt() and 0xFF
            if (result != 0) {
                armanError(R.string.arman_error_probe_failed, host, port, result)
            }
            val boundLength = when (reply[3].toInt()) {
                1 -> 4
                3 -> readFully(input, 1)[0].toInt() and 0xFF
                4 -> 16
                else -> armanError(R.string.arman_error_socks_bad_address_type)
            }
            readFully(input, boundLength + 2)
        }
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val chunk = input.read(buffer, read, count - read)
            if (chunk < 0) armanError(R.string.arman_error_socks_probe_closed)
            read += chunk
        }
        return buffer
    }

    //endregion
}
