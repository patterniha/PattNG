package com.v2ray.ang.ui.mobile.main

import android.graphics.Bitmap
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.GroupMapItem
import com.v2ray.ang.dto.LocateTarget
import com.v2ray.ang.dto.RealPingResult
import com.v2ray.ang.dto.entities.ProfileItem
import java.util.UUID

/** Locale-neutral state formatted only when it reaches the main UI. */
sealed interface MainStatus {
    data object Disconnected : MainStatus
    data object Connected : MainStatus

    /** Running, but the profile is still bringing its tunnel up; the daemon supplies the text. */
    data class Connecting(val message: String) : MainStatus
    data object Testing : MainStatus
    data class TestProgress(val progress: String) : MainStatus
    data class ConnectionTest(val result: ConnectionTestResult) : MainStatus
}

/** Why a stopped connection is not simply "disconnected" on the home card. */
enum class ConnectionIssue {
    /** A start the user asked for failed, or never answered. */
    StartFailed,

    /** The service was running and stopped without the user asking. */
    Dropped,
}

/**
 * Main UI state
 */
data class MainUiState(
    val groups: List<GroupMapItem> = emptyList(),
    val selectedGroupId: String = "",
    val selectedGuid: String? = null,
    val isRunning: Boolean = false,
    val isTesting: Boolean = false,
    val status: MainStatus = MainStatus.Disconnected,

    /** A start the user asked for was sent and has not been answered yet. */
    val pendingStart: Boolean = false,
    val connectionIssue: ConnectionIssue? = null,

    /** The last delay a test of the running connection measured; null until one did, and once it stops. */
    val connectionPingMillis: Long? = null,

    /** IP address returned by the latest successful test of the running connection. */
    val connectionIpAddress: String? = null,

    /** ISO 3166-1 alpha-2 code for the exit IP, when the IP lookup supplies one. */
    val connectionCountryCode: String? = null,

    /** The country the user is in when no tunnel is up, from a lookup made outside it; memory only, never stored. */
    val realCountryCode: String? = null,

    /** [System.nanoTime] when the running state began; null while not running. */
    val connectedSinceNanos: Long? = null,
    val searchQuery: String = "",
    val locateTarget: LocateTarget? = null,
    val confirmRemove: Boolean = false,
    val doubleColumnDisplay: Boolean = false,
    val shareQRCodeBitmap: Bitmap? = null,
    /**
     * PattNG: a move of a profile the storage refused, still to be told, by a number of its own, so that a refusal set
     * again right after the last one was told is told too; null when none, see [MainAction.MoveRefusalShown].
     */
    val moveRefusal: Int? = null
)

/**
 * All possible user interaction intents
 */
sealed interface MainAction {
    data object Initialize : MainAction

    /** The screen became visible: what it shows of the service may be out of date. */
    data object RefreshServiceState : MainAction
    data object RefreshGroups : MainAction
    data object ToggleService : MainAction
    data object TestCurrentServer : MainAction
    data object TestAllServers : MainAction
    data object TestRealAllServers : MainAction
    data object CancelTesting : MainAction
    data object RemoveAllServers : MainAction
    data object RemoveDuplicateServers : MainAction
    data object RemoveInvalidServers : MainAction
    data object SortByTestResults : MainAction
    data object UpdateSubscriptions : MainAction
    data class UpdateGroupSubscription(val groupId: String) : MainAction
    data object ExportAll : MainAction

    data object ImportQRcode : MainAction
    data object ImportClipboard : MainAction
    data object ImportConfigLocal : MainAction
    data class ImportManually(val type: Int) : MainAction
    data object RestartService : MainAction
    data object LocateSelectedServer : MainAction

    data class SelectGroup(val groupId: String) : MainAction
    data class SelectServer(val guid: String) : MainAction
    data class RemoveServer(val guid: String) : MainAction

    /** PattNG: a drag moved the profile [fromGuid] names to where the one [toGuid] names stands in [groupId]. */
    data class MoveServer(val groupId: String, val fromGuid: String, val toGuid: String) : MainAction

    data class EditServer(val guid: String, val profile: ProfileItem) : MainAction
    data class Search(val query: String) : MainAction
    data class ShareQRCode(val guid: String) : MainAction
    data class ShareClipboard(val guid: String) : MainAction
    data class ShareFullContent(val guid: String) : MainAction
    data object DismissQRCodeDialog : MainAction

    /** PattNG: the Donate dialog's copy button of [address], one of AppConfig.DONATION_WALLETS. */
    data class CopyDonationAddress(val address: String) : MainAction
    /** PattNG: the Donate dialog's link of the author's ID, AppConfig.AUTHOR_TELEGRAM_URL. */
    data object OpenAuthorTelegram : MainAction

    data class ImportBatchConfig(val configText: String) : MainAction

    data class LocateHandled(val target: LocateTarget) : MainAction
    data object Exit : MainAction

    /** PattNG: the refusal of a move numbered [refusal], see [MainUiState.moveRefusal], was told. */
    data class MoveRefusalShown(val refusal: Int) : MainAction
}

/**
 * Events received from background V2Ray Core and Test services
 */
sealed class MainServiceEvent {
    data object StateRunning : MainServiceEvent()
    data object StateNotRunning : MainServiceEvent()
    data object StateStartSuccess : MainServiceEvent()
    data class StateStartFailure(val message: String? = null) : MainServiceEvent()
    data class StateConnecting(val message: String) : MainServiceEvent()
    data object StateStopSuccess : MainServiceEvent()
    data class MeasureDelayResult(val result: ConnectionTestResult, val requestId: String) : MainServiceEvent()
    data class MeasureDelayCancelled(val requestId: String) : MainServiceEvent()
    data class MeasureConfigSuccess(val result: RealPingResult, val requestId: String) : MainServiceEvent()
    data class MeasureConfigNotify(val progress: String, val requestId: String) : MainServiceEvent()
    data class MeasureConfigFinish(val requestId: String) : MainServiceEvent()
    data class MeasureConfigCancelled(val requestId: String) : MainServiceEvent()

    /** Servers, subscriptions or test results changed away from this screen. */
    data object ServersChanged : MainServiceEvent()

    companion object {

        /**
         * What the outcome of a state query means. A service that [acknowledged] the query reports
         * its state with an event of its own, so nothing is added; a query nobody acknowledged found
         * no service, whatever the screen was told last, and that is the state.
         */
        fun forStateQuery(acknowledged: Boolean): MainServiceEvent? = if (acknowledged) null else StateNotRunning
    }
}

/** Main-thread request ownership; a late reply must not complete a newer test. */
internal class MainTestRequests {
    data class Bulk(val id: String, val groupId: String)

    private var current: String? = null

    // PattNG: the current request whose delay came in while its IP lookup may still answer, see answerCurrent.
    private var answered: String? = null
    var bulk: Bulk? = null
        private set
    val isTesting: Boolean get() = current != null || bulk != null

    fun beginCurrent(): String = UUID.randomUUID().toString().also {
        current = it
        answered = null
    }

    fun completeCurrent(id: String): Boolean {
        if (id != current) return false
        current = null
        return true
    }

    /**
     * PattNG: whether a reply belongs to the current request. The service answers it twice, the delay and then
     * the IP lookup: the first completes the request, the second is taken too, and a reply to any other request
     * is refused.
     */
    fun answerCurrent(id: String): Boolean {
        if (completeCurrent(id)) {
            answered = id
            return true
        }
        return id == answered
    }

    fun invalidateCurrent() {
        current = null
        answered = null
    }

    fun beginBulk(groupId: String): Bulk = Bulk(UUID.randomUUID().toString(), groupId).also { bulk = it }

    fun completeBulk(id: String): Bulk? {
        val request = bulk?.takeIf { it.id == id } ?: return null
        bulk = null
        return request
    }

    fun cancelBulk() {
        bulk = null
    }
}
