package com.v2ray.ang.ui.tv.server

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
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.base.EditorOutcomeEffect
import com.v2ray.ang.ui.mobile.server.ProfileEditorResult
import com.v2ray.ang.ui.mobile.server.ProfileEditorResult.finishDeleted
import com.v2ray.ang.ui.mobile.server.ProfileEditorResult.finishSaved
import com.v2ray.ang.vm.ProfileEditorRepository
import com.v2ray.ang.vm.ServerViewModel

class TvOutboundEditorActivity : BaseComponentActivity() {
    private val guid by lazy { intent.getStringExtra("guid").orEmpty() }

    /**
     * PattNG: the save and the delete, which outlive this activity when it is recreated, and the profile, read off the
     * main thread, see [ServerViewModel].
     */
    private val viewModel: ServerViewModel by viewModels {
        viewModelFactory {
            initializer {
                val type = requireNotNull(EConfigType.fromInt(intent.getIntExtra("createConfigType", -1)))
                ServerViewModel(
                    application, ProfileEditorRepository(), guid, intent.getStringExtra("subscriptionId"), type, intent.getBooleanExtra("isRunning", false)
                )
            }
        }
    }

    @Composable
    override fun ScreenContent() {
        val loaded by viewModel.opened.collectAsStateWithLifecycle()
        val initial = loaded
        if (initial == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            return
        }

        val selected = intent.getBooleanExtra("isSelected", false)
        val busy by viewModel.busy.collectAsStateWithLifecycle()
        EditorOutcomeEffect(
            viewModel = viewModel,
            onSaved = { finishSaved(it, viewModel.isRunning.value == true) },
            onDeleted = { finishDeleted(guid) }
        )
        TvOutboundEditor(
            initial, guid.isNotEmpty() && !selected, busy, ::finish,
            onSave = viewModel::saveOutbound,
            onDelete = viewModel::delete,
            onFetchFingerprint = viewModel::fetchCertificateFingerprint
        )
    }

    /**
     * PattNG: the screen closes only once the save or the delete that runs has written, telling the screen it returns
     * to what it did, see [com.v2ray.ang.vm.EditorViewModel.leaveScreen].
     */
    override fun finish() {
        if (viewModel.leaveScreen()) super.finish()
    }

    internal companion object {
        fun shouldRestartService(result: Intent, selectedGuid: String?): Boolean {
            if (result.getStringExtra(ProfileEditorResult.EXTRA_ACTION) != ProfileEditorResult.ACTION_SAVED) return false
            return result.getBooleanExtra(ProfileEditorResult.EXTRA_RESTART_SERVICE, false) ||
                    result.getStringExtra(ProfileEditorResult.EXTRA_GUID) == selectedGuid
        }

        fun supports(type: EConfigType) = when (type) {
            EConfigType.VMESS, EConfigType.VLESS, EConfigType.SHADOWSOCKS, EConfigType.SOCKS, EConfigType.HTTP,
            EConfigType.TROJAN, EConfigType.WIREGUARD, EConfigType.HYSTERIA2, EConfigType.MASQUE -> true
            else -> false
        }

        fun createIntent(context: Context, type: EConfigType, guid: String?, subscriptionId: String, selected: Boolean, running: Boolean) =
            Intent(context, TvOutboundEditorActivity::class.java).apply {
                putExtra("createConfigType", type.value)
                putExtra("guid", guid)
                putExtra("subscriptionId", subscriptionId)
                putExtra("isSelected", selected)
                putExtra("isRunning", running)
            }
    }
}
