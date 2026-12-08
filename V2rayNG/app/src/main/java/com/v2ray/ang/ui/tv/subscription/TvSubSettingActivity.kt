package com.v2ray.ang.ui.tv.subscription

import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.vm.SubscriptionUpdateViewModel
import com.v2ray.ang.vm.SubscriptionsViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class TvSubSettingActivity : BaseComponentActivity() {
    private val subscriptions: SubscriptionsViewModel by viewModels { SubscriptionsViewModel.deferredLoadFactory }
    private val updates: SubscriptionUpdateViewModel by viewModels()
    private var listReady by mutableStateOf(false)
    private var reloadJob: Job? = null

    override fun onResume() {
        super.onResume()
        subscriptions.onScreenShown()
        reload()
    }

    /** PattNG: what the list stores while out of sight is told to the main screen, see [SubscriptionsViewModel.onScreenHidden]. */
    override fun onPause() {
        subscriptions.onScreenHidden()
        super.onPause()
    }

    @Composable
    override fun ScreenContent() {
        // PattNG: a change the storage refused is told once, each refusal by its number, so that one set again right
        // after the last was told is told too; the list shows the subscriptions as stored.
        val refusal = subscriptions.refused.collectAsStateWithLifecycle().value
        val failureText = stringResource(R.string.toast_failure)
        LaunchedEffect(refusal) {
            if (refusal != null) {
                toastError(failureText)
                subscriptions.onRefusalShown(refusal)
            }
        }
        val updating by updates.isLoading.collectAsStateWithLifecycle()
        TvSubscriptionList(subscriptions, listReady, updating, ::finish, ::openEditor, ::updateSubscriptions,
            ::getUpdatableSubscriptions, ::setUpdateOption, ::updateSubscriptionsMore)
    }

    private fun reload() {
        reloadJob?.cancel()
        // On return from the editor, wait for the new list before restoring row focus.
        reloadJob = lifecycleScope.launch {
            listReady = false
            subscriptions.reloadInBackground().join()
            listReady = true
        }
    }

    private fun setUpdateOption(setting: String, enabled: Boolean) {
        val updater = updates
        updater.viewModelScope.launch(tvSubscriptionUpdateIo) {
            if (!MmkvManager.encodeSettings(setting, enabled)) {
                LogUtil.e(AppConfig.TAG, "Could not save subscription update option: $setting")
                updater.toastError(R.string.toast_failure)
            }
        }
    }

    /** PattNG: as the list stored them, once what it asked to store before is stored. */
    private suspend fun getUpdatableSubscriptions() = updates.getUpdatableSubscriptions(subscriptions::storedSubscriptions)

    private fun updateSubscriptions(subId: String?) {
        val updater = updates
        val list = subscriptions
        if (!updater.isLoading.value) {
            // PattNG: the update VM shows its progress through onLoadingStateChanged, and reads the list as stored.
            updater.updateSubscriptionsOnly(subId, onLoadingStateChanged = updater::setLoading,
                onUpdated = { list.reloadInBackground() }, storedSubscriptions = list::storedSubscriptions)
        }
    }

    private fun updateSubscriptionsMore(subIds: List<String>) {
        val updater = updates
        updater.viewModelScope.launch(tvSubscriptionUpdateIo) {
            updater.updateSubscriptionsMore(subIds)
        }
    }

    private fun openEditor(subId: String?) {
        startActivity(TvSubEditActivity.createIntent(this, subId))
    }
}
