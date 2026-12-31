package com.v2ray.ang.ui.mobile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.v2ray.ang.R
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.NavigationBarsSpacer
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar

/**
 * Dedicated Firefox VPN page, reached from the drawer row: the on/off
 * switch, mode (Firefox only or chain), country and its ping test,
 * status, Mozilla sign-in and a connection test. Kept out of the
 * general Settings screen.
 */
class FirefoxVpnActivity : BaseComponentActivity() {

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun ScreenContent() {
        val scrollState = rememberScrollState()
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                AppTopBar(
                    title = stringResource(R.string.title_arman_settings),
                    onBackClick = { finish() }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(scrollState)
                    .verticalScrollbar(scrollState)
            ) {
                ArmanSettingsSection()
                NavigationBarsSpacer()
            }
        }
    }
}
