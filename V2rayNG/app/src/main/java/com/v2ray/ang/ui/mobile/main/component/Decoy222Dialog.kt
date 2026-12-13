package com.v2ray.ang.ui.mobile.main.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.CoreOutboundBuilder

/**
 * PattNG: the global Decoy222 setting, as the M chip of the top bar opens it: the switch and the decoy SNI. [decoy] is
 * what is stored; [onConfirm] gets the setting and a decoy the core takes, see [CoreOutboundBuilder.decoy222SniOrNull].
 * OK waits for a valid decoy while the switch is on.
 */
@Composable
fun Decoy222Dialog(
    enabled: Boolean,
    decoy: String,
    onConfirm: (enabled: Boolean, decoy: String) -> Unit,
    onDismiss: () -> Unit
) {
    var on by rememberSaveable { mutableStateOf(enabled) }
    var draft by rememberSaveable { mutableStateOf(decoy.ifBlank { AppConfig.DEFAULT_DECOY222_SNI }) }
    val valid = CoreOutboundBuilder.decoy222SniOrNull(draft)
    val showError = on && valid == null
    val confirm = {
        // off with an invalid draft: what is stored stays
        onConfirm(on, valid ?: decoy)
        onDismiss()
    }
    val secondary = MaterialTheme.colorScheme.secondary

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.title_decoy222_settings)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(value = on, role = Role.Switch, onValueChange = { on = it }),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.title_pref_decoy222_enabled),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Switch(
                        checked = on,
                        onCheckedChange = null,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                            checkedTrackColor = secondary
                        )
                    )
                }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = on,
                    label = { Text(stringResource(R.string.title_pref_decoy222_sni)) },
                    placeholder = { Text(AppConfig.DEFAULT_DECOY222_SNI) },
                    isError = showError,
                    supportingText = if (showError) {
                        { Text(stringResource(R.string.error_decoy222_sni)) }
                    } else null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                        autoCorrectEnabled = false
                    ),
                    keyboardActions = KeyboardActions(onDone = { if (!showError) confirm() }),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        cursorColor = secondary,
                        selectionColors = TextSelectionColors(
                            handleColor = secondary,
                            backgroundColor = secondary.copy(alpha = 0.4f)
                        )
                    )
                )
            }
        },
        confirmButton = {
            TextButton(onClick = confirm, enabled = !showError) { Text(stringResource(R.string.action_ok)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
        containerColor = MaterialTheme.colorScheme.surface
    )
}
