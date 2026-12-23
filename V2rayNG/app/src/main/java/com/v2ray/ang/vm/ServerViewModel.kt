package com.v2ray.ang.vm

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.EchOutbound
import com.v2ray.ang.core.TlsSettingsCheck
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.toast
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.CertificateFingerprintManager
import com.v2ray.ang.ui.mobile.server.ServerUiState
import com.v2ray.ang.util.JsonUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared ViewModel for regular outbound profiles.
 * Encapsulates server configuration loading, validation, saving, deletion, and CA256 cert fetching.
 *
 * PattNG: of the editor of a profile the screen builds whole from what it shows, as a VLESS or an Aether one, see
 * BaseServerActivity: the profile is read, saved and deleted off the main thread, see [ProfileEditorViewModel]. Unlike a
 * proxy chain's, whose screen sets a few fields on the profile as stored, the profile is stored as built.
 */
class ServerViewModel(
    application: Application,
    source: ProfileEditorSource,
    guid: String,
    subscriptionId: String?,
    type: EConfigType,
    serviceRunning: Boolean = false,
) : ProfileEditorViewModel(application, source, guid, subscriptionId, serviceRunning) {

    /**
     * PattNG: the profile the screen opened on, read off the main thread, see [openedWith]: the one [guid] names, or a
     * new one of [type], as for a new profile, or one gone by then.
     */
    val opened: StateFlow<ProfileItem?> = openedWith {
        guid.takeIf { it.isNotEmpty() }?.let { source.loadProfile(it) } ?: ProfileItem.create(type)
    }

    fun validateBasicConfig(state: ServerUiState): Boolean {
        val remarksErr = state.remarks.isBlank()
        val addressErr = state.address.isBlank()
        val portErr = invalidPort(state.configType, state.port)

        state.isRemarksError = remarksErr
        state.isAddressError = addressErr
        state.isPortError = portErr

        return !(remarksErr || addressErr || portErr)
    }

    fun validateCommonConfig(state: ServerUiState, config: ProfileItem): Boolean {
        if (config.password.isNullOrBlank()) state.isPasswordError = true
        if (passwordError(config) != null) return false
        val error = configError(config) ?: return tellTlsError(config) == null
        toast(error)
        return false
    }

    private fun passwordError(config: ProfileItem): Int? {
        if (!config.password.isNullOrBlank()) return null
        return when (config.configType) {
            EConfigType.VMESS, EConfigType.VLESS -> R.string.server_lab_id
            EConfigType.TROJAN, EConfigType.SHADOWSOCKS, EConfigType.HYSTERIA2 -> R.string.server_lab_id3
            else -> null
        }
    }

    private fun configError(config: ProfileItem): Int? = when {
        config.configType == EConfigType.TROJAN && config.security.isNullOrBlank() -> R.string.server_lab_stream_security
        !config.xhttpExtra.isNullOrBlank() && JsonUtil.parseString(config.xhttpExtra) == null -> R.string.server_lab_xhttp_extra
        !config.finalMask.isNullOrBlank() && JsonUtil.parseString(config.finalMask) == null -> R.string.server_lab_final_mask
        !config.xdriveExtra.isNullOrBlank() && JsonUtil.parseString(config.xdriveExtra) == null -> R.string.server_lab_xdrive_extra
        else -> null
    }

    /**
     * PattNG: tells why the Xray-core fork would not take an ECH or TLS setting of [config], or would not connect with
     * it, and gives the label of its field; null when it takes them all.
     */
    private fun tellTlsError(config: ProfileItem): Int? {
        // The ECH outbound is an outbound JSON object with a tag of its own, used with echConfigList
        val echError = when (EchOutbound.validate(config)) {
            null -> null
            EchOutbound.Error.INVALID_JSON -> R.string.server_lab_ech_outbound to R.string.server_lab_ech_outbound
            EchOutbound.Error.NEEDS_ECH_CONFIG_LIST -> R.string.server_lab_ech_config_list to R.string.toast_ech_outbound_needs_ech_config_list
            EchOutbound.Error.INVALID_TAG -> R.string.server_lab_ech_outbound to R.string.toast_ech_outbound_invalid_tag
        }
        if (echError != null) {
            toast(echError.second)
            return echError.first
        }
        val tlsError = when (TlsSettingsCheck.validate(config)) {
            null -> null
            TlsSettingsCheck.Error.CIPHER_SUITES_NEED_UNSAFE -> R.string.server_lab_cipher_suites to R.string.toast_cipher_suites_need_unsafe
            TlsSettingsCheck.Error.CURVE_PREFERENCES_NEED_UNSAFE -> R.string.server_lab_curve_preferences to R.string.toast_curve_preferences_need_unsafe
            TlsSettingsCheck.Error.WEBSOCKET_ALPN_NOT_HTTP1 -> R.string.server_lab_stream_alpn to R.string.toast_websocket_alpn_http1_only
        }
        if (tlsError != null) {
            localizedContext.toast(tlsError.second, long = true)
            return tlsError.first
        }
        return null
    }

    /**
     * PattNG: stores [config], which the screen has built and checked, off the main thread, into the subscription the
     * screen was opened in when it has none, see [ProfileEditorViewModel]; the screen closes once it is, see
     * [EditorViewModel.outcome]. The profile is deleted with [delete].
     */
    fun saveServer(config: ProfileItem) {
        config.description = AngConfigManager.generateDescription(config)
        launchSave { store(config) }
    }

    /**
     * Validate before scheduling a write so an editor can focus the offending field immediately. PattNG: stored as
     * [saveServer] does; gives the label of that field, null once the write is under way.
     */
    internal fun saveOutbound(config: ProfileItem): Int? {
        val error = if (config.remarks.isBlank()) R.string.server_lab_remarks
        else endpointError(config) ?: passwordError(config) ?: configError(config) ?: normalizeOutboundProtocol(config)
        if (error != null) {
            toast(error)
            return error
        }
        tellTlsError(config)?.let { return it }
        saveServer(config)
        return null
    }

    fun fetchCertificateFingerprint(temp: ProfileItem, state: ServerUiState) {
        if (state.address.isBlank()) {
            toast(R.string.server_lab_address)
            return
        }
        if (state.configType != EConfigType.HYSTERIA2 && (state.port.toIntOrNull() ?: 0) <= 0) {
            toast(R.string.server_lab_port)
            return
        }

        viewModelScope.launch {
            state.isFetchingCert = true
            try {
                val sha256 = withContext(Dispatchers.IO) {
                    CertificateFingerprintManager.fetchForManualFill(temp)
                }
                if (!state.matchesFingerprintRequest(temp)) return@launch
                if (sha256.isNullOrBlank()) {
                    toast(R.string.toast_fetch_cert_sha256_failed)
                } else {
                    state.pinnedCA256 = sha256
                    toastSuccess(R.string.toast_fetch_cert_sha256_success)
                }
            } finally {
                state.isFetchingCert = false
            }
        }
    }

    private fun ServerUiState.matchesFingerprintRequest(request: ProfileItem): Boolean =
        address == request.server && port == request.serverPort && sni == request.sni &&
            streamSecurity == request.security && pinnedCA256 == request.pinnedCA256 &&
            (configType != EConfigType.MASQUE || alpn == request.alpn)

    private fun endpointError(profile: ProfileItem): Int? = when {
        profile.server.isNullOrBlank() -> R.string.server_lab_address
        invalidPort(profile.configType, profile.serverPort) -> R.string.server_lab_port
        else -> null
    }

    internal suspend fun fetchCertificateFingerprint(profile: ProfileItem): String? {
        endpointError(profile)?.let {
            toast(it)
            return null
        }
        val sha256 = withContext(Dispatchers.IO) { CertificateFingerprintManager.fetchForManualFill(profile) }
        if (sha256.isNullOrBlank()) {
            toast(R.string.toast_fetch_cert_sha256_failed)
            return null
        }
        toastSuccess(R.string.toast_fetch_cert_sha256_success)
        return sha256
    }
}

private fun invalidPort(type: EConfigType, port: String?) =
    type != EConfigType.HYSTERIA2 && (port?.toIntOrNull() ?: 0) <= 0

internal const val DEFAULT_MASQUE_ALPN = "h3"

// The phone activities supply these protocol rules via validateProtocolConfig.
internal fun normalizeOutboundProtocol(config: ProfileItem): Int? {
    when (config.configType) {
        EConfigType.HYSTERIA2 -> if (config.security.isNullOrBlank()) config.security = AppConfig.TLS
        EConfigType.MASQUE -> {
            if (!config.headers.isNullOrBlank()) {
                val headers = JsonUtil.fromJsonSafe(config.headers.orEmpty(), JsonObject::class.java)
                if (headers == null || headers.entrySet().any { !it.value.isJsonPrimitive || !it.value.asJsonPrimitive.isString }) {
                    return R.string.sub_setting_request_headers
                }
            }
            val alpn = config.alpn.orEmpty().trim().ifEmpty { DEFAULT_MASQUE_ALPN }
            if (alpn != "h2" && alpn != DEFAULT_MASQUE_ALPN) return R.string.server_lab_stream_alpn
            config.security = AppConfig.TLS
            config.insecure = false
            config.alpn = alpn
        }
        else -> Unit
    }
    return null
}
