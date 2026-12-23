package com.v2ray.ang.ui.tv.server

import androidx.annotation.ArrayRes
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.CoreOutboundBuilder
import com.v2ray.ang.core.TcpUserTimeoutRule
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.ui.mobile.server.FieldPresets
import com.v2ray.ang.ui.tv.compose.TvDialogButton
import com.v2ray.ang.ui.tv.compose.requestFocusWhenReady
import com.v2ray.ang.ui.tv.settings.TvSettingsListDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val MuxUdp443Policies = listOf("reject", "allow", "skip")

/**
 * PattNG: what the TV editor of a profile holds beside the rest of [TvOutboundDraft]: the settings PattNG adds to a
 * profile, and its mux. They open, and are stored, as on the phone, see ServerUiState there.
 */
internal class TvOutboundPattDraft(initialConfig: ProfileItem) {
    private val configType = initialConfig.configType
    private val defaultTargetStrategy = CoreOutboundBuilder.defaultTargetStrategy(initialConfig)
    val dialMode = TextFieldState(initialConfig.dialMode ?: "")
    val tcpUserTimeout = TextFieldState(initialConfig.tcpUserTimeout?.takeIf { it > 0 }?.toString() ?: "")

    /** The targetStrategy chosen; blank while the profile follows its default, see [shownTargetStrategy]. */
    var targetStrategy by mutableStateOf(initialConfig.targetStrategy.orEmpty())
    val cipherSuites = TextFieldState(initialConfig.cipherSuites ?: "")
    var curvePreferences by mutableStateOf(initialConfig.curvePreferences ?: "")
    var enableSessionResumption by mutableStateOf(initialConfig.enableSessionResumption == true)
    val echOutbound = TextFieldState(initialConfig.echOutbound ?: "")
    var muxEnabled by mutableStateOf(initialConfig.muxEnabled == true)
    val muxMaxInnerConns = TextFieldState(initialConfig.muxMaxInnerConns?.toString() ?: AppConfig.DEFAULT_MUX_MAX_INNER_CONNS)
    val muxMaxReuseTimes = TextFieldState(initialConfig.muxMaxReuseTimes?.toString() ?: "")
    val muxXudpMaxInnerConns = TextFieldState(initialConfig.muxXudpMaxInnerConns?.toString() ?: AppConfig.DEFAULT_MUX_XUDP_MAX_INNER_CONNS)
    val muxXudpMaxReuseTimes = TextFieldState(initialConfig.muxXudpMaxReuseTimes?.toString() ?: "")
    var muxXudpProxyUDP443 by mutableStateOf(initialConfig.muxXudpProxyUDP443?.takeIf { it in MuxUdp443Policies }.orEmpty())

    /** The targetStrategy the screen shows: the one chosen, or the profile's default while none is. */
    val shownTargetStrategy: String get() = targetStrategy.ifBlank { defaultTargetStrategy }

    /** [profile], as [TvOutboundDraft] builds it, with what this holds; its mux where a profile has one of its own. */
    fun addTo(profile: ProfileItem): ProfileItem {
        val built = profile.copy(
            dialMode = dialMode.text.toString().nullIfBlank(),
            // Kept where it does not count, as the dialMode is; the outbound and the link leave it out there.
            tcpUserTimeout = TcpUserTimeoutRule.parse(tcpUserTimeout.text.toString()),
            // The default is stored as none, so that the profile follows it.
            targetStrategy = targetStrategy.takeUnless { it.isBlank() || it == defaultTargetStrategy },
            cipherSuites = cipherSuites.text.toString(),
            curvePreferences = curvePreferences,
            enableSessionResumption = enableSessionResumption,
            echOutbound = echOutbound.text.toString().nullIfBlank()
        )
        if (configType != EConfigType.VMESS && configType != EConfigType.VLESS) return built
        return built.copy(
            muxEnabled = muxEnabled,
            muxMaxInnerConns = muxMaxInnerConns.number(),
            muxXudpMaxInnerConns = muxXudpMaxInnerConns.number(),
            muxXudpProxyUDP443 = muxXudpProxyUDP443,
            muxMaxReuseTimes = muxMaxReuseTimes.number(),
            muxXudpMaxReuseTimes = muxXudpMaxReuseTimes.number()
        )
    }

    private fun TextFieldState.number(): Int? = text.toString().trim().toIntOrNull()

    /** The numbers, which a profile holds as such, losing empty or unfinished ones: the saved state keeps them as typed. */
    private val numbers = mapOf(
        "tcpUserTimeout" to tcpUserTimeout,
        "muxMaxInnerConns" to muxMaxInnerConns,
        "muxMaxReuseTimes" to muxMaxReuseTimes,
        "muxXudpMaxInnerConns" to muxXudpMaxInnerConns,
        "muxXudpMaxReuseTimes" to muxXudpMaxReuseTimes
    )

    fun saved(): Map<String, String> = numbers.mapValues { it.value.text.toString() }

    fun restore(saved: Map<String, Any?>) = numbers.forEach { (name, input) -> input.setTextAndPlaceCursorAtEnd(saved[name] as String) }
}

/** PattNG: the mux of a VMess or VLESS profile. */
@Composable
internal fun TvOutboundFields.MuxFields(patt: TvOutboundPattDraft) {
    Toggle(R.string.server_lab_mux_enabled, patt.muxEnabled) { patt.muxEnabled = it }
    Text(
        stringResource(R.string.server_lab_summary_mux_enabled), Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium
    )
    if (!patt.muxEnabled) return
    Input(R.string.server_lab_mux_max_inner_conns, patt.muxMaxInnerConns, numeric = true)
    Input(R.string.server_lab_mux_max_reuse_times, patt.muxMaxReuseTimes, numeric = true)
    Input(R.string.server_lab_mux_xudp_max_inner_conns, patt.muxXudpMaxInnerConns, numeric = true)
    Input(R.string.server_lab_mux_xudp_max_reuse_times, patt.muxXudpMaxReuseTimes, numeric = true)
    Choice(R.string.server_lab_mux_xudp_proxy_udp443, patt.muxXudpProxyUDP443, MuxUdp443Policies) { patt.muxXudpProxyUDP443 = it }
}

/** PattNG: the finalMask, with the ones to choose from. */
@Composable
internal fun TvOutboundFields.FinalMaskInput(state: TvOutboundDraft) = PresetInput(
    R.string.server_lab_final_mask, state.finalMask, R.string.preset_setting_final_mask,
    R.array.final_mask_preset_names, R.array.final_mask_preset_values, FieldPresets.Match.JSON
)

/** PattNG: the dialMode, and the tcpUserTimeout where the outbound connects over TCP, see [TcpUserTimeoutRule.applies]. */
@Composable
internal fun TvOutboundFields.SockoptFields(state: TvOutboundDraft) {
    PresetInput(
        R.string.server_lab_dial_mode, state.patt.dialMode, R.string.preset_setting_dial_mode,
        R.array.dial_mode_preset_names, R.array.dial_mode_preset_values, FieldPresets.Match.EXACT, multiline = false
    )
    if (TcpUserTimeoutRule.applies(state.configType, state.network, state.streamSecurity, state.alpn)) {
        Input(
            R.string.server_lab_tcp_user_timeout, state.patt.tcpUserTimeout, numeric = true,
            supportingText = stringResource(R.string.server_hint_tcp_user_timeout)
        )
    }
}

/** PattNG: targetStrategy is an option of every Xray outbound, so every protocol offers it. */
@Composable
internal fun TvOutboundFields.TargetStrategyChoice(patt: TvOutboundPattDraft) =
    Choice(R.string.server_lab_target_strategy, patt.shownTargetStrategy, R.array.target_strategy_values) { patt.targetStrategy = it }

/** PattNG: the TLS settings after the alpn; MASQUE over HTTP/3 takes no cipherSuites, see CoreOutboundBuilder.toOutboundMasque. */
@Composable
internal fun TvOutboundFields.TlsFields(state: TvOutboundDraft) {
    if (state.configType != EConfigType.MASQUE || state.alpn == "h2") {
        PresetInput(
            R.string.server_lab_cipher_suites, state.patt.cipherSuites, R.string.preset_setting_cipher_suites,
            R.array.cipher_suites_preset_names, R.array.cipher_suites_preset_values, FieldPresets.Match.NAMES
        )
    }
    Choice(R.string.server_lab_curve_preferences, state.patt.curvePreferences, R.array.curve_preferences) { state.patt.curvePreferences = it }
    Toggle(R.string.server_lab_enable_session_resumption, state.patt.enableSessionResumption) { state.patt.enableSessionResumption = it }
}

/** PattNG: the echConfigList and the ECH outbound that goes with it, see EchOutbound. */
@Composable
internal fun TvOutboundFields.EchFields(state: TvOutboundDraft) {
    Input(R.string.server_lab_ech_config_list, state.echConfigList, multiline = true)
    Input(R.string.server_lab_ech_outbound, state.patt.echOutbound, announceValue = false, multiline = true)
}

/**
 * PattNG: a text field and, under it, a row that lists ready-made values by name, as the arrow of a preset field does on
 * the phone, see PresetFields there: it shows the name of the value the field holds, and a pick, which puts its value in
 * the field, asks first before it takes the place of a value of the user's own. [setting] names what the field sets, and
 * is what the row and its dialogs go by, as a field goes by its label.
 */
@Composable
private fun TvOutboundFields.PresetInput(
    label: Int, input: TextFieldState, setting: Int, @ArrayRes presetNames: Int, @ArrayRes presetValues: Int,
    match: FieldPresets.Match, multiline: Boolean = true
) {
    Input(label, input, multiline = multiline)
    key(setting) {
        val names = stringArrayResource(presetNames).toList()
        val values = stringArrayResource(presetValues).toList()
        val presets = remember(values, match) { FieldPresets(values, match) }
        val text = input.text.toString()
        // Matched off the main thread, as the JSON of a finalMask is parsed for it; a blank field holds the default at once.
        var matched by remember { mutableStateOf<Pair<String, Int>?>(null) }
        LaunchedEffect(presets, text) { matched = text to withContext(Dispatchers.Default) { presets.heldOf(text) } }
        val held = if (text.isBlank()) FieldPresets.DEFAULT else matched?.takeIf { it.first == text }?.second
        // A pick, by index or FieldPresets.DEFAULT, that waits to be let take the place of a value of the user's own.
        var replacing by rememberSaveable { mutableStateOf<Int?>(null) }
        val title = stringResource(R.string.acc_choose_preset, stringResource(setting))
        val defaultName = stringResource(R.string.preset_default)

        fun nameOf(pick: Int?) = if (pick == FieldPresets.DEFAULT) defaultName else pick?.let(names::getOrNull).orEmpty()

        fun close() {
            replacing = null
            dialog = null
            restore = setting
        }

        fun put(pick: Int) {
            presets.textOf(pick)?.let { input.setTextAndPlaceCursorAtEnd(it) }
            close()
        }

        Action(setting, nameOf(held), title) { dialog = setting }
        if (dialog == setting) {
            val pick = replacing
            if (pick == null) {
                val options = listOf(defaultName to FieldPresets.DEFAULT) + names.mapIndexed { index, name -> name to index }
                TvSettingsListDialog(title, options.map { (name, value) -> name to value.toString() }, held?.toString(), ::close) {
                    val chosen = it.toInt()
                    if (FieldPresets.asksBeforeReplacing(text, held)) replacing = chosen else put(chosen)
                }
            } else {
                PresetReplaceDialog(stringResource(setting), nameOf(pick), { put(pick) }, ::close)
            }
        }
    }
}

/** PattNG: whether [preset] may take the place of a value of the user's own for [setting]. */
@Composable
private fun PresetReplaceDialog(setting: String, preset: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val cancel = remember { FocusRequester() }
    LaunchedEffect(cancel) { requestFocusWhenReady(cancel) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.preset_replace_title, setting)) },
        text = { Text(stringResource(R.string.preset_replace_message, setting, preset)) },
        confirmButton = { TvDialogButton(stringResource(R.string.preset_action_replace), onConfirm) },
        dismissButton = { TvDialogButton(stringResource(R.string.action_cancel), onDismiss, focusRequester = cancel) },
        containerColor = MaterialTheme.colorScheme.surface
    )
}
