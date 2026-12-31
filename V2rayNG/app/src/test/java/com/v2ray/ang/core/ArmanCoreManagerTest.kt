package com.v2ray.ang.core

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Deterministic checks of the Arman chain's profile validation: Mozilla only
 * carries a fixed set of ports, so a profile outside it must be refused with a
 * clear error before anything connects, never connected direct.
 */
class ArmanCoreManagerTest {

    private fun profile(
        type: EConfigType,
        server: String = "example.com",
        port: String = "443",
        network: String? = null,
    ) = ProfileItem.create(type).apply {
        this.server = server
        serverPort = port
        this.network = network
    }

    @Test
    fun `tcp profile on a Mozilla port is accepted`() {
        for (port in listOf("80", "443", "8080", "8443")) {
            assertNull(ArmanCoreManager.chainProfileError(profile(EConfigType.VLESS, port = port)))
        }
    }

    @Test
    fun `tcp profile on another port is refused`() {
        val error = ArmanCoreManager.chainProfileError(profile(EConfigType.VLESS, port = "8388"))
        assertNotNull(error)
        assertTrue(error!!.args.contains(8388))
    }

    @Test
    fun `udp profile accepts Mozilla udp ports and the high range`() {
        for (port in listOf("80", "443", "3478", "8080", "8443", "49152", "65534")) {
            assertNull(
                ArmanCoreManager.chainProfileError(profile(EConfigType.WIREGUARD, port = port))
            )
        }
    }

    @Test
    fun `udp profile outside the Mozilla udp ports is refused`() {
        assertNotNull(
            ArmanCoreManager.chainProfileError(profile(EConfigType.HYSTERIA2, port = "8388"))
        )
        assertNotNull(
            ArmanCoreManager.chainProfileError(profile(EConfigType.WIREGUARD, port = "65535"))
        )
    }

    @Test
    fun `quic transport counts as udp`() {
        assertNull(
            ArmanCoreManager.chainProfileError(
                profile(EConfigType.VLESS, port = "3478", network = "quic")
            )
        )
        assertNotNull(
            ArmanCoreManager.chainProfileError(
                profile(EConfigType.VLESS, port = "3478", network = "tcp")
            )
        )
    }

    @Test
    fun `private and loopback servers are refused`() {
        assertNotNull(
            ArmanCoreManager.chainProfileError(profile(EConfigType.VLESS, server = "127.0.0.1"))
        )
        assertNotNull(
            ArmanCoreManager.chainProfileError(profile(EConfigType.VLESS, server = "192.168.1.1"))
        )
        assertNotNull(
            ArmanCoreManager.chainProfileError(profile(EConfigType.VLESS, server = "localhost"))
        )
    }

    @Test
    fun `incompatible profile kinds are refused`() {
        for (type in listOf(
            EConfigType.CUSTOM,
            EConfigType.CUSTOM_OUTBOUND,
            EConfigType.PROXYCHAIN,
            EConfigType.POLICYGROUP,
            EConfigType.AETHER,
        )) {
            assertNotNull(ArmanCoreManager.chainProfileError(profile(type)))
        }
    }

    @Test
    fun `cgnat unique-local and mapped loopback servers are refused`() {
        for (server in listOf(
            "100.64.1.1",
            "fd00::1",
            "fe80::1",
            "::ffff:127.0.0.1",
            "localhost.",
            "224.0.0.1",
        )) {
            assertNotNull(
                ArmanCoreManager.chainProfileError(profile(EConfigType.VLESS, server = server)),
                server,
            )
        }
    }

    @Test
    fun `numeric hosts that are not ipv4 literals are refused`() {
        for (server in listOf("127.1", "2130706433", "0x7f000001", "999.1.1.1", "0177.0.0.1")) {
            assertNotNull(
                ArmanCoreManager.chainProfileError(profile(EConfigType.VLESS, server = server)),
                server,
            )
        }
    }

    @Test
    fun `dial tricks and transports the chain cannot govern are refused`() {
        assertNotNull(
            ArmanCoreManager.chainProfileError(
                profile(EConfigType.VLESS).apply { dialMode = "ttl.10" }
            )
        )
        assertNotNull(
            ArmanCoreManager.chainProfileError(
                profile(EConfigType.HYSTERIA2).apply { portHopping = "20000-50000" }
            )
        )
        assertNotNull(
            ArmanCoreManager.chainProfileError(
                profile(EConfigType.VLESS, network = "xdrive")
            )
        )
        assertNotNull(
            ArmanCoreManager.chainProfileError(
                profile(EConfigType.VLESS).apply {
                    echConfigList = "cloudflare-ech.com+https://1.1.1.1/dns-query"
                }
            )
        )
        // A static ECH config list fetches nothing and stays allowed.
        assertNull(
            ArmanCoreManager.chainProfileError(
                profile(EConfigType.VLESS).apply { echConfigList = "AEX+DQ" }
            )
        )
    }

    @Test
    fun `export masking removes the arman credential and dashboard token`() {
        val exported = """
            {
              "outbounds": [
                {"tag": "proxy", "protocol": "vless", "settings": {"id": "profile-id"}},
                {"tag": "arman-chain", "protocol": "socks",
                 "settings": {"address": "127.0.0.1", "port": 10810,
                              "user": "arman-random", "pass": "random-secret"}}
              ],
              "local_token": "dashboard-secret"
            }
        """.trimIndent()
        val masked = CoreConfigManager.maskArmanSecretsForExport(exported)
        assertTrue("random-secret" !in masked)
        assertTrue("arman-random" !in masked)
        assertTrue("dashboard-secret" !in masked)
        // The selected profile's own credential is what a full export carries.
        assertTrue("profile-id" in masked)
    }

    @Test
    fun `country label is the country alone without a repeated city`() {
        // Mozilla's locations are countries; name and city repeat.
        assertTrue(ArmanCoreManager.cleanCountryName("Germany, Frankfurt", "Frankfurt", "DE") == "Germany")
        assertTrue(ArmanCoreManager.cleanCountryName("Germany", "Germany", "DE") == "Germany")
        assertTrue(ArmanCoreManager.cleanCountryName("Frankfurt, Germany", "Frankfurt", "DE") == "Germany")
        assertTrue(ArmanCoreManager.cleanCountryName("Germany, Germany", "", "DE") == "Germany")
        assertTrue(ArmanCoreManager.cleanCountryName("", "", "DE") == "DE")
    }

    @Test
    fun `missing server or port is refused`() {
        assertNotNull(ArmanCoreManager.chainProfileError(profile(EConfigType.VLESS, server = "")))
        assertNotNull(ArmanCoreManager.chainProfileError(profile(EConfigType.VLESS, port = "")))
        assertNotNull(ArmanCoreManager.chainProfileError(profile(EConfigType.VLESS, port = "abc")))
    }
}
