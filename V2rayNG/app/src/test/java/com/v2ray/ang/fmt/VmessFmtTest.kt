package com.v2ray.ang.fmt

import android.text.TextUtils
import android.util.Base64
import android.util.Log
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.VmessQRCode
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.Mockito.mockStatic
import java.util.Base64 as JavaBase64

class VmessFmtTest {

    private lateinit var mockBase64: MockedStatic<Base64>
    private lateinit var mockTextUtils: MockedStatic<TextUtils>
    private lateinit var mockLog: MockedStatic<Log>

    // PattNG: LogUtil keeps one log level for the whole test JVM; the level this class found goes back after each test,
    // for the classes after it, which do not all have Log mocked.
    private var logLevelBefore = 0

    @BeforeEach
    fun setUp() {
        val field = LogUtil::class.java.getDeclaredField("cachedMinPriority")
        field.isAccessible = true
        logLevelBefore = field.getInt(LogUtil)
        field.setInt(LogUtil, Log.VERBOSE)

        mockBase64 = mockStatic(Base64::class.java)
        mockBase64.`when`<ByteArray> {
            Base64.decode(Mockito.anyString(), Mockito.anyInt())
        }.thenAnswer { invocation ->
            val input = (invocation.arguments[0] as String).replace('+', '-').replace('/', '_')
            try {
                JavaBase64.getUrlDecoder().decode(input)
            } catch (_: Exception) {
                ByteArray(0)
            }
        }
        mockBase64.`when`<String> {
            Base64.encodeToString(Mockito.any(), Mockito.anyInt())
        }.thenAnswer { invocation ->
            val input = invocation.arguments[0] as ByteArray
            val flags = invocation.arguments[1] as Int
            val encoder = if ((flags and Base64.URL_SAFE) != 0) {
                JavaBase64.getUrlEncoder()
            } else {
                JavaBase64.getEncoder()
            }
            val result = encoder.encodeToString(input)
            if ((flags and Base64.NO_WRAP) != 0) {
                result.replace("\r", "").replace("\n", "")
            } else {
                result
            }
        }

        mockTextUtils = mockStatic(TextUtils::class.java)
        mockTextUtils.`when`<Boolean> { TextUtils.isEmpty(Mockito.any()) }.thenAnswer { invocation ->
            val cs = invocation.arguments[0] as? CharSequence
            cs.isNullOrEmpty()
        }

        mockLog = mockStatic(Log::class.java)
    }

    @AfterEach
    fun tearDown() {
        mockBase64.close()
        mockTextUtils.close()
        mockLog.close()
        LogUtil::class.java.getDeclaredField("cachedMinPriority").apply { isAccessible = true }
            .setInt(LogUtil, logLevelBefore)
    }

    @Test
    fun parseBase64VmessJson() {
        val json = """
            {
                "v": "2",
                "ps": "MyVmess",
                "add": "vmess.example.com",
                "port": "443",
                "id": "uuid-1234",
                "aid": "0",
                "scy": "auto",
                "net": "ws",
                "type": "none",
                "host": "vmess.example.com",
                "path": "/vmess",
                "tls": "tls",
                "sni": "vmess.example.com",
                "insecure": "1"
            }
        """.trimIndent()
        val base64Str = AppConfig.VMESS + Utils.encode(json)
        val profile = VmessFmt.parse(base64Str)

        assertNotNull(profile)
        profile!!
        assertEquals(EConfigType.VMESS, profile.configType)
        assertEquals("vmess.example.com", profile.server)
        assertEquals("443", profile.serverPort)
        assertEquals("uuid-1234", profile.password)
        assertEquals("auto", profile.method)
        assertEquals("ws", profile.network)
        assertEquals("vmess.example.com", profile.host)
        assertEquals("/vmess", profile.path)
        assertEquals("tls", profile.security)
        assertEquals("vmess.example.com", profile.sni)
        assertEquals(true, profile.insecure)
        assertEquals("MyVmess", profile.remarks)
    }

    @Test
    fun parseVmessStdUri() {
        val uri = "vmess://uuid-1234@vmess.example.com:443?type=ws&security=tls&path=%2Fws#MyStdVmess"
        val profile = VmessFmt.parse(uri)

        assertNotNull(profile)
        profile!!
        assertEquals(EConfigType.VMESS, profile.configType)
        assertEquals("vmess.example.com", profile.server)
        assertEquals("443", profile.serverPort)
        assertEquals("uuid-1234", profile.password)
        assertEquals("ws", profile.network)
        assertEquals("tls", profile.security)
        assertEquals("/ws", profile.path)
        assertEquals("MyStdVmess", profile.remarks)
    }

    @Test
    fun parseInvalidBase64ReturnsNull() {
        val uri = "vmess://invalid-base64-content!!!"
        val profile = VmessFmt.parse(uri)

        assertNull(profile)
    }

    @Test
    fun vmessRoundTrip() {
        val original = ProfileItem.create(EConfigType.VMESS).apply {
            server = "vmess.example.com"
            serverPort = "443"
            password = "uuid-5678"
            method = "auto"
            network = "ws"
            host = "vmess.example.com"
            path = "/vmess-path"
            security = "tls"
            sni = "vmess.example.com"
            insecure = false
            remarks = "Vmess RoundTrip"
        }

        val exportedBase64 = AppConfig.VMESS + VmessFmt.toUri(original)
        val reparsed = VmessFmt.parse(exportedBase64)

        assertNotNull(reparsed)
        reparsed!!
        assertEquals(original.server, reparsed.server)
        assertEquals(original.serverPort, reparsed.serverPort)
        assertEquals(original.password, reparsed.password)
        assertEquals(original.method, reparsed.method)
        assertEquals(original.network, reparsed.network)
        assertEquals(original.host, reparsed.host)
        assertEquals(original.path, reparsed.path)
        assertEquals(original.security, reparsed.security)
        assertEquals(original.sni, reparsed.sni)
        assertEquals(original.remarks, reparsed.remarks)
    }

    // PattNG: the members it adds to the QR-code JSON: dialMode, tcpUserTimeout, curvePreferences and
    // enableSessionResumption.
    private fun createConfig(mode: String?): ProfileItem =
        ProfileItem.create(EConfigType.VMESS).apply {
            remarks = "Dial Mode"
            server = "example.com"
            serverPort = "443"
            password = "uuid"
            method = "auto"
            network = "tcp"
            headerType = "none"
            dialMode = mode
        }

    private fun encodeQrCode(json: String): String =
        "vmess://" + JavaBase64.getEncoder().encodeToString(json.toByteArray())

    @Test
    fun test_toUri_writesDialModeIntoQrCodeJson() {
        val uri = VmessFmt.toUri(createConfig("code-1"))

        val json = String(JavaBase64.getDecoder().decode(uri))
        val vmessQRCode = JsonUtil.fromJson(json, VmessQRCode::class.java)
        assertNotNull(vmessQRCode)
        assertEquals("code-1", vmessQRCode?.dialMode)
    }

    @Test
    fun test_parse_readsDialModeFromQrCodeJson() {
        val json = """{"v":"2","ps":"Dial Mode","add":"example.com","port":"443","id":"uuid","aid":"0","scy":"auto","net":"tcp","type":"none","host":"","path":"","tls":"","sni":"","alpn":"","fp":"","dialMode":"code-1"}"""

        val result = VmessFmt.parse(encodeQrCode(json))

        assertNotNull(result)
        assertEquals("code-1", result?.dialMode)
        assertEquals("example.com", result?.server)
    }

    @Test
    fun test_parse_leavesDialModeEmptyWhenAbsent() {
        val json = """{"v":"2","ps":"Plain","add":"example.com","port":"443","id":"uuid","aid":"0","scy":"auto","net":"tcp","type":"none","host":"","path":"","tls":""}"""

        val result = VmessFmt.parse(encodeQrCode(json))

        assertNotNull(result)
        assertTrue(result?.dialMode.isNullOrEmpty())
    }

    @Test
    fun test_parseAndToUri_roundTripPreservesDialMode() {
        val regenerated = VmessFmt.toUri(createConfig("code-1"))

        val reparsed = VmessFmt.parse("vmess://$regenerated")

        assertNotNull(reparsed)
        assertEquals("code-1", reparsed?.dialMode)
    }

    // PattNG: tcpUserTimeout, the "tut" member of the QR-code JSON, as PattN writes it: the number where it counts
    // (TcpUserTimeoutRule), blank otherwise.
    @Test
    fun test_toUriAndParse_carryTcpUserTimeoutInQrCodeJsonWhereItCounts() {
        val config = createConfig("code-1").apply { tcpUserTimeout = 10000 }

        val json = String(JavaBase64.getDecoder().decode(VmessFmt.toUri(config)))
        assertEquals("10000", JsonUtil.fromJson(json, VmessQRCode::class.java)?.tut)
        assertEquals(10000, VmessFmt.parse("vmess://${VmessFmt.toUri(config)}")?.tcpUserTimeout)

        // Over mKCP the connection is UDP: the member stays blank.
        config.network = "kcp"
        val kcpJson = String(JavaBase64.getDecoder().decode(VmessFmt.toUri(config)))
        assertEquals("", JsonUtil.fromJson(kcpJson, VmessQRCode::class.java)?.tut)
    }

    @Test
    fun test_parse_readsTcpUserTimeoutFromQrCodeJsonAsAWholeNumberAboveZero() {
        fun parsed(value: String) = VmessFmt.parse(
            encodeQrCode(
                """{"v":"2","ps":"Timeout","add":"example.com","port":"443","id":"uuid","aid":"0","scy":"auto","net":"tcp","type":"none","host":"","path":"","tls":"","tut":"$value"}"""
            )
        )

        assertEquals(10000, parsed("10000")?.tcpUserTimeout)
        for (none in listOf("", "0", "-1", "2s")) {
            assertNotNull(parsed(none))
            assertNull(parsed(none)?.tcpUserTimeout, none)
        }
    }

    // PattNG: the QR-code JSON carries them as its own "cp" and "esr" members, after "cs".
    @Test
    fun test_toUriAndParse_carryCurvePreferencesAndSessionResumptionInQrCodeJson() {
        val config = createConfig(null).apply {
            security = "tls"
            fingerPrint = "unsafe"
            curvePreferences = "X25519"
            enableSessionResumption = true
        }

        val regenerated = VmessFmt.toUri(config)
        val json = String(JavaBase64.getDecoder().decode(regenerated))
        val vmessQRCode = JsonUtil.fromJson(json, VmessQRCode::class.java)
        assertEquals("X25519", vmessQRCode?.cp)
        assertEquals("1", vmessQRCode?.esr)
        assertTrue(json.indexOf("\"cs\"") < json.indexOf("\"cp\"") && json.indexOf("\"cp\"") < json.indexOf("\"esr\""), json)

        val reparsed = VmessFmt.parse("vmess://$regenerated")
        assertEquals("X25519", reparsed?.curvePreferences)
        assertEquals(true, reparsed?.enableSessionResumption)

        config.enableSessionResumption = false
        val off = VmessFmt.parse("vmess://${VmessFmt.toUri(config)}")
        assertEquals(false, off?.enableSessionResumption)
    }
}
