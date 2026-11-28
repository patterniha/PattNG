package com.v2ray.ang.ui.mobile.compose

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.vm.SubscriptionUpdateOption
import com.v2ray.ang.vm.SubscriptionUpdateOptions
import com.v2ray.ang.vm.SubscriptionUpdateViewModel

@Composable
fun SubscriptionUpdateDialog(
    subId: String? = null,
    updateViewModel: SubscriptionUpdateViewModel = viewModel(),
    onLoadingStateChanged: ((Boolean) -> Unit)? = null,
    onUpdated: () -> Unit = {},
    // PattNG: how the update reads the subscriptions as stored, see SubscriptionUpdateViewModel.updateSubscriptions.
    storedSubscriptions: (suspend () -> List<SubscriptionCache>)? = null,
    onDismiss: () -> Unit
) {
    // PattNG: the options are read off the main thread as the dialog opens, which it shows once they are, and stored so.
    LaunchedEffect(Unit) { updateViewModel.loadUpdateOptions() }
    // PattNG: an option change the storage refused is told once, each refusal by its number; the dialog shows the options
    // as stored.
    val context = LocalContext.current
    val failureText = stringResource(R.string.toast_failure)
    val refusal: Int? = updateViewModel.refused.collectAsStateWithLifecycle().value
    LaunchedEffect(refusal) {
        if (refusal != null) {
            context.toastError(failureText)
            updateViewModel.onRefusalShown(refusal)
        }
    }
    val options: SubscriptionUpdateOptions = updateViewModel.updateOptions.collectAsStateWithLifecycle().value ?: return

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.title_sub_update)) },
        text = {
            Column {
                SettingsSwitchItem(
                    title = stringResource(R.string.title_sub_update),
                    checked = options[SubscriptionUpdateOption.UPDATE],
                    onCheckedChange = { updateViewModel.setUpdateOption(SubscriptionUpdateOption.UPDATE, it) }
                )
                SettingsSwitchItem(
                    title = stringResource(R.string.title_pref_auto_test_after_update_subscription),
                    summary = stringResource(R.string.summary_pref_auto_test_after_update_subscription),
                    checked = options[SubscriptionUpdateOption.TEST_AFTER],
                    onCheckedChange = { updateViewModel.setUpdateOption(SubscriptionUpdateOption.TEST_AFTER, it) }
                )
                SettingsSwitchItem(
                    title = stringResource(R.string.title_pref_auto_remove_invalid_after_test),
                    summary = stringResource(R.string.summary_pref_auto_remove_invalid_after_test),
                    checked = options[SubscriptionUpdateOption.REMOVE_INVALID_AFTER_TEST],
                    enabled = options[SubscriptionUpdateOption.TEST_AFTER],
                    onCheckedChange = { updateViewModel.setUpdateOption(SubscriptionUpdateOption.REMOVE_INVALID_AFTER_TEST, it) }
                )
                SettingsSwitchItem(
                    title = stringResource(R.string.title_pref_auto_sort_after_test),
                    summary = stringResource(R.string.summary_pref_auto_sort_after_test),
                    checked = options[SubscriptionUpdateOption.SORT_AFTER_TEST],
                    enabled = options[SubscriptionUpdateOption.TEST_AFTER],
                    onCheckedChange = { updateViewModel.setUpdateOption(SubscriptionUpdateOption.SORT_AFTER_TEST, it) }
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                updateViewModel.updateSubscriptions(subId, onLoadingStateChanged, onUpdated, storedSubscriptions)
            }) {
                Text(text = stringResource(R.string.action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.action_cancel))
            }
        }
    )
}
