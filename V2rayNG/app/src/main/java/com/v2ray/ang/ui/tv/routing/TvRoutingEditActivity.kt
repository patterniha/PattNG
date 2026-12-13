package com.v2ray.ang.ui.tv.routing

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.base.EditorOutcomeEffect
import com.v2ray.ang.ui.tv.compose.TvIconButton
import com.v2ray.ang.ui.tv.compose.requestFocusWhenReady
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.vm.RoutingEditRepository
import com.v2ray.ang.vm.RoutingEditViewModel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class TvRoutingEditActivity : BaseComponentActivity() {
    private val ruleId by lazy { intent.getStringExtra(EXTRA_RULE_ID) }

    /**
     * PattNG: the save and the delete, which outlive this activity when it is recreated, and the rule, found by its id,
     * read once, off the main thread, see [RoutingEditViewModel].
     */
    private val viewModel: RoutingEditViewModel by viewModels {
        viewModelFactory {
            initializer { RoutingEditViewModel(application, RoutingEditRepository(), -1, ruleId) }
        }
    }
    private var form by mutableStateOf<TvRoutingRuleForm?>(null)
    private var loadFailed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            val opened = viewModel.opened.filterNotNull().first()
            if (ruleId != null && opened.rule == null) {
                LogUtil.w(AppConfig.TAG, "Routing rule not found (ruleId=$ruleId)")
                loadFailed = true
            } else {
                form = TvRoutingRuleForm(
                    opened.rule, opened.canUseProcess,
                    (AppConfig.BUILTIN_OUTBOUND_TAGS + opened.outboundSuggestions).distinct()
                )
            }
        }
    }

    @Composable
    override fun ScreenContent() {
        EditorOutcomeEffect(
            viewModel = viewModel,
            onSaved = { finish() },
            onDeleted = { finish() }
        )
        val loaded = form
        if (loaded != null) {
            val busy by viewModel.busy.collectAsStateWithLifecycle()
            TvRoutingRuleEditor(loaded, busy, ::finish, { viewModel.save(it.keeping(loaded)) }, viewModel::delete)
        } else if (loadFailed) {
            val back = remember { FocusRequester() }
            Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.Start) {
                TvIconButton(painterResource(R.drawable.ic_tv_arrow_back_24dp), stringResource(R.string.action_back),
                    ::finish, focusRequester = back, contentDescription = stringResource(R.string.acc_back))
                Text(stringResource(R.string.toast_failure))
            }
            LaunchedEffect(back) { requestFocusWhenReady(back) }
        } else {
            // Do not focus a temporary toolbar that disappears as soon as the form loads.
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }

    /**
     * PattNG: the screen closes only once the save or the delete that runs has written, telling the screen it returns
     * to what it did, see [com.v2ray.ang.vm.EditorViewModel.leaveScreen].
     */
    override fun finish() {
        if (viewModel.leaveScreen()) super.finish()
    }

    companion object {
        private const val EXTRA_RULE_ID = "rule_id"

        internal fun createIntent(context: Context, id: String?): Intent =
            Intent(context, TvRoutingEditActivity::class.java).putExtra(EXTRA_RULE_ID, id)
    }
}

internal data class TvRoutingRuleForm(val initial: RulesetItem?, val canUseProcess: Boolean, val outboundChoices: List<String>)

/**
 * PattNG: the rule [TvRoutingRuleEditor] built, with what it does not edit as the rule stood when the editor opened:
 * whether it is on, and its apps where a rule cannot match them. The save writes the rule whole.
 */
private fun RulesetItem.keeping(form: TvRoutingRuleForm): RulesetItem {
    val stored = form.initial ?: return this
    return copy(enabled = stored.enabled, process = if (form.canUseProcess) process else stored.process)
}
