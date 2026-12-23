package com.v2ray.ang.dto.entities

import com.v2ray.ang.AppConfig
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.util.Utils

data class ProfileItem(
    val configVersion: Int = 4,
    val configType: EConfigType,
    var subscriptionId: String = "",
    var addedTime: Long = System.currentTimeMillis(),

    var remarks: String = "",
    var description: String? = null,
    var server: String? = null,
    var serverPort: String? = null,

    var password: String? = null,
    var method: String? = null,
    var flow: String? = null,
    var username: String? = null,

    var muxEnabled: Boolean? = null,
    var muxMaxInnerConns: Int? = null,
    var muxXudpMaxInnerConns: Int? = null,
    var muxXudpProxyUDP443: String? = null,
    var muxMaxReuseTimes: Int? = null,
    var muxXudpMaxReuseTimes: Int? = null,

    var network: String? = null,
    var headerType: String? = null,
    var host: String? = null,
    var path: String? = null,
    var headers: String? = null,
    var seed: String? = null,
    var kcpMtu: Int? = null,
    var kcpTti: Int? = null,

    var quicSecurity: String? = null,
    var quicKey: String? = null,
    var mode: String? = null,
    var serviceName: String? = null,
    var authority: String? = null,
    var xhttpMode: String? = null,
    var xhttpExtra: String? = null,
    var xdriveService: String? = null,
    var xdriveSecrets: String? = null,
    var xdriveExtra: String? = null,
    var finalMask: String? = null,

    var security: String? = null,
    var sni: String? = null,
    var alpn: String? = null,
    var fingerPrint: String? = null,
    var cipherSuites: String? = null,
    // PattNG: TLS curvePreferences, the names joined by ',' as alpn's are, and enableSessionResumption, after cipherSuites
    var curvePreferences: String? = null,
    var enableSessionResumption: Boolean? = null,
    var insecure: Boolean? = null,
    var echConfigList: String? = null,
    var echOutbound: String? = null,
    var verifyPeerCertByName: String? = null,
    var pinnedCA256: String? = null,

    var publicKey: String? = null,
    var shortId: String? = null,
    var spiderX: String? = null,
    var mldsa65Verify: String? = null,

    var secretKey: String? = null,
    var preSharedKey: String? = null,
    var localAddress: String? = null,
    var reserved: String? = null,
    var mtu: Int? = null,
    var remoteDNS: String? = null,

    var obfs: String? = null,
    var obfsPassword: String? = null,
    var minPacketSize: String? = null,
    var maxPacketSize: String? = null,
    var portHopping: String? = null,
    var portHoppingInterval: String? = null,
    @Deprecated("Use pinnedCA256")
    var pinSHA256: String? = null,
    var bandwidthDown: String? = null,
    var bandwidthUp: String? = null,

    var policyGroupType: String? = null,
    var policyGroupSubscriptionId: String? = null,
    var policyGroupFilter: String? = null,
    var policyGroupTestOutbounds: Boolean? = null,
    var policyGroupFallbackTag: String? = null,
    @Deprecated("Use proxyChainProfileList")
    var proxyChainProfiles: String? = null,
    var proxyChainProfileList: List<String>? = null,

    var browserDialerMode: String? = null,

    var dialMode: String? = null,

    /**
     * PattNG: sockopt.tcpUserTimeout of the outbound, in milliseconds, after dialMode; null when unset. It counts only
     * where the outbound connects over TCP, see TcpUserTimeoutRule; an Aether profile's is that of its freedom exit-node.
     */
    var tcpUserTimeout: Int? = null,

    /**
     * Xray targetStrategy of the outbound built for this profile; null means the profile's default, see
     * CoreOutboundBuilder.defaultTargetStrategy.
     */
    var targetStrategy: String? = null,

    var aetherProtocol: String? = null,
    var aetherTransport: String? = null,

    /**
     * The server name the MASQUE handshakes put in their ClientHello, the core's --masque-sni; null means
     * AppConfig.AETHER_MASQUE_SNI. Only a MASQUE tunnel takes it.
     */
    var aetherMasqueSni: String? = null,
    var aetherScanMode: String? = null,
    var aetherObfuscation: String? = null,

    /**
     * The ClientHello of the core's TLS handshakes, an AetherFingerprint type: its cipher suites, groups, key shares,
     * signature algorithms and extensions; null means Chrome's. Only a MASQUE tunnel takes it.
     */
    var aetherFingerprint: String? = null,

    /** What the core sends ahead of every HTTP/3 handshake, an AetherOpener type; null means the core's auto. */
    var aetherOpener: String? = null,

    /**
     * The Psiphon region the HTTP/3 handshake of the tunnel is made from, the core's --handshake-via: the connection then
     * moves over to this line, and the tunnel leaves WARP there. Null means the handshake is made on this line.
     */
    var aetherHandshakeVia: String? = null,
    var aetherIpVersion: String? = null,
    var aetherWiwOuter: String? = null,
    var aetherWiwInner: String? = null,

    /**
     * How WireGuard over MASQUE reaches its WireGuard hop, the core's --nat64: off, countries or /96 prefixes; null means
     * auto, through a public NAT64 the exit rule allows, whose country the tunnel then leaves from.
     */
    var aetherNat64: String? = null,
    var aetherFragment: Boolean? = null,
    var aetherFragmentSize: String? = null,
    var aetherFragmentDelay: String? = null,

    /** Whether the MASQUE handshake hides its server name with Encrypted Client Hello; null means it does not. */
    var aetherEch: Boolean? = null,

    /** The resolver the core asks for the ECH key: udp://, tcp:// or https://; null means AppConfig.AETHER_ECH_DNS. */
    var aetherEchDns: String? = null,

    /** The domain whose HTTPS record gives the ECH key; null means AppConfig.AETHER_ECH_DOMAIN. */
    var aetherEchDomain: String? = null,

    /** The resolvers names are looked up with inside the tunnel, comma-separated; null means the core's own. */
    var aetherDns: String? = null,

    /** The exit rule the core holds the tunnel to: country codes to allow, or with a leading ! to refuse; null means any exit. */
    var aetherExitLoc: String? = null,

    /**
     * The name of the profile the core dials out through: its outbound is the exit-node, as a proxy chain's hop is.
     * Like the hops of a chain, it goes by its name, which a subscription's update keeps while it gives every profile
     * a new guid. Null means freedom, with the finalMask and the dialMode of this profile. No link carries it: the
     * name is that of a profile of this device.
     */
    var aetherExitNode: String? = null,

    /**
     * The loopback port the Aether core of this profile listened on, from before every core came to
     * listen on the Aether listen port of the settings. Nothing reads it any more; profiles that carry
     * it keep it as they were stored.
     */
    var aetherListenPort: String? = null,

    /** Where Psiphon stands in the tunnel, an AetherPsiphon type; null means it is not used. */
    var aetherPsiphon: String? = null,
    var aetherPsiphonMode: String? = null,

    /** Whether Psiphon fetches its tactics, an AetherPsiphonTactics type; null means as the core decides. */
    var aetherPsiphonTactics: String? = null,
    var aetherPsiphonCdnIps: String? = null,
    var aetherPsiphonCdnSni: String? = null,
    /** Which of the CDN edge lists built into Psiphon the fronting scan tries, AetherPsiphonCdnSet types comma separated; null means all. */
    var aetherPsiphonCdnSets: String? = null,
    var aetherPsiphonRegion: String? = null,
    /** Whether Psiphon starts from the server list the app bundles; null means yes, false means it fetches a fresh list first. */
    var aetherPsiphonBundledList: Boolean? = null,

    /** Where Tor stands in the tunnel, an AetherTor type; null means it is not used. */
    var aetherTor: String? = null,

    /** When Tor turns to bridges, an AetherTorBridges type; null means when Tor is blocked. */
    var aetherTorBridges: String? = null,

    /** The profile's own bridge lines, one per line as torrc writes them, used when aetherTorBridges says so. */
    var aetherTorBridgeLines: String? = null,

    /** Where Tor's fetched bridges come from, an AetherTorRelays type; null means bridgedb and the public relays. */
    var aetherTorRelays: String? = null,

    /** The command line of this profile's core, written by hand in place of the one built from the settings; null follows the settings. */
    var aetherCommand: String? = null,
) {

    companion object {
        fun create(configType: EConfigType): ProfileItem =
            ProfileItem(configType = configType)

        /**
         * PattNG: the names of the members of a proxy chain, as PattNG wrote them into [proxyChainProfiles] before
         * [proxyChainProfileList] (upstream #6438), in their order: separated by commas, a comma or a backslash that is
         * part of a name written after a backslash. A chain written before that, whose names had no backslash, reads as
         * it did. See [moveLegacyProxyChain].
         */
        fun proxyChainMembersOf(text: String?): List<String> {
            if (text.isNullOrEmpty()) return emptyList()
            val members = mutableListOf<String>()
            val member = StringBuilder()
            var index = 0
            while (index < text.length) {
                val char = text[index]
                val next = text.getOrNull(index + 1)
                when {
                    char == '\\' && (next == ',' || next == '\\') -> {
                        member.append(next)
                        index++
                    }

                    char == ',' -> {
                        members += member.toString()
                        member.clear()
                    }

                    else -> member.append(char)
                }
                index++
            }
            members += member.toString()
            return members
        }
    }

    /**
     * PattNG: the names of the members of this proxy chain in their order: [proxyChainProfileList], or, for a chain still
     * stored in [proxyChainProfiles] the way PattNG wrote it before the list (a backup of an older PattNG restored after
     * the migration ran), those names, see [proxyChainMembersOf].
     */
    @Suppress("DEPRECATION") // Reads the field upstream #6438 deprecated; remove together with moveLegacyProxyChain.
    fun proxyChainMembers(): List<String> =
        proxyChainProfileList?.takeIf { it.isNotEmpty() } ?: proxyChainMembersOf(proxyChainProfiles)

    /**
     * PattNG: moves the members of a chain stored in [proxyChainProfiles] into [proxyChainProfileList] (upstream #6438),
     * read as PattNG wrote them there, see [proxyChainMembersOf]: a comma or a backslash inside a name stays in it, and
     * nothing is trimmed, where upstream's split on every comma would cut such a name in two. Clears the old field;
     * false when there is nothing to move or the list is set already. Remove it, and the fallback of
     * [proxyChainMembers], once no supported PattNG release or backup stores members in [proxyChainProfiles].
     */
    @Suppress("DEPRECATION") // Moves off the field upstream #6438 deprecated.
    fun moveLegacyProxyChain(): Boolean {
        if (proxyChainProfiles.isNullOrEmpty() || !proxyChainProfileList.isNullOrEmpty()) return false
        proxyChainProfileList = proxyChainMembersOf(proxyChainProfiles)
        proxyChainProfiles = null
        return true
    }

    fun getServerAddressAndPort(): String {
        if (server.isNullOrEmpty() && configType == EConfigType.CUSTOM) {
            return "${AppConfig.LOOPBACK}:${AppConfig.PORT_SOCKS}"
        }
        return "${Utils.getIpv6Address(server)}:$serverPort"
    }

    fun isGeckoObfs(): Boolean =
        obfs.equals("gecko", ignoreCase = true)
                || minPacketSize.isNotNullEmpty()
                || maxPacketSize.isNotNullEmpty()

    /**
     * Dedicated identity for "remove duplicate configurations".
     *
     * Ignores metadata that does not affect connection:
     * - configVersion
     * - subscriptionId
     * - addedTime
     * - remarks
     * - description
     *
     * All other fields, including configType, are included in the comparison.
     *
     * Returns a copy; the caller must not modify it further.
     */
    fun duplicateIdentity(): ProfileItem =
        copy(
            configVersion = 0,
            subscriptionId = "",
            addedTime = 0L,
            remarks = "",
            description = null
        )
}
