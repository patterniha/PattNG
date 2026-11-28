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
 * PattNG: the update of the subscriptions the update dialog of the main screen and of the subscription list starts, see
 * SubscriptionUpdateDialog: its options are read and stored off the main thread, through [source], and an update goes
 * by them as stored.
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
     * those an update reads, which the options shown differ from while a change is stored, or after one was refused.
     */
    suspend fun storedUpdateOptions(): SubscriptionUpdateOptions = optionsStorage.withLock { source.loadUpdateOptions() }

    /**
     * Updates the subscriptions as their options say, see [SubscriptionUpdateOptions.kind]: the one of [subId] alone
     * when given, as its refresh button asks, else all of them; [onLoadingStateChanged] shows the progress of one run
     * here, and [onUpdated] follows an update. PattNG: by the options as stored, see [storedUpdateOptions], since the
     * update reads them too; the subscriptions as [storedSubscriptions] reads them, the list's once what it asked to
     * store before is stored, else as [source] reads them. The update chosen starts, and one run here ends, even when the
     * screen closes meanwhile, as one started at once did before.
     */
    fun updateSubscriptions(
        subId: String? = null,
        onLoadingStateChanged: ((Boolean) -> Unit)? = null,
        onUpdated: (() -> Unit)? = null,
        storedSubscriptions: (suspend () -> List<SubscriptionCache>)? = null,
    ) {
        val stored = storedSubscriptions ?: source::loadSubscriptions
        viewModelScope.launch {
            try {
                val result = withContext(NonCancellable) {
                    when (storedUpdateOptions().kind) {
                        // If auto test is enabled, trigger background service for long-running task
                        SubscriptionUpdateKind.WITH_TESTS -> {
                            if (startUpdateWithTests(subId, stored)) onUpdated?.invoke()
                            null
                        }
                        // Perform local update with UI loading state
                        SubscriptionUpdateKind.ONLY -> showingProgress(onLoadingStateChanged) {
                            withContext(Dispatchers.IO) {
                                updateConfigs(subId, stored).also {
                                    // The main screen reloads the configs. Sent from here, the message also goes out when
                                    // the screen closes before the update ends.
                                    if (it.configCount > 0) MessageHelper.sendMsg2UI(app, AppConfig.MSG_SERVERS_CHANGED, "")
                                }
                            }
                        }
                    }
                } ?: return@launch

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
     * Has the update service update, then test, the subscription of [subId], or else the subscriptions that are on and
     * have a URL, as [stored] reads them, in the background; whether it started. PattNG: a start the system refused, as
     * from the background, is told rather than said to run.
     */
    private suspend fun startUpdateWithTests(subId: String?, stored: suspend () -> List<SubscriptionCache>): Boolean {
        SettingsChangeManager.makeSetupGroupTab()
        // PattNG: read off the main thread.
        val subIds = if (subId != null) {
            listOf(subId)
        } else {
            stored()
                .filter { it.subscription.enabled && it.subscription.url.isNotEmpty() }
                .map { it.guid }
        }

        if (subIds.isNotEmpty() &&
            !MessageHelper.sendMsg2SubscriptionService(app, SubscriptionUpdateMessage(AppConfig.MSG_SUB_UPDATE_START, false, subIds))
        ) {
            toastError(R.string.toast_failure)
            return false
        }

        toast(R.string.subscription_updater_job_tips)
        return true
    }
}
