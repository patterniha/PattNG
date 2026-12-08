package com.v2ray.ang.ui.tv.subscription

import android.content.Context
import android.content.Intent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.base.EditorOutcomeEffect
import com.v2ray.ang.vm.SubEditRepository
import com.v2ray.ang.vm.SubEditViewModel

class TvSubEditActivity : BaseComponentActivity() {
    private val subId by lazy { intent.getStringExtra(EXTRA_SUBSCRIPTION_ID).orEmpty() }

    /** PattNG: the save and the delete, which outlive this activity when it is recreated, see [SubEditViewModel]. */
    private val viewModel: SubEditViewModel by viewModels {
        viewModelFactory {
            initializer { SubEditViewModel(application, SubEditRepository(), subId) }
        }
    }

    @Composable
    override fun ScreenContent() {
        val opened by viewModel.opened.collectAsStateWithLifecycle()
        EditorOutcomeEffect(
            viewModel = viewModel,
            onSaved = { finish() },
            onDeleted = { finish() }
        )
        // PattNG: the subscription and the names of the profiles are read off the main thread; until they are, the
        // screen waits.
        val opening = opened
        if (opening == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            return
        }
        val busy by viewModel.busy.collectAsStateWithLifecycle()
        TvSubscriptionEditor(opening.subscription, isExisting = subId.isNotEmpty(), busy, opening.profileNames,
            onBack = ::finish, onSave = { edited -> viewModel.save { it.takeEdits(edited) } },
            onDelete = { viewModel.delete() })
    }

    /**
     * PattNG: the screen closes only once the save or the delete that runs has written, telling the screen it returns
     * to what it did, see [com.v2ray.ang.vm.EditorViewModel.leaveScreen].
     */
    override fun finish() {
        if (viewModel.leaveScreen()) super.finish()
    }

    companion object {
        private const val EXTRA_SUBSCRIPTION_ID = "subId"

        internal fun createIntent(context: Context, subId: String?) =
            Intent(context, TvSubEditActivity::class.java).putExtra(EXTRA_SUBSCRIPTION_ID, subId)
    }
}

/**
 * PattNG: what [TvSubscriptionEditor] edits, [edited]'s, set on this subscription as stored when the save writes it: the
 * rest stays, as its update time and usage, which a background update can write meanwhile, and its override address and
 * port, which the editor does not show.
 */
private fun SubscriptionItem.takeEdits(edited: SubscriptionItem) {
    remarks = edited.remarks
    url = edited.url
    userAgent = edited.userAgent
    requestHeaders = edited.requestHeaders
    filter = edited.filter
    enabled = edited.enabled
    autoUpdate = edited.autoUpdate
    updateInterval = edited.updateInterval
    allowInsecureUrl = edited.allowInsecureUrl
    prevProfile = edited.prevProfile
    nextProfile = edited.nextProfile
}
