package com.v2ray.ang.ui.mobile

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.R
import com.v2ray.ang.core.ArmanCoreManager
import com.v2ray.ang.ui.mobile.compose.SettingsListItem
import com.v2ray.ang.ui.mobile.compose.SettingsMenuItem
import com.v2ray.ang.ui.mobile.compose.SettingsSwitchItem
import kotlinx.coroutines.launch

/**
 * Settings section for Firefox VPN: off, Firefox only (Mozilla's exit
 * IP), or the chain (the selected config reached through Mozilla, so
 * the exit IP is the config's). This screen borrows the core only
 * transiently for the country list, its ping test, sign-in or a
 * connection test, and releases it when that flow ends; the daemon
 * service owns it for the actual session.
 */
@Composable
fun ArmanSettingsSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val armanState by ArmanCoreManager.state.collectAsStateWithLifecycle()
    var enabled by remember { mutableStateOf(ArmanCoreManager.isEnabled()) }
    var mode by remember { mutableStateOf(ArmanCoreManager.chosenMode()) }
    var country by remember { mutableStateOf(ArmanCoreManager.country()) }
    var busy by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var actionMessage by remember { mutableStateOf<String?>(null) }
    var showCountries by remember { mutableStateOf(false) }
    var locations by remember { mutableStateOf<List<ArmanCoreManager.Location>>(emptyList()) }
    var locationsThroughWarp by remember { mutableStateOf(false) }
    var loadingCountries by remember { mutableStateOf(false) }
    var pingingCountries by remember { mutableStateOf(false) }

    val statusText = when {
        !armanState.error.isNullOrEmpty() ->
            stringResource(R.string.arman_status_error, armanState.error.orEmpty())
        armanState.connected && !armanState.exitCountry.isNullOrEmpty() ->
            stringResource(R.string.arman_status_connected_country, armanState.exitCountry.orEmpty())
        armanState.connected -> stringResource(R.string.arman_status_connected)
        armanState.running -> stringResource(R.string.arman_status_running)
        else -> stringResource(R.string.arman_status_stopped)
    }

    SettingsSwitchItem(
        title = stringResource(R.string.title_arman_settings),
        checked = enabled,
        onCheckedChange = {
            enabled = it
            ArmanCoreManager.setEnabled(it)
        }
    )

    SettingsListItem(
        title = stringResource(R.string.arman_mode_title),
        entries = listOf(
            stringResource(R.string.arman_mode_firefox),
            stringResource(R.string.arman_mode_chain),
        ),
        values = listOf(
            ArmanCoreManager.Mode.FIREFOX.name,
            ArmanCoreManager.Mode.CHAIN.name,
        ),
        selectedValue = mode.name,
        onSelected = { value ->
            mode = ArmanCoreManager.Mode.entries.firstOrNull { it.name == value }
                ?: ArmanCoreManager.Mode.CHAIN
            // Picking a mode turns the feature on in that mode.
            ArmanCoreManager.setMode(mode)
            enabled = true
        }
    )

    val countryLabel = when (country) {
        "fastest" -> stringResource(R.string.arman_country_fastest)
        "" -> stringResource(R.string.arman_country_recommended)
        // Mozilla's locations are countries; the name is already the
        // clean country name, with no city repeated beside it.
        else -> locations.firstOrNull { it.code.equals(country, ignoreCase = true) }
            ?.name?.takeIf { it.isNotBlank() }
            ?: country
    }
    SettingsMenuItem(
        title = stringResource(R.string.arman_country_title),
        subtitle = countryLabel,
        onClick = {
            if (!busy && !loadingCountries) {
                showCountries = true
                loadingCountries = true
                actionError = null
                scope.launch {
                    try {
                        val result = ArmanCoreManager.fetchLocations(context.applicationContext)
                        result.onSuccess {
                            locations = it.locations
                            locationsThroughWarp = it.throughWarp
                        }.onFailure { error ->
                            actionError = error.message ?: error.javaClass.simpleName
                        }
                    } finally {
                        loadingCountries = false
                    }
                }
            }
        }
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodyMedium,
            color = if (armanState.error.isNullOrEmpty()) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.error
            }
        )
        if (enabled && mode == ArmanCoreManager.Mode.FIREFOX) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.arman_firefox_only_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!actionMessage.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = actionMessage.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!actionError.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = actionError.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }

    SettingsMenuItem(
        title = stringResource(R.string.arman_sign_in),
        onClick = {
            context.startActivity(Intent(context, ArmanSignInActivity::class.java))
        }
    )
    val testSucceededMessage = stringResource(R.string.arman_test_succeeded)
    SettingsMenuItem(
        title = stringResource(R.string.arman_connect),
        onClick = {
            if (!busy) {
                busy = true
                actionError = null
                actionMessage = null
                scope.launch {
                    try {
                        val result = ArmanCoreManager.connect(
                            context.applicationContext,
                            ArmanCoreManager.Owner.UI_SETTINGS_TEST,
                        )
                        result.exceptionOrNull()?.let { error ->
                            actionError = error.message ?: error.javaClass.simpleName
                        }
                        if (result.isSuccess) {
                            actionMessage = testSucceededMessage
                        }
                    } finally {
                        ArmanCoreManager.release(ArmanCoreManager.Owner.UI_SETTINGS_TEST)
                        busy = false
                    }
                }
            }
        }
    )

    if (showCountries) {
        val fastestPing = locations.mapNotNull { it.pingMs }.minOrNull()
        AlertDialog(
            onDismissRequest = { if (!pingingCountries) showCountries = false },
            title = { Text(stringResource(R.string.arman_country_title)) },
            text = {
                Column {
                    if (loadingCountries) {
                        Text(stringResource(R.string.arman_country_loading))
                    } else if (locations.isEmpty()) {
                        Text(stringResource(R.string.arman_country_empty))
                    }
                    LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                        item {
                            CountryRow(
                                label = stringResource(R.string.arman_country_fastest),
                                pingText = null,
                                selected = country == "fastest",
                                highlighted = false,
                            ) {
                                country = "fastest"
                                ArmanCoreManager.setCountry(country)
                                showCountries = false
                            }
                        }
                        item {
                            CountryRow(
                                label = stringResource(R.string.arman_country_recommended),
                                pingText = null,
                                selected = country.isEmpty(),
                                highlighted = false,
                            ) {
                                country = ""
                                ArmanCoreManager.setCountry(country)
                                showCountries = false
                            }
                        }
                        items(locations, key = { it.code }) { location ->
                            val label = location.name.ifBlank { location.code }
                            CountryRow(
                                label = label,
                                pingText = when {
                                    location.pingMs != null ->
                                        stringResource(R.string.arman_country_ping_ms, location.pingMs.toInt())
                                    location.pingError != null ->
                                        stringResource(R.string.arman_country_ping_failed)
                                    else -> null
                                },
                                selected = country.equals(location.code, ignoreCase = true),
                                highlighted = location.pingMs != null && location.pingMs == fastestPing,
                            ) {
                                country = location.code
                                ArmanCoreManager.setCountry(country)
                                showCountries = false
                            }
                        }
                    }
                    if (locationsThroughWarp) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.arman_country_ping_warp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (pingingCountries) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(stringResource(R.string.arman_country_pinging))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !pingingCountries && !loadingCountries,
                    onClick = {
                        pingingCountries = true
                        actionError = null
                        scope.launch {
                            try {
                                val result = ArmanCoreManager.pingLocations(context.applicationContext)
                                result.onSuccess {
                                    locations = it.locations
                                    locationsThroughWarp = it.throughWarp
                                }.onFailure { error ->
                                    actionError = error.message ?: error.javaClass.simpleName
                                }
                            } finally {
                                pingingCountries = false
                            }
                        }
                    }
                ) {
                    Text(stringResource(R.string.arman_country_ping_test))
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !pingingCountries,
                    onClick = { showCountries = false }
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun CountryRow(
    label: String,
    pingText: String?,
    selected: Boolean,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = if (highlighted) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurface
            }
        )
        if (!pingText.isNullOrEmpty()) {
            Text(
                text = pingText,
                style = MaterialTheme.typography.bodyMedium,
                color = if (highlighted) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}
