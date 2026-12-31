package com.v2ray.ang.ui.mobile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.v2ray.ang.R
import com.v2ray.ang.core.ArmanCoreManager
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import java.io.IOException
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Mozilla account sign-in inside a WebView, following Arman's own browser
 * sign-in protocol (arman-vpn-client app/lib/ui/browser_signin.dart and the
 * dashboard API in core/internal/service):
 *
 * 1. [ArmanCoreManager.ensureRunning] brings the Arman dashboard up.
 * 2. `POST /api/signin/browser/proxy` (header `X-Local-Token`) opens the
 *    sign-in proxy; it is set as the WebView proxy override before the
 *    first page load and always cleared again when this page ends.
 * 3. accounts.firefox.com is loaded with the parameters and the Firefox
 *    user agent Arman uses, and its WebChannel messages are hooked
 *    (`fxaccounts:login` / `fxaccounts:oauth_login`). Only messages from
 *    the https://accounts.firefox.com origin carrying the hook's nonce
 *    are accepted.
 * 4. The session token (validated as `^[0-9a-f]{64}$`) is sent only to the
 *    local dashboard (`POST /api/signin/browser`) and is never logged.
 *    The user's password is typed on Mozilla's page and is never read or
 *    stored here.
 * 5. The sign-in state is polled (`GET /api/signin/{id}`); verification
 *    codes are normally entered on Mozilla's page itself while the core
 *    waits for the session to be confirmed, and any `need_*` step the API
 *    reports can also be answered here (`POST /api/signin/{id}`).
 * 6. The sign-in proxy is closed (`DELETE /api/signin/browser/proxy`) and
 *    an unfinished sign-in is cancelled (`DELETE /api/signin/{id}`).
 */
class ArmanSignInActivity : BaseComponentActivity() {

    private var webView: WebView? = null
    private var flowStarted = false
    private var proxyOpen = false
    private var viewProxySet = false
    private var usingMessageListener = false

    // Sticky versions of the two flags above, which cleanup consumes:
    // they record that arming/applying was at least requested, so a late
    // cancellation can still undo it.
    private var proxyArmRequested = false
    private var viewProxyAttempted = false
    private var viewProxyAttempts = 0
    private var sessionAttempts = 0

    // The WebView proxy override is app-wide and the core's sign-in proxy
    // is shared, so only the newest sign-in page may undo them: a late
    // cleanup of an older page must not clear a newer page's proxy.
    private val generation = ++latestGeneration

    // Local dashboard of the Arman core; the token is never logged.
    private var dashboardBase: String? = null
    private var localToken: String? = null

    private var signInId: String? = null
    private var signInFinished = false
    private var lastSessionToken: String? = null
    private var pollJob: Job? = null
    private var lastCaptchaData: String? = null

    // Only the hook injected into the accounts.firefox.com origin knows
    // this value, so a message without it did not come from that hook.
    // That matters for the plain JavaScript interface fallback, which
    // every frame of every page can call.
    private val bridgeNonce: String = UUID.randomUUID().toString()

    private var loading by mutableStateOf(true)
    private var statusText by mutableStateOf<String?>(null)
    private var errorText by mutableStateOf<String?>(null)
    private var step by mutableStateOf<String?>(null)
    private var captchaBitmap by mutableStateOf<Bitmap?>(null)
    private var answerText by mutableStateOf("")
    private var submitting by mutableStateOf(false)
    private var canRetry by mutableStateOf(false)

    private val mainHandler = Handler(Looper.getMainLooper())

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // The dashboard is on loopback; never route it through a proxy,
            // in particular not through the WebView sign-in proxy override.
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Composable
    override fun ScreenContent() {
        val currentStep = step
        val needsAnswer = currentStep != null && currentStep in ANSWER_STEPS
        Scaffold(
            contentWindowInsets = WindowInsets(0),
            topBar = {
                AppTopBar(
                    title = stringResource(R.string.arman_sign_in_title),
                    onBackClick = { finish() }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (loading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                val instruction = when (step) {
                    STEP_EMAIL_CODE -> stringResource(R.string.arman_step_email_code)
                    STEP_TOTP -> stringResource(R.string.arman_step_totp)
                    STEP_UNBLOCK_CODE -> stringResource(R.string.arman_step_unblock_code)
                    STEP_CAPTCHA -> stringResource(R.string.arman_step_captcha)
                    STEP_EMAIL_LINK -> stringResource(R.string.arman_step_email_link)
                    else -> statusText
                }
                if (!instruction.isNullOrEmpty() || !errorText.isNullOrEmpty() || needsAnswer) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        if (!instruction.isNullOrEmpty()) {
                            Text(
                                text = instruction,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        if (!errorText.isNullOrEmpty()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = errorText.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (step == STEP_CAPTCHA) {
                            captchaBitmap?.let { bitmap ->
                                Spacer(modifier = Modifier.height(12.dp))
                                Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = stringResource(R.string.arman_captcha_label),
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(120.dp)
                                )
                            }
                        }
                        if (needsAnswer) {
                            Spacer(modifier = Modifier.height(12.dp))
                            OutlinedTextField(
                                value = answerText,
                                onValueChange = { answerText = it },
                                label = {
                                    Text(
                                        stringResource(
                                            if (step == STEP_CAPTCHA) {
                                                R.string.arman_captcha_label
                                            } else {
                                                R.string.arman_code_label
                                            }
                                        )
                                    )
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = if (step == STEP_EMAIL_CODE || step == STEP_TOTP) {
                                        KeyboardType.Number
                                    } else {
                                        KeyboardType.Text
                                    }
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Button(
                                onClick = { submitAnswer() },
                                enabled = !submitting && answerText.isNotBlank()
                            ) {
                                Text(stringResource(R.string.arman_submit))
                            }
                        }
                        if (canRetry) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Row {
                                TextButton(onClick = { retry() }) {
                                    Text(stringResource(R.string.arman_retry))
                                }
                                TextButton(onClick = { finish() }) {
                                    Text(stringResource(R.string.action_cancel))
                                }
                            }
                        }
                    }
                }
                AndroidView(
                    factory = { context ->
                        createWebView(context).also { view ->
                            webView = view
                            startFlow()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            }
        }
    }

    override fun onDestroy() {
        pollJob?.cancel()
        pollJob = null
        val id = signInId
        if (id != null && !signInFinished) {
            // The page closed before the core finished: cancel that sign-in.
            dashboardCallInBackground("DELETE", "/api/signin/${Uri.encode(id)}")
        }
        closeProxyAndClearOverride()
        webView?.let { view ->
            if (usingMessageListener) {
                runCatching { WebViewCompat.removeWebMessageListener(view, BRIDGE_NAME) }
            } else {
                runCatching { view.removeJavascriptInterface(BRIDGE_NAME) }
            }
            view.stopLoading()
            view.webViewClient = WebViewClient()
            view.webChromeClient = null
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
        webView = null
        // Sign-in only borrows the core. Releasing it here (the newest page
        // only, so a late destroy cannot kill a newer page's core) means a
        // finished or abandoned sign-in never blocks the daemon from
        // owning the core for the VPN chain session. The account, once
        // added, is persisted in the data directory and survives the stop.
        if (generation == latestGeneration) {
            ArmanCoreManager.release(ArmanCoreManager.Owner.UI_SIGN_IN)
        }
        super.onDestroy()
    }

    private fun createWebView(context: android.content.Context): WebView {
        val view = WebView(context)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // The Firefox user agent Arman uses: accounts.firefox.com only
            // speaks its WebChannel to what looks like Firefox.
            userAgentString = FIREFOX_USER_AGENT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        view.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean = false
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val scheme = request?.url?.scheme?.lowercase()
                // HTTPS pages stay in this view (Mozilla's page, and the
                // Google/Apple sign-in pages it may send the user to);
                // anything else, plain HTTP included, is refused instead
                // of leaving the app or downgrading the sign-in.
                return scheme != "https"
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                // A server redirect does not pass shouldOverrideUrlLoading,
                // so refuse a downgrade to HTTP here as well.
                if (url != null && Uri.parse(url).scheme?.lowercase() == "http") {
                    view?.stopLoading()
                    loading = false
                    errorText = getString(R.string.arman_sign_in_page_error)
                    canRetry = true
                    return
                }
                loading = true
                injectHookIfFirefoxAccounts(view, url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                loading = false
                injectHookIfFirefoxAccounts(view, url)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    loading = false
                    errorText = getString(R.string.arman_sign_in_page_error)
                    canRetry = true
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                handler?.cancel()
                loading = false
                errorText = getString(R.string.arman_sign_in_page_error)
                canRetry = true
            }
        }
        installBridge(view)
        return view
    }

    /**
     * Receives the page's WebChannel messages. The AndroidX WebMessage
     * listener only delivers messages from the allowed origin; the plain
     * JavaScript interface fallback checks the current page's origin
     * before trusting a message.
     */
    private fun installBridge(view: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            usingMessageListener = true
            WebViewCompat.addWebMessageListener(
                view,
                BRIDGE_NAME,
                setOf(FIREFOX_ACCOUNTS_ORIGIN),
                object : WebViewCompat.WebMessageListener {
                    override fun onPostMessage(
                        view: WebView,
                        message: WebMessageCompat,
                        sourceOrigin: Uri,
                        isMainFrame: Boolean,
                        replyProxy: JavaScriptReplyProxy
                    ) {
                        if (!isMainFrame) return
                        if (!isFirefoxAccountsOrigin(sourceOrigin)) return
                        val data = message.data ?: return
                        mainHandler.post { handleBridgeMessage(data) }
                    }
                }
            )
        } else {
            usingMessageListener = false
            view.addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun postMessage(message: String) {
                        mainHandler.post {
                            val current = webView?.url?.let { Uri.parse(it) }
                            if (current != null && isFirefoxAccountsOrigin(current)) {
                                handleBridgeMessage(message)
                            }
                        }
                    }
                },
                BRIDGE_NAME
            )
        }
        // Install the hook before the page's own scripts run when the
        // WebView supports it; otherwise onPageStarted/onPageFinished
        // inject it (the hook installs itself only once).
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    view,
                    hookJs(bridgeNonce),
                    setOf(FIREFOX_ACCOUNTS_ORIGIN)
                )
            }
        }
    }

    private fun injectHookIfFirefoxAccounts(view: WebView?, url: String?) {
        if (view == null || url == null) return
        if (isFirefoxAccountsOrigin(Uri.parse(url))) {
            view.evaluateJavascript(hookJs(bridgeNonce), null)
        }
    }

    /** Exactly https://accounts.firefox.com, the default port included. */
    private fun isFirefoxAccountsOrigin(uri: Uri): Boolean =
        uri.scheme == "https" && uri.host == FIREFOX_ACCOUNTS_HOST &&
            (uri.port == -1 || uri.port == 443)

    private fun startFlow() {
        if (flowStarted) return
        flowStarted = true
        lifecycleScope.launch { prepareAndLoad() }
    }

    private suspend fun prepareAndLoad() {
        loading = true
        canRetry = false
        errorText = null
        step = null
        statusText = getString(R.string.arman_sign_in_loading)
        try {
            val endpoint = ArmanCoreManager.ensureRunning(
                    applicationContext,
                    ArmanCoreManager.Owner.UI_SIGN_IN,
                )
                .getOrElse { error ->
                    throw DashboardException(
                        error.message ?: getString(R.string.arman_sign_in_failed)
                    )
                }
            val base = endpoint.dashboardUrl.trim().trimEnd('/')
            val baseUri = Uri.parse(base)
            // The session token and the local token only ever go to the
            // Arman dashboard on this device.
            val dashboardHost = baseUri.host
            if (baseUri.scheme != "http" || dashboardHost == null ||
                dashboardHost !in LOOPBACK_HOSTS
            ) {
                throw DashboardException(getString(R.string.arman_error_invalid_dashboard))
            }
            dashboardBase = base
            localToken = endpoint.localToken

            // Marked before the request: if this page closes while the
            // request is in flight, the core may still arm its proxy, and
            // every exit path must then disarm it. Disarming a proxy that
            // never armed is harmless.
            proxyOpen = true
            proxyArmRequested = true
            val proxyReply = dashboardCall(
                "POST",
                "/api/signin/browser/proxy",
                JSONObject().put("port", 0)
            )
            val address = proxyReply.optString("address")
            // The core reports "127.0.0.1:port"; the WebView override is
            // app-wide, so never point it anywhere but loopback.
            val proxyHost = address.substringBeforeLast(':', "")
            val proxyPort = address.substringAfterLast(':', "").toIntOrNull()
            if (proxyHost !in LOOPBACK_HOSTS || proxyPort == null ||
                proxyPort !in 1..65535
            ) {
                throw DashboardException(getString(R.string.arman_sign_in_failed))
            }
            if (isFinishing || isDestroyed) {
                closeProxyAndClearOverride()
                return
            }
            // Set before the first page loads: the override applies to the
            // requests that start after it. Without it the sign-in page
            // would connect directly, so fail instead of loading it.
            viewProxyAttempted = true
            if (!setViewProxy(address)) {
                throw DashboardException(getString(R.string.arman_error_proxy_unsupported))
            }
            viewProxySet = true
            if (isFinishing || isDestroyed) {
                closeProxyAndClearOverride()
                return
            }
            statusText = getString(R.string.arman_sign_in_waiting)
            webView?.loadUrl(loginUrl())
        } catch (e: CancellationException) {
            // The page closed mid-preparation. onDestroy may already have
            // run its cleanup before the proxy was armed or the override
            // applied, so undo both again unconditionally.
            closeProxyAndClearOverride(force = true)
            throw e
        } catch (e: Exception) {
            closeProxyAndClearOverride()
            loading = false
            statusText = null
            errorText = e.message ?: getString(R.string.arman_sign_in_failed)
            canRetry = true
        }
    }

    private fun retry() {
        errorText = null
        canRetry = false
        signInId = null
        signInFinished = false
        lastSessionToken = null
        step = null
        captchaBitmap = null
        lastCaptchaData = null
        answerText = ""
        pollJob?.cancel()
        pollJob = null
        if (proxyOpen && viewProxySet) {
            // The sign-in proxy is still armed: just load Mozilla's page again.
            loading = true
            statusText = getString(R.string.arman_sign_in_waiting)
            webView?.loadUrl(loginUrl())
        } else {
            flowStarted = false
            startFlow()
        }
    }

    private fun loginUrl(): String = Uri.Builder()
        .scheme("https")
        .authority(FIREFOX_ACCOUNTS_HOST)
        .path("/")
        .appendQueryParameter("context", "fx_desktop_v3")
        .appendQueryParameter("service", "sync")
        .appendQueryParameter("action", "email")
        .build()
        .toString()

    /** A message from the injected hook: `{"kind":"webchannel","nonce":"...","detail":{...}}`. */
    private fun handleBridgeMessage(raw: String) {
        val message = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (message.optString("kind") != "webchannel") return
        if (message.optString("nonce") != bridgeNonce) return
        val detail = message.optJSONObject("detail") ?: return
        val channelId = detail.optString("id")
        val body = detail.optJSONObject("message") ?: return
        if (channelId.isEmpty()) return
        when (body.optString("command")) {
            // What the page asks its browser before the sign-in: no user is
            // signed in, and linking this account is fine.
            "fxaccounts:fxa_status" -> replyToPage(
                channelId,
                body,
                JSONObject()
                    .put("capabilities", JSONObject())
                    .put("signedInUser", JSONObject.NULL)
            )
            "fxaccounts:can_link_account" -> replyToPage(
                channelId,
                body,
                JSONObject().put("ok", true)
            )
            "fxaccounts:login", "fxaccounts:oauth_login" -> {
                val data = body.optJSONObject("data") ?: return
                onSession(data.optString("email"), sessionTokenOf(data))
            }
        }
    }

    private fun sessionTokenOf(data: JSONObject): String {
        val sessionToken = data.optString("sessionToken")
        return if (sessionToken.isNotEmpty()) sessionToken else data.optString("token")
    }

    private fun replyToPage(channelId: String, body: JSONObject, data: JSONObject) {
        // The reply runs in whatever page is current now; only answer
        // while that is still the Mozilla accounts origin.
        val current = webView?.url?.let { Uri.parse(it) } ?: return
        if (!isFirefoxAccountsOrigin(current)) return
        val detail = JSONObject()
            .put("id", channelId)
            .put(
                "message",
                JSONObject()
                    .put("messageId", body.opt("messageId") ?: JSONObject.NULL)
                    .put("command", body.optString("command"))
                    .put("data", data)
            )
        webView?.evaluateJavascript("window.__armanReply($detail);", null)
    }

    private fun onSession(email: String, sessionToken: String) {
        if (!SESSION_TOKEN_PATTERN.matches(sessionToken)) return
        if (email.isEmpty() || !email.contains('@')) {
            errorText = getString(R.string.arman_error_no_email)
            canRetry = true
            return
        }
        // The page may repeat its message; a different session means the
        // person signed in again in the page and replaces the first.
        if (sessionToken == lastSessionToken) return
        lastSessionToken = sessionToken
        val attempt = ++sessionAttempts
        lifecycleScope.launch {
            try {
                val previousId = signInId
                if (previousId != null && !signInFinished) {
                    runCatching {
                        withContext(NonCancellable) {
                            dashboardCall("DELETE", "/api/signin/${Uri.encode(previousId)}")
                        }
                    }
                }
                signInFinished = false
                // Not cancellable: if the page closes while this request
                // is in flight, its result (the new sign-in's id) must
                // still arrive so that sign-in can be cancelled instead
                // of running on in the core unobserved.
                val started = withContext(NonCancellable) {
                    dashboardCall(
                        "POST",
                        "/api/signin/browser",
                        JSONObject()
                            .put("email", email)
                            .put("session_token", sessionToken)
                    )
                }
                if (isFinishing || isDestroyed || attempt != sessionAttempts) {
                    // The page closed, or a newer session replaced this
                    // one while the request was in flight.
                    val startedId = started.optString("id")
                    if (startedId.isNotEmpty()) {
                        dashboardCallInBackground(
                            "DELETE",
                            "/api/signin/${Uri.encode(startedId)}"
                        )
                    }
                    return@launch
                }
                applySignInState(started)
                signInId?.let { startPolling(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Allow the page to send the session again.
                lastSessionToken = null
                errorText = e.message ?: getString(R.string.arman_sign_in_failed)
                canRetry = true
            }
        }
    }

    private fun startPolling(id: String) {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            while (true) {
                delay(POLL_INTERVAL_MS)
                if (signInId != id || signInFinished) break
                val state = try {
                    dashboardCall("GET", "/api/signin/${Uri.encode(id)}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    continue // Asked again on the next tick.
                }
                if (signInId != id) break
                applySignInState(state)
                if (signInFinished) break
            }
        }
    }

    private fun applySignInState(state: JSONObject) {
        val id = state.optString("id")
        if (id.isNotEmpty()) signInId = id
        val newStep = state.optString("step")
        if (newStep != step) {
            answerText = ""
        }
        step = newStep
        val coreError = state.optString("error")
        when (newStep) {
            STEP_DONE -> {
                signInFinished = true
                pollJob?.cancel()
                pollJob = null
                errorText = null
                statusText = getString(R.string.arman_sign_in_done)
                Toast.makeText(this, R.string.arman_sign_in_done, Toast.LENGTH_LONG).show()
                closeProxyAndClearOverride()
                setResult(RESULT_OK)
                finish()
            }
            STEP_FAILED -> {
                signInFinished = true
                pollJob?.cancel()
                pollJob = null
                statusText = getString(R.string.arman_sign_in_failed)
                errorText = coreError.ifEmpty { state.optString("message") }
                    .ifEmpty { null }
                canRetry = true
            }
            STEP_CANCELLED -> {
                signInFinished = true
                pollJob?.cancel()
                pollJob = null
                statusText = getString(R.string.arman_sign_in_cancelled)
                errorText = null
                canRetry = true
            }
            STEP_WORKING -> {
                // The core waits until Mozilla reports the session
                // confirmed; any code is entered on Mozilla's page meanwhile.
                statusText = getString(R.string.arman_sign_in_waiting)
                errorText = coreError.ifEmpty { null }
                canRetry = false
            }
            in ANSWER_STEPS, STEP_EMAIL_LINK -> {
                statusText = null
                errorText = coreError.ifEmpty { null }
                canRetry = false
                if (newStep == STEP_CAPTCHA) {
                    // Polling repeats this state every second; decode the
                    // image only when it actually changes.
                    val captchaData = state.optString("captcha")
                    if (captchaData != lastCaptchaData) {
                        lastCaptchaData = captchaData
                        captchaBitmap = decodeCaptcha(captchaData)
                    }
                } else {
                    captchaBitmap = null
                    lastCaptchaData = null
                }
            }
            else -> {
                statusText = state.optString("message").ifEmpty { null }
                errorText = coreError.ifEmpty { null }
            }
        }
    }

    private fun decodeCaptcha(dataUrl: String): Bitmap? {
        val comma = dataUrl.indexOf(',')
        if (comma < 0) return null
        return runCatching {
            val bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    private fun submitAnswer() {
        val id = signInId ?: return
        val value = answerText.trim()
        if (value.isEmpty() || submitting) return
        submitting = true
        lifecycleScope.launch {
            try {
                val next = withContext(NonCancellable) {
                    dashboardCall(
                        "POST",
                        "/api/signin/${Uri.encode(id)}",
                        JSONObject().put("value", value)
                    )
                }
                if (!isFinishing && !isDestroyed) {
                    applySignInState(next)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorText = e.message ?: getString(R.string.arman_sign_in_failed)
            } finally {
                submitting = false
            }
        }
    }

    private suspend fun setViewProxy(address: String): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            return false
        }
        val attempt = ++viewProxyAttempts
        val applied = withTimeoutOrNull(PROXY_SET_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                try {
                    ProxyController.getInstance().setProxyOverride(
                        ProxyConfig.Builder().addProxyRule(address).build(),
                        ContextCompat.getMainExecutor(this@ArmanSignInActivity),
                        Runnable {
                            if (continuation.isActive) {
                                continuation.resume(true)
                            } else {
                                // The page closed (or this timed out) while
                                // the override was being applied, and the
                                // cleanup already ran: clear the override
                                // now that it has taken effect, or every
                                // WebView of the app keeps using it. A
                                // newer attempt owns the override instead.
                                if (attempt == viewProxyAttempts) {
                                    clearViewProxyOverride()
                                }
                            }
                        }
                    )
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resume(false)
                }
            }
        }
        return applied == true
    }

    private fun clearViewProxyOverride() {
        if (generation != latestGeneration) return
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                ProxyController.getInstance().clearProxyOverride(
                    ContextCompat.getMainExecutor(applicationContext),
                    Runnable { }
                )
            }
        }
    }

    /**
     * Undoes the sign-in proxy: the WebView override covers every WebView
     * of this app, so it is cleared on every exit path, and the core is
     * told to disarm its sign-in proxy.
     */
    private fun closeProxyAndClearOverride(force: Boolean = false) {
        if (generation != latestGeneration) return
        if (viewProxySet || (force && viewProxyAttempted)) {
            viewProxySet = false
            clearViewProxyOverride()
        }
        if (proxyOpen || (force && proxyArmRequested)) {
            proxyOpen = false
            dashboardCallInBackground("DELETE", "/api/signin/browser/proxy")
        }
    }

    private fun dashboardCallInBackground(method: String, path: String) {
        val base = dashboardBase ?: return
        val token = localToken ?: return
        // A fresh scope: cleanup must still run while the activity is
        // being destroyed and its lifecycle scope is already cancelled.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { dashboardCall(method, path, null, base, token) }
        }
    }

    private suspend fun dashboardCall(
        method: String,
        path: String,
        body: JSONObject? = null
    ): JSONObject {
        val base = dashboardBase
            ?: throw DashboardException(getString(R.string.arman_sign_in_failed))
        val token = localToken
            ?: throw DashboardException(getString(R.string.arman_sign_in_failed))
        return dashboardCall(method, path, body, base, token)
    }

    private suspend fun dashboardCall(
        method: String,
        path: String,
        body: JSONObject?,
        base: String,
        token: String
    ): JSONObject = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(base + path)
            .header("X-Local-Token", token)
            .header("Accept", "application/json")
        // The dashboard takes a state change only as JSON, so every
        // request but a read carries a body, {} when it has none.
        val payload = (body ?: JSONObject()).toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        when (method) {
            "GET" -> builder.get()
            "POST" -> builder.post(payload)
            "DELETE" -> builder.delete(payload)
            else -> throw DashboardException("Unsupported method: $method")
        }
        val responseText: String
        val responseCode: Int
        try {
            httpClient.newCall(builder.build()).execute().use { response ->
                responseCode = response.code
                responseText = response.body?.string().orEmpty()
            }
        } catch (e: IOException) {
            throw DashboardException(
                getString(R.string.arman_error_dashboard_unreachable)
            )
        }
        val json = if (responseText.isEmpty()) {
            JSONObject()
        } else {
            runCatching { JSONObject(responseText) }.getOrElse { JSONObject() }
        }
        if (responseCode >= 400) {
            throw DashboardException(
                json.optString("error").ifEmpty { "HTTP $responseCode" }
            )
        }
        json
    }

    private class DashboardException(message: String) : Exception(message)

    private companion object {
        // Generation of the newest sign-in page; see the instance field.
        var latestGeneration = 0

        const val BRIDGE_NAME = "ArmanFxa"
        const val FIREFOX_ACCOUNTS_HOST = "accounts.firefox.com"
        const val FIREFOX_ACCOUNTS_ORIGIN = "https://accounts.firefox.com"
        // Arman's Android Firefox user agent (browser_signin.dart).
        const val FIREFOX_USER_AGENT =
            "Mozilla/5.0 (Android 14; Mobile; rv:145.0) Gecko/145.0 Firefox/145.0"
        const val POLL_INTERVAL_MS = 1000L
        const val PROXY_SET_TIMEOUT_MS = 10_000L

        const val STEP_WORKING = "working"
        const val STEP_EMAIL_CODE = "need_email_code"
        const val STEP_TOTP = "need_totp"
        const val STEP_UNBLOCK_CODE = "need_unblock_code"
        const val STEP_CAPTCHA = "need_captcha"
        const val STEP_EMAIL_LINK = "need_email_link"
        const val STEP_DONE = "done"
        const val STEP_FAILED = "failed"
        const val STEP_CANCELLED = "cancelled"

        val ANSWER_STEPS = setOf(
            STEP_EMAIL_CODE,
            STEP_TOTP,
            STEP_UNBLOCK_CODE,
            STEP_CAPTCHA
        )
        val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1")
        val SESSION_TOKEN_PATTERN = Regex("^[0-9a-f]{64}$")
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        // Arman's WebChannel hook (FxaWebChannel.hookJs), with the reply
        // taking the whole detail object and every message carrying the
        // nonce only this hook knows. The nonce is a UUID, so it needs
        // no escaping in the script.
        fun hookJs(nonce: String): String = """
            (function () {
              if (window.__armanHooked) return;
              window.__armanHooked = true;
              var send = function (o) { try { ArmanFxa.postMessage(JSON.stringify(o)); } catch (e) {} };
              var onChannel = function (e) {
                var d = e.detail;
                if (typeof d === 'string') { try { d = JSON.parse(d); } catch (e) { return; } }
                if (d && d.message) send({ kind: 'webchannel', nonce: '$nonce', detail: d });
              };
              window.addEventListener('WebChannelMessageToChrome', onChannel);
              document.addEventListener('WebChannelMessageToChrome', onChannel);
              window.__armanReply = function (detail) {
                window.dispatchEvent(new CustomEvent('WebChannelMessageToContent', { detail: detail }));
                document.dispatchEvent(new CustomEvent('WebChannelMessageToContent', { detail: detail }));
              };
            })();
        """.trimIndent()
    }
}
