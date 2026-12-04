package app.kithline.designsystem

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.kithline.engine.ExpressTurn
import org.json.JSONObject

/** Reads the three fields of the signed-in account page. */
private const val READ_ACCOUNT = """(function() {
  function value(id) { var field = document.getElementById(id); return field ? field.value : ''; }
  return { user: value('turnusername'), password: value('turnpassword'), servers: value('turnserver') || value('turnservers') };
})()"""

/** Opens the sign-up or sign-in window of the page, as tapping its Dashboard link would. */
private const val OPEN_ACCOUNT = "if (typeof clickedDashbaord === 'function') { clickedDashbaord(); }"

/** Forgets any sign-in kept by pages shown inside the app. */
fun forgetWebSignIns() {
    WebStorage.getInstance().deleteAllData()
    CookieManager.getInstance().removeAllCookies(null)
}

/**
 * ExpressTURN's own website, so that the user creates or opens their account there: what they type
 * goes to ExpressTURN and the app does not read it. When asked, the app copies the call relay
 * credentials that the account page shows, and then forgets the sign-in.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ExpressTurnScreen(onBack: () -> Unit, onCredentials: (username: String, password: String, servers: String) -> Unit) {
    var page by remember { mutableStateOf<WebView?>(null) }
    var missing by remember { mutableStateOf(false) }
    BackHandler { page?.takeIf { it.canGoBack() }?.goBack() ?: onBack() }

    Screen(stringResource(R.string.ds_express_title), onBack = onBack) { modifier ->
        Column(modifier.imePadding()) {
            Text(
                stringResource(if (missing) R.string.ds_express_missing else R.string.ds_express_help),
                style = MaterialTheme.typography.bodySmall,
                color = if (missing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            AndroidView(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                if (ExpressTurn.isOwnPage(request.url.toString())) return false
                                // Anything else, such as a payment page, opens in the browser instead.
                                if (request.url.scheme == "https") {
                                    try {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, request.url))
                                    } catch (_: ActivityNotFoundException) {
                                        // No browser: the link simply does nothing.
                                    }
                                }
                                return true
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                if (ExpressTurn.isOwnPage(url)) view.evaluateJavascript(OPEN_ACCOUNT, null)
                            }
                        }
                        loadUrl(ExpressTurn.HOME)
                        page = this
                    }
                },
                onRelease = {
                    page = null
                    it.destroy()
                },
            )
            Button(
                onClick = {
                    val view = page ?: return@Button
                    if (!ExpressTurn.isOwnPage(view.url.orEmpty())) return@Button
                    view.evaluateJavascript(READ_ACCOUNT) { result ->
                        val account = runCatching { JSONObject(result) }.getOrNull()
                        val username = account?.optString("user").orEmpty()
                        val password = account?.optString("password").orEmpty()
                        if (username.isBlank() || password.isBlank()) {
                            missing = true
                        } else {
                            forgetWebSignIns()
                            onCredentials(username, password, account?.optString("servers").orEmpty())
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            ) { Text(stringResource(R.string.ds_express_use)) }
        }
    }
}
