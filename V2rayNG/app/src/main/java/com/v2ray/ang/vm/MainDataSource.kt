package com.v2ray.ang.vm

import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.ServerAffiliationInfo
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.ui.mobile.main.MainServiceEvent
import kotlinx.coroutines.flow.Flow
import java.io.Closeable

/**
 * PattNG: the storage and the services the main screen's view model uses, see MainViewModel, whose helpers call
 * them: upstream folded them into the view model, PattNG keeps them here for its tests to replace, see
 * MainViewModelServersChangedTest. [MainRepository] is the one the app uses.
 */
interface MainDataSource : Closeable {
    val mainServiceEvent: Flow<MainServiceEvent>

    fun getSelectedSubscriptionId(): String
    fun setSelectedSubscriptionId(id: String)

    fun getSelectServer(): String?
    fun setSelectServer(guid: String)

    fun getConfirmRemove(): Boolean
    fun getDoubleColumnDisplay(): Boolean

    fun getDecoy222Enabled(): Boolean
    fun getDecoy222Sni(): String

    /** PattNG: stores the global Decoy222 setting; the main screen restarts a running service itself. */
    fun setDecoy222(enabled: Boolean, decoy: String)

    /** The items of the string array [resId], as the app's language has them. */
    fun getStringArray(resId: Int): List<String>

    fun getSubscriptions(): List<SubscriptionCache>
    fun getSubscriptionItem(id: String): SubscriptionItem?

    fun getServerGuidList(groupId: String): List<String>
    fun decodeServerConfig(guid: String): ProfileItem?
    fun decodeAffiliationInfo(guid: String): ServerAffiliationInfo?

    /**
     * PattNG: moves the profile [fromGuid] names to where the one [toGuid] names stands in the stored list of [groupId];
     * false when the storage refused it, which leaves the list as it was.
     */
    fun moveServer(groupId: String, fromGuid: String, toGuid: String): Boolean

    /** PattNG: removes the profile [guid] names; false when the storage refused it, which leaves the profile as it was. */
    fun removeServer(guid: String): Boolean
    fun removeAllServer(): Int
    fun removeInvalidServerByGuid(guid: String): Int
    fun removeInvalidServersInGroup(groupId: String): Int

    fun clearAllTestDelayResults(guids: List<String>)
    fun sortByTestResultsForSub(subId: String)
    fun getSubsList(): List<String>

    suspend fun importBatchConfig(
        server: String?,
        subscriptionId: String,
        updateUI: Boolean
    ): Pair<Int, Int>

    fun shareNonCustomConfigsToClipboard(guids: List<String>): Int
    fun share2QRCode(guid: String): android.graphics.Bitmap?


    /**
     * Asks the service for its state. A running service answers through [mainServiceEvent] itself;
     * when nothing acknowledges the question, [MainServiceEvent.StateNotRunning] is emitted instead.
     */
    fun queryServiceState()
    fun sendMsg2TestService(msg: TestServiceMessage, requestId: String? = null)
    fun cancelAllPing()
    fun testCurrentServerRealPing(requestId: String)

    fun syncSubscriptions()
    fun initAssets()
}
