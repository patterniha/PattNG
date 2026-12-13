package com.v2ray.ang.core

import android.content.Context
import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AetherScanResult(
    val endpoint: AetherEndpoint,
    val innerHop: AetherEndpoint? = null,
    /** The MASQUE server name the scan moved to, as only gateways reached with it answered; null when it kept the first. */
    val masqueSni: String? = null,
)

object AetherScanner {

    private const val SCAN_TIMEOUT_MS = 8 * 60_000L

    private val masqueGateway = Regex("""selected MASQUE gateway (\S+)""")
    private val wireguardEndpoint = Regex("""selected WireGuard endpoint (\S+)""")
    private val goolHops = Regex("""using cloudflare edge (\S+) \(outer\) and (\S+) \(inner\)""")
    private val mimHops = Regex("""masque-in-masque ready: (\S+) \(outer\) and (\S+) \(inner\)""")
    private val goolOverMasqueReady = Regex("""gool ready: masque (\S+) carries wireguard (\S+)""")
    private val exitAccepted = Regex("""exit location \S+ accepted""")
    private val exitRejected = Regex("""exit location \S+ rejected""")

    /** The core's word that a scan reached gateways only with another server name of its list, which it sends from then on (aether modes/masque.rs). */
    private val masqueSniMove = Regex("""the scan reached gateways only with the server name ([^\s;]+); switching to it""")

    suspend fun scan(
        context: Context,
        profile: ProfileItem,
        onOutput: (String) -> Unit = {},
    ): AetherScanResult? {
        val protocol = AetherProtocol.fromString(profile.aetherProtocol)
        val port = withContext(Dispatchers.IO) { AetherCoreManager.scanPort(profile) }
        return AetherCoreManager.runUntil(
            context = context,
            arguments = AetherCoreManager.buildArguments(profile, port, scan = true),
            exit = AetherExit.of(profile),
            timeoutMs = SCAN_TIMEOUT_MS,
            source = "aether-scan",
            onOutput = onOutput,
            // Through the Psiphon that makes the handshake, the exit rule holds at its region unless the profile names one.
            match = matcher(protocol, exitRuled = !profile.aetherExitLoc.isNullOrBlank() || AetherCoreManager.handshakeViaOf(profile) != null),
        )
    }

    /**
     * What ends a scan, line by line. Without an exit rule, the line that names the endpoint. With
     * one, the core names its endpoint before it checks the exit behind it and looks again when the
     * rule refuses it, so the endpoint named last counts only once the core has accepted its exit.
     * Masque-in-masque and WireGuard over MASQUE say they are ready after that check, so their line
     * stands on its own either way. The result carries the server name the scan moved to, which the
     * core keeps for the rest of its run.
     */
    internal fun matcher(protocol: AetherProtocol, exitRuled: Boolean): (String) -> AetherScanResult? {
        val endpoint = endpointMatcher(protocol, exitRuled)
        var movedTo: String? = null
        return { line ->
            masqueSniMove.find(line)?.let { movedTo = it.groupValues[1] }
            endpoint(line)?.copy(masqueSni = movedTo)
        }
    }

    /** [matcher] for the endpoint alone. */
    private fun endpointMatcher(protocol: AetherProtocol, exitRuled: Boolean): (String) -> AetherScanResult? {
        if (!exitRuled || protocol == AetherProtocol.MIM || protocol == AetherProtocol.WG_OVER_MASQUE) return { line -> parse(protocol, line) }
        var named: AetherScanResult? = null
        return { line ->
            val found = parse(protocol, line)
            when {
                found != null -> {
                    named = found
                    null
                }

                exitAccepted.containsMatchIn(line) -> named
                exitRejected.containsMatchIn(line) -> {
                    named = null
                    null
                }

                else -> null
            }
        }
    }

    fun parse(protocol: AetherProtocol, line: String): AetherScanResult? = when (protocol) {
        AetherProtocol.GOOL -> hopsOf(goolHops, line)
        AetherProtocol.MIM -> hopsOf(mimHops, line)
        AetherProtocol.MASQUE -> masqueGateway.find(line)?.let { endpointOf(it.groupValues[1]) }?.let(::AetherScanResult)
        AetherProtocol.WIREGUARD -> wireguardEndpoint.find(line)?.let { endpointOf(it.groupValues[1]) }?.let(::AetherScanResult)
        // Once the whole tunnel carries, the gateway alone: the WireGuard endpoint inside it is the profile's, which the scan kept.
        AetherProtocol.WG_OVER_MASQUE -> goolOverMasqueReady.find(line)?.let { endpointOf(it.groupValues[1]) }?.let(::AetherScanResult)
    }

    private fun hopsOf(hops: Regex, line: String): AetherScanResult? = hops.find(line)?.let { match ->
        val outer = endpointOf(match.groupValues[1])
        val inner = endpointOf(match.groupValues[2])
        if (outer != null && inner != null) AetherScanResult(outer, inner) else null
    }

    private fun endpointOf(text: String): AetherEndpoint? {
        AetherEndpoint.parse(text)?.let { return it }
        val separator = text.lastIndexOf(':')
        if (separator <= 0) return null
        return AetherEndpoint.of(text.substring(0, separator), text.substring(separator + 1))
    }
}
