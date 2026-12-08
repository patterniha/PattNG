package com.v2ray.ang.vm

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.SubscriptionUpdateMessage
import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * PattNG: the updates of the subscriptions the main screen and the subscription list start, and the options and the
 * subscriptions of the update in the background, which the update dialog shows, see SubscriptionUpdateDialog: read and
 * stored off the main thread, through [source].
 */
class SubscriptionUpdateViewModel(
    application: Application,
    private val source: SubscriptionListSource,
) : BaseViewModel(application) {

    /** PattNG: on the stored subscriptions and options, as viewModel() and the screens make one. */
    constructor(application: Application) : this(application, SubEditRepository())

    /** PattNG: the options of an update of the subscriptions, read off the main thread, see [loadUpdateOptions]; null until then. */
    private val _updateOptions = MutableStateFlow<SubscriptionUpdateOptions?>(null)
    val updateOptions: StateFlow<SubscriptionUpdateOptions?> = _updateOptions.asStateFlow()

    /**
     * PattNG: the subscriptions an update in the background can take, read off the main thread, see
     * [loadUpdatableSubscriptions]; null until then.
     */
    private val _updatableSubscriptions = MutableStateFlow<List<SubscriptionCache>?>(null)
    val updatableSubscriptions: StateFlow<List<SubscriptionCache>?> = _updatableSubscriptions.asStateFlow()

    /** PattNG: the reads and writes of the update options, off the main thread, one at a time, in the order asked for. */
    private val optionsStorage = Mutex()

    /** PattNG: how many option changes the dialog has asked for, so that a reading one of them overtook is not shown. */
    private var optionChanges = 0

    /**
     * PattNG: an option change the storage refused, still to be told once, by a number of its own, so that a refusal set
     * again right after the last one was told is told too; null when none, see [onRefusalShown]. The dialog shows the
     * options as stored by then.
     */
    private val _refused = MutableStateFlow<Int?>(null)
    val refused: StateFlow<Int?> = _refused.asStateFlow()

    /** PattNG: the number the last refusal got, see [refused]. */
    private val refusals = AtomicInteger()

    /** PattNG: the updates run here, which the screen shows its progress line for, see [showingProgress]. */
    private var updatesRunning = 0

    /**
     * PattNG: reads the options of an update off the main thread, once what the dialog asked to store of them before is
     * stored, and shows them, see [updateOptions]; a reading an option change overtook is not shown, but done again.
     */
    fun loadUpdateOptions() {
        val asked = optionChanges
        viewModelScope.launch {
            val loaded = optionsStorage.withLock { source.loadUpdateOptions() }
            if (optionChanges != asked) {
                loadUpdateOptions()
                return@launch
            }
            _updateOptions.value = loaded
        }
    }

    /**
     * The subscriptions an update in the background can take: those that are on and have a URL. PattNG: read off the
     * main thread and shown, see [updatableSubscriptions], as [storedSubscriptions] reads them, the list's once what it
     * asked to store before is stored, else as [source] reads them.
     */
    fun loadUpdatableSubscriptions(storedSubscriptions: (suspend () -> List<SubscriptionCache>)? = null) {
        viewModelScope.launch {
            _updatableSubscriptions.value = getUpdatableSubscriptions(storedSubscriptions)
        }
    }

    /**
     * The subscriptions an update in the background can take: those that are on and have a URL. PattNG: read off the
     * main thread, as [storedSubscriptions] reads them, the list's once what it asked to store before is stored, else as
     * [source] reads them.
     */
    suspend fun getUpdatableSubscriptions(storedSubscriptions: (suspend () -> List<SubscriptionCache>)? = null): List<SubscriptionCache> =
        (storedSubscriptions ?: source::loadSubscriptions)()
            .filter { it.subscription.enabled && it.subscription.url.isNotEmpty() }

    /**
     * PattNG: turns the update option [option] on or off, as [value] says: shown at once, and stored so, in its turn,
     * even when the screen closes right after; a change the storage refused is told, see [refused], and the options
     * are read anew.
     */
    fun setUpdateOption(option: SubscriptionUpdateOption, value: Boolean) {
        val shown = _updateOptions.value ?: return
        optionChanges++
        _updateOptions.value = shown.with(option, value)
        viewModelScope.launch {
            val taken = withContext(NonCancellable) { optionsStorage.withLock { source.saveUpdateOption(option, value) } }
            if (!taken) {
                _refused.value = refusals.incrementAndGet()
                loadUpdateOptions()
            }
        }
    }

    /** PattNG: the refusal numbered [refusal] is told, see [refused]; a later one stays to be told. */
    fun onRefusalShown(refusal: Int) {
        _refused.update { if (it == refusal) null else it }
    }

    /**
     * PattNG: the update options as stored once what the dialog asked to store of them is, read off the main thread:
     * those the update service reads, which the options shown differ from while a change is stored, or after one was
     * refused.
     */
    suspend fun storedUpdateOptions(): SubscriptionUpdateOptions = optionsStorage.withLock { source.loadUpdateOptions() }

    /**
     * Updates the subscription of [subId] at once, as its refresh button asks, or all of them when null, without tests;
     * [onLoadingStateChanged] shows the progress of one run here, and [onUpdated] follows an update. PattNG: the
     * subscriptions as [storedSubscriptions] reads them, the list's once what it asked to store before is stored, else as
     * [source] reads them. The update ends even when the screen closes meanwhile.
     */
    fun updateSubscriptionsOnly(
        subId: String? = null,
        onLoadingStateChanged: ((Boolean) -> Unit)? = null,
        onUpdated: (() -> Unit)? = null,
        storedSubscriptions: (suspend () -> List<SubscriptionCache>)? = null,
    ) {
        val stored = storedSubscriptions ?: source::loadSubscriptions
        viewModelScope.launch {
            try {
                val result = withContext(NonCancellable) {
                    showingProgress(onLoadingStateChanged) {
                        withContext(Dispatchers.IO) {
                            updateConfigs(subId, stored).also {
                                // PattNG: the main screen reloads the configs. Sent from here, the message also goes out
                                // when the screen closes before the update ends.
                                if (it.configCount > 0) MessageHelper.sendMsg2UI(app, AppConfig.MSG_SERVERS_CHANGED, "")
                            }
                        }
                    }
                }

                when {
                    result.successCount + result.failureCount + result.skipCount == 0 ->
                        toast(R.string.title_update_subscription_no_subscription)

                    result.successCount > 0 && result.failureCount + result.skipCount == 0 ->
                        toast(
                            getQuantityString(
                                R.plurals.title_update_config_count,
                                result.configCount,
                                result.configCount,
                            )
                        )

                    else ->
                        toast(
                            getString(
                                R.string.title_update_subscription_result,
                                result.configCount,
                                result.successCount,
                                result.failureCount,
                                result.skipCount
                            )
                        )
                }
                onUpdated?.invoke()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Subscription update failed", e)
                toastError(R.string.toast_failure)
            }
        }
    }

    /**
     * Has the update service update, then test, the subscriptions of [subIds] in the background, as the update options
     * say; [onUpdated] follows its start. PattNG: once what the dialog asked to store of the options is stored, since
     * the service reads them; the start goes out even when the screen closes meanwhile, and a start the system refused,
     * as from the background, is told rather than said to run.
     */
    fun updateSubscriptionsMore(
        subIds: List<String>? = null,
        onUpdated: (() -> Unit)? = null
    ) {
        if (subIds.isNullOrEmpty()) {
            onUpdated?.invoke()
            return
        }

        viewModelScope.launch {
            val started = withContext(NonCancellable) {
                storedUpdateOptions()
                startUpdateWithTests(subIds)
            }
            if (started) onUpdated?.invoke()
        }
    }

    /**
     * PattNG: runs [work] while the screen shows its progress line, see [onLoadingStateChanged], counted, so that an
     * update ending, or a start that shows none, does not hide the line of another that runs.
     */
    private suspend fun <T> showingProgress(onLoadingStateChanged: ((Boolean) -> Unit)?, work: suspend () -> T): T {
        if (updatesRunning++ == 0) onLoadingStateChanged?.invoke(true)
        try {
            return work()
        } finally {
            if (--updatesRunning == 0) onLoadingStateChanged?.invoke(false)
        }
    }

    /**
     * The configs of the subscription of [subId] updated, or of all the subscriptions when null. PattNG: the one
     * subscription as [stored] reads it.
     */
    private suspend fun updateConfigs(subId: String?, stored: suspend () -> List<SubscriptionCache>): SubscriptionUpdateResult =
        if (subId == null) {
            AngConfigManager.updateConfigViaSubAll()
        } else {
            stored().find { it.guid == subId }
                ?.let { AngConfigManager.updateConfigViaSub(it) }
                ?: SubscriptionUpdateResult()
        }

    /**
     * Has the update service update, then test, the subscriptions of [subIds] in the background; whether it started.
     * PattNG: a start the system refused, as from the background, is told rather than said to run.
     */
    private fun startUpdateWithTests(subIds: List<String>): Boolean {
        SettingsChangeManager.makeSetupGroupTab()
        if (!MessageHelper.sendMsg2SubscriptionService(app, SubscriptionUpdateMessage(AppConfig.MSG_SUB_UPDATE_START, false, subIds))) {
            toastError(R.string.toast_failure)
            return false
        }

        toast(R.string.subscription_updater_job_tips)
        return true
    }
}
