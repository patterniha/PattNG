package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.ArmanCoreManager
import com.v2ray.ang.dto.IPAPIInfo
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.Proxy
import java.net.URL
import java.net.UnknownHostException
import java.net.HttpURLConnection

object SpeedtestManager {

    data class RemoteEndpointInfo(
        val country: String?,
        val ipAddress: String?,
    )

    /**
     * Measures the time taken to establish a TCP connection to a given URL and port.
     *
     * @param url The URL to connect to.
     * @param port The port to connect to.
     * @return The connection time in milliseconds, or -1 if the connection failed.
     */
    fun socketConnectTime(url: String, port: Int, timeoutMs: Int = 1500): Long {
        // A direct TCP probe resolves and dials outside the Arman chain;
        // in chain mode it is refused here as well as at its callers, so a
        // future caller cannot leak the device IP or a DNS query.
        if (ArmanCoreManager.isFirefoxEnabled()) {
            // Tcping in Firefox/chain mode goes through Mozilla to the
            // server (the worker connected the core first); without a
            // running core it refuses instead of probing direct.
            return ArmanCoreManager.tcpProbeTimeMs(url, port, timeoutMs.coerceAtLeast(5_000))
        }
        var socket: Socket? = null
        val start = System.currentTimeMillis()

        try {
            socket = Socket()
            socket.connect(InetSocketAddress(url, port), timeoutMs)

            return System.currentTimeMillis() - start
        } catch (e: UnknownHostException) {
            LogUtil.e(AppConfig.TAG, "Unknown host: $url", e)
        } catch (e: IOException) {
            LogUtil.e(AppConfig.TAG, "socketConnectTime IOException: ${e.message}")
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to establish socket connection to $url:$port", e)
        } finally {
            socket?.let { s ->
                try {
                    if (!s.isClosed) {
                        s.close()
                    }
                } catch (closeEx: IOException) {
                }
            }
        }
        return -1
    }

    /**
     * Times one GET of [url] through the running Xray's local SOCKS
     * inbound, so in Firefox/chain mode the delay test travels the whole
     * chain with a budget the slow double hop can meet (the native test
     * shares 12 s between two attempts and timed out on the phone).
     * -1 when the local proxy is off or the request fails.
     */
    fun measureDelayThroughLocalProxy(url: String, timeoutMs: Int = 25_000): Long {
        if (!SettingsManager.isLocalProxyKept()) return -1L
        val started = System.currentTimeMillis()
        var connection: HttpURLConnection? = null
        return try {
            val proxy = Proxy(
                Proxy.Type.SOCKS,
                InetSocketAddress(AppConfig.LOOPBACK, SettingsManager.getSocksPort()),
            )
            connection = URL(url).openConnection(proxy) as HttpURLConnection
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", "Mozilla/5.0")
            val code = connection.responseCode
            if (code in 200..399) {
                (System.currentTimeMillis() - started).coerceAtLeast(1L)
            } else {
                -1L
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Delay test through local proxy failed: ${e.message}")
            -1L
        } finally {
            connection?.disconnect()
        }
    }

    fun getRemoteIPInfo(): RemoteEndpointInfo? {
        val url = MmkvManager.decodeSettingsString(AppConfig.PREF_IP_API_URL)
            .takeIf { !it.isNullOrBlank() } ?: AppConfig.IP_API_URL

        val proxyUsername = SettingsManager.getSocksUsername()
        val proxyPassword = SettingsManager.getSocksPassword()
        val httpPort = SettingsManager.getHttpPort()
        if (httpPort == 0) return null
        val content = HttpUtil.getUrlContent(
            UrlContentRequest(
                url = url,
                timeout = if (ArmanCoreManager.isFirefoxEnabled()) 15_000 else 5000,
                httpPort = httpPort,
                proxyUsername = proxyUsername,
                proxyPassword = proxyPassword
            )
        ) ?: return null
        val ipInfo = JsonUtil.fromJsonSafe(content, IPAPIInfo::class.java) ?: return null

        val ip = listOf(
            ipInfo.ip,
            ipInfo.clientIp,
            ipInfo.ip_addr,
            ipInfo.query
        ).firstOrNull { !it.isNullOrBlank() }

        val country = listOf(
            ipInfo.country_code,
            ipInfo.country,
            ipInfo.countryCode,
            ipInfo.location?.country_code
        ).firstOrNull { !it.isNullOrBlank() }

        return RemoteEndpointInfo(
            country = country,
            ipAddress = ip,
        )
    }
}
