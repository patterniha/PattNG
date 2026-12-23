package com.v2ray.ang.vm

import android.app.Application
import androidx.lifecycle.viewModelScope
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
 * Shared ViewModel for all Server/Profile editing UIs under com.v2ray.ang.ui.mobile.server.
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
        val portErr = state.configType != EConfigType.HYSTERIA2 && (state.port.toIntOrNull() ?: 0) <= 0

        state.isRemarksError = remarksErr
        state.isAddressError = addressErr
        state.isPortError = portErr

        return !(remarksErr || addressErr || portErr)
    }

    fun validateCommonConfig(state: ServerUiState, config: ProfileItem): Boolean {
        if (config.password.isNullOrBlank()) {
            state.isPasswordError = true
            if (config.configType == EConfigType.VMESS ||
                config.configType == EConfigType.VLESS ||
                config.configType == EConfigType.TROJAN ||
                config.configType == EConfigType.SHADOWSOCKS ||
                config.configType == EConfigType.HYSTERIA2
            ) {
                return false
            }
        }

        if (config.configType == EConfigType.TROJAN && config.security.isNullOrBlank()) {
            toast(R.string.server_lab_stream_security)
            return false
        }
        if (!config.xhttpExtra.isNullOrBlank() && JsonUtil.parseString(config.xhttpExtra) == null) {
            toast(R.string.server_lab_xhttp_extra)
            return false
        }
        if (!config.finalMask.isNullOrBlank() && JsonUtil.parseString(config.finalMask) == null) {
            toast(R.string.server_lab_final_mask)
            return false
        }
        if (!config.xdriveExtra.isNullOrBlank() && JsonUtil.parseString(config.xdriveExtra) == null) {
            toast(R.string.server_lab_xdrive_extra)
            return false
        }
        // PattNG: the ECH outbound is an outbound JSON object with a tag of its own, used with echConfigList
        val echOutboundError = when (EchOutbound.validate(config)) {
            null -> null
            EchOutbound.Error.INVALID_JSON -> R.string.server_lab_ech_outbound
            EchOutbound.Error.NEEDS_ECH_CONFIG_LIST -> R.string.toast_ech_outbound_needs_ech_config_list
            EchOutbound.Error.INVALID_TAG -> R.string.toast_ech_outbound_invalid_tag
        }
        if (echOutboundError != null) {
            toast(echOutboundError)
            return false
        }
        // PattNG: TLS settings the Xray-core fork would not apply, or with which it would not connect
        val tlsError = when (TlsSettingsCheck.validate(config)) {
            null -> null
            TlsSettingsCheck.Error.CIPHER_SUITES_NEED_UNSAFE -> R.string.toast_cipher_suites_need_unsafe
            TlsSettingsCheck.Error.CURVE_PREFERENCES_NEED_UNSAFE -> R.string.toast_curve_preferences_need_unsafe
            TlsSettingsCheck.Error.WEBSOCKET_ALPN_NOT_HTTP1 -> R.string.toast_websocket_alpn_http1_only
        }
        if (tlsError != null) {
            localizedContext.toast(tlsError, long = true)
            return false
        }
        return true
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
}
