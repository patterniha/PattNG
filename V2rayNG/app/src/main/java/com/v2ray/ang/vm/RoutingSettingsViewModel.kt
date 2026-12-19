package com.v2ray.ang.vm

import android.app.Application
import android.webkit.URLUtil
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.enums.RoutingType
import com.v2ray.ang.extension.moveItem
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class RoutingSettingsViewModel(
    application: Application,
    private val source: RoutingSettingsSource,
) : BaseViewModel(application) {
    private val rulesets: MutableList<RulesetItem> = mutableListOf()

    private val _rulesetsFlow = MutableStateFlow<List<RulesetItem>>(emptyList())
    val rulesetsFlow: StateFlow<List<RulesetItem>> = _rulesetsFlow.asStateFlow()

    /** PattNG: the reading of the rules the screen asked for last, see [reload]. */
    private var reloadJob: Job? = null

    // PattNG: read when the screen first shows it, not as the view model is made, which a test does without the app's
    // resources and storage.
    private val _domainStrategy by lazy { MutableStateFlow(loadDomainStrategy()) }
    val domainStrategy: StateFlow<String> by lazy { _domainStrategy.asStateFlow() }

    private fun loadDomainStrategy(): String {
        val strategies = localizedContext.resources.getStringArray(R.array.routing_domain_strategy)
        return MmkvManager.decodeSettingsString(AppConfig.PREF_ROUTING_DOMAIN_STRATEGY) ?: strategies.first()
    }

    fun setDomainStrategy(value: String) {
        MmkvManager.encodeSettings(AppConfig.PREF_ROUTING_DOMAIN_STRATEGY, value)
        _domainStrategy.value = value
    }

    fun getAll(): List<RulesetItem> = rulesets.toList()

    /**
     * Reads the rules anew and shows them. PattNG: off the main thread, see [RoutingSettingsSource.loadRules]: one
     * without an id, or repeating another's, as the copy of a locked rule an import stored before it was left out, is
     * put right first, for the list, keyed by them, to show. A reload a later one replaces stops.
     */
    fun reload() {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            val loaded = storage.withLock { source.loadRules() }
            rulesets.clear()
            rulesets.addAll(loaded)
            _rulesetsFlow.value = rulesets.toList()
        }
    }

    /**
     * Shows [item] in place of the rule of its id and stores it so. PattNG: by the id, as a position the screen took from
     * the list it showed may have moved by now; not while the rules are read anew, which would show what was read in its
     * place, nor while an import runs; stored even when the screen closes right after.
     */
    fun update(item: RulesetItem) {
        val index = rulesets.indexOfFirst { it.id == item.id }
        if (isLoading.value || isReloading || index < 0) return
        rulesets[index] = item
        _rulesetsFlow.value = rulesets.toList()
        store { source.updateRule(item) }
    }

    /**
     * Shows the rule of [fromId] where the rule of [toId] stands and stores it there, by their ids as well, so that a
     * change another made to the stored list meanwhile, as an import, is not written over. PattNG: not while the rules
     * are read anew, nor while an import runs; stored even when the screen closes right after.
     */
    fun move(fromId: String, toId: String) {
        if (isLoading.value || isReloading || !rulesets.moveItem(rulesets.indexOfFirst { it.id == fromId }, rulesets.indexOfFirst { it.id == toId })) return
        _rulesetsFlow.value = rulesets.toList()
        store { source.moveRule(fromId, toId) }
    }

    /**
     * PattNG: [reload], as the TV list asks for it when it shows again, shown as loading until the rules read are shown:
     * the list waits for that to put the focus back. Not while an import runs, which reads them anew itself.
     */
    internal fun reloadInBackground() {
        if (isLoading.value) return
        reload()
        launchLoading { while (isReloading) reloadJob?.join() }
    }

    /**
     * PattNG: returns once what the lists asked to store before is stored, see [storage]: the TV list waits so before it
     * opens the editor, an import or an export.
     */
    internal suspend fun awaitRuleEdits() = storage.withLock { }

    /** PattNG: turns the rule of [id] on or off, see [update]. */
    internal fun setRuleEnabled(id: String, enabled: Boolean) {
        val rule = rulesets.firstOrNull { it.id == id } ?: return
        if (rule.enabled != enabled) update(rule.copy(enabled = enabled))
    }

    /**
     * PattNG: takes the rule of [id] off the list shown and off the stored list, by its id, as [update] stores a rule; not
     * while the rules are read anew, nor while an import runs; stored even when the screen closes right after.
     */
    internal fun removeRule(id: String) {
        val index = rulesets.indexOfFirst { it.id == id }
        if (isLoading.value || isReloading || index < 0) return
        rulesets.removeAt(index)
        _rulesetsFlow.value = rulesets.toList()
        store { source.removeRule(id) }
    }

    /** PattNG: moves the rule of [id] by [offset] places, to where the rule there stands, see [move]. */
    internal fun moveRule(id: String, offset: Int) {
        val from = rulesets.indexOfFirst { it.id == id }
        if (from < 0) return
        move(id, rulesets.getOrNull(from + offset)?.id ?: return)
    }

    /**
     * PattNG: the rules as stored once what the screen asked to store before is, read off the main thread, see
     * [RoutingSettingsSource.loadRules]: for an export, which the list shown may lag behind, while it is read anew.
     */
    suspend fun storedRules(): List<RulesetItem> = storage.withLock { source.loadRules() }

    private val isReloading: Boolean
        get() = reloadJob?.isActive == true

    /**
     * Runs [write] in its turn, to its end even when the screen is gone by then, which a change shown is owed. PattNG: a
     * change the storage refused is told, and the rules are read anew, to show them as stored.
     */
    private fun store(write: suspend () -> Boolean) {
        viewModelScope.launch {
            if (withContext(NonCancellable) { storage.withLock { write() } }) return@launch
            toastError(R.string.toast_failure)
            reload()
        }
    }

    fun importPredefined(type: RoutingType) {
        if (isLoading.value) return
        launchLoading {
            try {
                val saved = withContext(Dispatchers.IO) {
                    SettingsManager.resetRoutingRulesetsFromPresets(app, type)
                }
                finishImport(saved)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to import predefined ruleset", e)
                toastError(R.string.toast_failure)
            }
        }
    }

    fun importFromClipboard() {
        val clipboard = try {
            Utils.getClipboard(app)
        } catch (e: Exception) {
            toastError(R.string.toast_failure)
            return
        }
        importRulesets(clipboard)
    }

    fun exportToClipboard() {
        // PattNG: the rules as stored, read off the main thread once the changes the list asked for are stored.
        viewModelScope.launch {
            val rulesetList = storedRules()
            if (rulesetList.isEmpty()) {
                toastError(R.string.toast_failure)
            } else {
                Utils.setClipboard(app, JsonUtil.toJson(rulesetList))
                toastSuccess(R.string.toast_success)
            }
        }
    }

    fun importRulesets(content: String?) {
        if (isLoading.value) return
        launchLoading {
            if (content.isNullOrBlank()) {
                toastError(R.string.toast_failure)
                return@launchLoading
            }

            val result = withContext(Dispatchers.IO) {
                var realContent = content.trim()
                if (URLUtil.isNetworkUrl(realContent)) {
                    val fetched = HttpUtil.getUrlContent(UrlContentRequest(url = realContent, timeout = 10000))
                    if (fetched.isNullOrEmpty()) {
                        ensureActive()
                        val proxyUsername = SettingsManager.getSocksUsername()
                        val proxyPassword = SettingsManager.getSocksPassword()
                        val httpPort = SettingsManager.getHttpPort()
                        realContent = HttpUtil.getUrlContent(
                            UrlContentRequest(
                                url = realContent,
                                timeout = 10000,
                                httpPort = httpPort,
                                proxyUsername = proxyUsername,
                                proxyPassword = proxyPassword
                            )
                        ).orEmpty()
                    } else {
                        realContent = fetched
                    }
                }

                // A blocking download can finish after the user leaves Routing Settings.
                ensureActive()
                SettingsManager.resetRoutingRulesets(realContent)
            }

            finishImport(result)
        }
    }

    private suspend fun finishImport(saved: List<RulesetItem>?) {
        if (saved == null) {
            toastError(R.string.toast_failure)
            return
        }
        // PattNG: read anew, off the main thread, once what the list asked to store before is stored, see [reload], and
        // shown as loading until the rules read are shown, as [reloadInBackground] does.
        reload()
        while (isReloading) reloadJob?.join()
        toastSuccess(R.string.toast_success)
    }

    private companion object {
        /**
         * PattNG: the reads and writes of the stored rules, off the main thread, one at a time, in the order asked for, of
         * every list: one opened anew reads after what the one before it asked to store.
         */
        val storage = Mutex()
    }
}
