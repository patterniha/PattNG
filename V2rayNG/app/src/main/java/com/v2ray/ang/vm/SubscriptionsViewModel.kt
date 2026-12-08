package com.v2ray.ang.vm

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.extension.moveItem
import com.v2ray.ang.util.QRCodeDecoder
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

class SubscriptionsViewModel(
    application: Application,
    private val source: SubscriptionListSource,
) : BaseViewModel(application) {

    companion object {
        /** PattNG: the list over the stored subscriptions; it reads them when the screen asks, see [reloadInBackground]. */
        internal val deferredLoadFactory = viewModelFactory {
            initializer { SubscriptionsViewModel(checkNotNull(this[APPLICATION_KEY]), SubEditRepository()) }
        }
    }

    private var qrCodeJob: Job? = null
    private val _qrCode = MutableStateFlow<Bitmap?>(null)
    internal val qrCode = _qrCode.asStateFlow()
    private val subscriptions: MutableList<SubscriptionCache> = mutableListOf()

    private val _subsFlow = MutableStateFlow(subscriptions.toList())
    val subsFlow: StateFlow<List<SubscriptionCache>> = _subsFlow.asStateFlow()

    /** PattNG: whether a delete is confirmed first, as the settings have it, read with the subscriptions, see [reload]. */
    private val _confirmRemove = MutableStateFlow(false)
    val confirmRemove: StateFlow<Boolean> = _confirmRemove.asStateFlow()

    /**
     * PattNG: a change the list asked for that the storage refused, still to be told once, by a number of its own, so that
     * a refusal set again right after the last one was told is told too; null when none, see [onRefusalShown]. The list
     * shows the subscriptions as stored by then.
     */
    private val _refused = MutableStateFlow<Int?>(null)
    val refused: StateFlow<Int?> = _refused.asStateFlow()

    /** PattNG: the number the last refusal got, see [refused]. */
    private val refusals = AtomicInteger()

    /** PattNG: the reads and writes of the stored subscriptions, off the main thread, one at a time, in the order asked for. */
    private val storage = Mutex()

    /** PattNG: the reading of the subscriptions the screen asked for last, see [reload]. */
    private var reloadJob: Job? = null

    /** PattNG: how many changes the list has asked for, so that a reading one of them overtook is not shown, see [reload]. */
    private var changes = 0

    /** PattNG: the writes asked for and not done yet, counted on the main thread, see [store]. */
    private var pendingWrites = 0

    /** PattNG: whether the screen is out of sight, see [onScreenHidden]. */
    private var hidden = false

    /** PattNG: whether a delete or a move stored while the screen was out of sight is still to be told, see [store]. */
    private var groupsChangedWhileHidden = false

    fun getAll(): List<SubscriptionCache> = subscriptions.toList()

    /** Reads the subscriptions anew and shows them, see [reloadInBackground]. */
    fun reload() {
        reloadInBackground()
    }

    /**
     * Reads the subscriptions anew and shows them. Gives the reading, done once they are shown or a later reading
     * replaced it. PattNG: off the main thread, once what the list asked to store before is stored, with whether a delete
     * is confirmed first; a reload a later one replaces stops. A change asked for while it runs is shown, and stored
     * after this reading: the list is read again once it is, rather than this reading shown.
     */
    internal fun reloadInBackground(): Job {
        reloadJob?.cancel()
        var asked = changes
        return viewModelScope.launch {
            var read = storage.withLock { source.loadSubscriptions() to source.confirmsRemove() }
            // The writes of the changes asked for meanwhile wait for the storage, and have it before the next reading.
            while (changes != asked) {
                asked = changes
                read = storage.withLock { source.loadSubscriptions() to source.confirmsRemove() }
            }
            val (loaded, confirm) = read
            _confirmRemove.value = confirm
            subscriptions.clear()
            subscriptions.addAll(loaded)
            _subsFlow.value = subscriptions.toList()
        }.also { reloadJob = it }
    }

    /** As [removeInBackground]; whether the list showed the subscription. */
    fun remove(subId: String): Boolean {
        if (subscriptions.none { it.guid == subId }) return false
        removeInBackground(subId)
        return true
    }

    /**
     * Deletes the subscription [subId] names, with its profiles: shown gone at once, and stored so, by its key, even when
     * the screen closes right after; the write, done once it is stored. PattNG: a delete the storage refused is told,
     * see [refused], and the write is done once the subscriptions are read anew.
     */
    internal fun removeInBackground(subId: String): Job {
        if (!subscriptions.removeAll { it.guid == subId }) return Job().apply { complete() }
        changes++
        _subsFlow.value = subscriptions.toList()
        return store(changesGroups = true) { source.deleteSubscription(subId) }
    }

    /**
     * Turns the subscription [subId] names on or off: shown at once, and stored so, by its key, on the subscription as
     * stored then, so that what an update wrote meanwhile, as its update time, stays. PattNG: a change the storage
     * refused is told, see [refused].
     */
    fun setEnabled(subId: String, enabled: Boolean) {
        val index = subscriptions.indexOfFirst { it.guid == subId }
        if (index < 0) return
        changes++
        val shown = subscriptions[index]
        subscriptions[index] = shown.copy(subscription = shown.subscription.copy(enabled = enabled))
        _subsFlow.value = subscriptions.toList()
        store(changesGroups = false) { source.setSubscriptionEnabled(subId, enabled) }
    }

    internal fun shareQRCode(url: String) {
        dismissQRCode()
        qrCodeJob = viewModelScope.launch {
            val bitmap = withContext(Dispatchers.Default) { QRCodeDecoder.createQRCode(url) }
            if (bitmap == null) toastError(R.string.toast_failure)
            _qrCode.value = bitmap
        }
    }

    fun shareClipboard(url: String) {
        Utils.setClipboard(app, url)
        toastSuccess(R.string.toast_success)
    }

    internal fun dismissQRCode() {
        qrCodeJob?.cancel()
        qrCodeJob = null
        _qrCode.value = null
    }

    /**
     * Shows the subscription [fromId] names where the one [toId] names stands, and stores it there by their keys as well,
     * so that a subscription another writer listed meanwhile, as an import, is not written out of the list. PattNG: a
     * move the storage refused is told, see [refused].
     */
    internal fun moveById(fromId: String, toId: String) {
        if (!subscriptions.moveItem(subscriptions.indexOfFirst { it.guid == fromId }, subscriptions.indexOfFirst { it.guid == toId })) return
        changes++
        _subsFlow.value = subscriptions.toList()
        store(changesGroups = true) { source.moveSubscription(fromId, toId) }
    }

    /** PattNG: the refusal numbered [refusal] is told, see [refused]; a later one stays to be told. */
    fun onRefusalShown(refusal: Int) {
        _refused.update { if (it == refusal) null else it }
    }

    /**
     * PattNG: the screen goes out of sight, as when it closes, whoever closes it. The main screen sets its groups up again
     * when the list returns to it, on what the list stored by then; of a delete or a move stored while the list is out
     * of sight, it is told once the last write is done, see [SubscriptionListSource.announceGroupsChanged].
     */
    fun onScreenHidden() {
        hidden = true
    }

    /** PattNG: the screen is in sight again: what it stores now, its return to the main screen reports. */
    fun onScreenShown() {
        hidden = false
    }

    /**
     * PattNG: runs [write] in its turn, to its end even when the screen is gone by then, which a change shown is owed. A
     * write the storage refused is told, and the subscriptions are read anew, for the list to show them as stored. A
     * write that [changesGroups], stored while the screen is out of sight, is told to the main screen once the last
     * write is done, see [onScreenHidden]. Gives the write, done once it is stored, or refused and the subscriptions read
     * anew.
     */
    private fun store(changesGroups: Boolean, write: suspend () -> Boolean): Job {
        pendingWrites++
        return viewModelScope.launch {
            val taken = withContext(NonCancellable) {
                storage.withLock { write() }.also { taken ->
                    pendingWrites--
                    if (taken && changesGroups && hidden) groupsChangedWhileHidden = true
                    if (pendingWrites == 0 && groupsChangedWhileHidden) {
                        groupsChangedWhileHidden = false
                        source.announceGroupsChanged()
                    }
                }
            }
            if (!taken) {
                _refused.value = refusals.incrementAndGet()
                reloadInBackground().join()
            }
        }
    }

    /**
     * PattNG: the subscriptions as stored once what the list asked to store before is, read off the main thread, for an
     * update the list starts and for the update dialog to read, see [SubscriptionUpdateViewModel.updateSubscriptionsOnly]
     * and [SubscriptionUpdateViewModel.loadUpdatableSubscriptions].
     */
    suspend fun storedSubscriptions(): List<SubscriptionCache> = storage.withLock { source.loadSubscriptions() }

    fun updateSubscriptionsOnly(subId: String? = null) {
        SubscriptionUpdateViewModel(app).updateSubscriptionsOnly(
            subId = subId,
            onLoadingStateChanged = { loading -> setLoading(loading) },
            onUpdated = { reload() },
            storedSubscriptions = ::storedSubscriptions
        )
    }
}
