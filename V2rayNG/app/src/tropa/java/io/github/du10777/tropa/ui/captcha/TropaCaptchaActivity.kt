package io.github.du10777.tropa.ui.captcha

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.gson.JsonParser
import com.v2ray.ang.R
import com.v2ray.ang.ui.base.BaseComponentActivity
import io.github.du10777.tropa.data.TurnStart
import io.github.du10777.tropa.service.CaptchaIpc
import io.github.du10777.tropa.service.CaptchaPrompt
import io.github.du10777.tropa.service.WatchPhase
import io.github.du10777.tropa.service.WatchStateStore
import io.github.du10777.tropa.ui.common.TropaTopBar
import io.github.du10777.tropa.ui.theme.TropaColors
import io.github.du10777.tropa.ui.theme.TropaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * The captcha screen (design §3а, stage 7): opened from the captcha notification or the
 * "Подтвердить" button of the main screen (CaptchaNotice). An Activity, because the VPN service
 * cannot show a WebView. Tropa is outside its own VPN, so the page and the picture load directly.
 *
 * - `redirect`: the VK page in a WebView; [CaptchaJs] catches the `success_token` of
 *   `captchaNotRobot.check` and hands it over.
 * - `image`: the picture and a field for its text.
 *
 * The answer goes to the watchdog in `:daemon` ([CaptchaIpc]); the screen closes after the answer,
 * after "Не сейчас" (a refusal) and when the watchdog no longer waits for a captcha.
 */
class TropaCaptchaActivity : BaseComponentActivity() {
    private var prompt by mutableStateOf(current())

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = WatchStateStore.read()
            if (state?.phase != WatchPhase.BYPASS_CAPTCHA) return finish()
            state.captcha?.let { prompt = it }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) prompt?.let { CaptchaIpc.shown(this, it.kind) }
        ContextCompat.registerReceiver(this, receiver, IntentFilter(WatchStateStore.ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(receiver) }
        super.onDestroy()
    }

    private fun solve(answer: String) {
        if (answer.isBlank()) return
        CaptchaIpc.solve(this, prompt?.id ?: 0L, answer.trim())
        finish()
    }

    private fun refuse() {
        CaptchaIpc.refuse(this, prompt?.id ?: 0L)
        finish()
    }

    @Composable
    override fun ScreenContent() {
        TropaTheme {
            CaptchaScreen(
                prompt = prompt,
                onSolve = ::solve,
                onRefuse = ::refuse,
                onClose = ::finish,
                page = { url, modifier -> CaptchaWebView(url, ::solve, modifier) },
                image = { url -> loadImage(url) },
            )
        }
    }

    companion object {
        /** The captcha the watchdog waits for, or null (none any more). */
        fun current(): CaptchaPrompt? = WatchStateStore.read()
            ?.takeIf { it.phase == WatchPhase.BYPASS_CAPTCHA }
            ?.captcha
            ?.takeIf { it.kind in TurnStart.Captcha.KINDS && TurnStart.Captcha.allowedUrl(it.url) }

        fun open(context: Context) {
            context.startActivity(Intent(context, TropaCaptchaActivity::class.java))
        }

        private const val MAX_IMAGE_BYTES = 2 * 1024 * 1024

        suspend fun loadImage(url: String): ImageBitmap? = withContext(Dispatchers.IO) {
            runCatching {
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                try {
                    val bytes = connection.inputStream.use { input -> input.readNBytesCompat(MAX_IMAGE_BYTES) }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                } finally {
                    connection.disconnect()
                }
            }.getOrNull()
        }

        private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (out.size() < limit) {
                val n = read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }
    }
}

/**
 * The captcha screen: the page slot ([page], a WebView in the app) for `redirect`, the picture
 * (loaded by [image]) and a field for `image`.
 */
@Composable
fun CaptchaScreen(
    prompt: CaptchaPrompt?,
    onSolve: (String) -> Unit,
    onRefuse: () -> Unit,
    onClose: () -> Unit,
    page: @Composable (url: String, modifier: Modifier) -> Unit,
    image: suspend (url: String) -> ImageBitmap?,
) {
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.systemBarsPadding()) {
            TropaTopBar(stringResource(R.string.tropa_captcha_title), onBack = onClose)
            val url = prompt?.url
            when {
                prompt == null || url == null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.tropa_captcha_none), fontSize = 15.sp)
                    Button(onClick = onClose) { Text(stringResource(R.string.tropa_captcha_close)) }
                }

                prompt.kind == TurnStart.Captcha.REDIRECT -> Column(Modifier.fillMaxSize()) {
                    Hint(stringResource(R.string.tropa_captcha_redirect_hint))
                    page(url, Modifier.weight(1f).fillMaxWidth())
                    Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onRefuse) { Text(stringResource(R.string.tropa_captcha_refuse)) }
                    }
                }

                else -> ImageCaptcha(url, onSolve, onRefuse, image)
            }
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        fontSize = 14.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun ColumnScope.ImageCaptcha(url: String, onSolve: (String) -> Unit, onRefuse: () -> Unit, image: suspend (String) -> ImageBitmap?) {
    var bitmap by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(url) { mutableStateOf(false) }
    var answer by remember(url) { mutableStateOf("") }
    LaunchedEffect(url) {
        bitmap = image(url)
        failed = bitmap == null
    }
    Hint(stringResource(R.string.tropa_captcha_image_hint))
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(96.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            val shown = bitmap
            if (shown != null) {
                Image(shown, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(8.dp))
            } else if (failed) {
                Text(stringResource(R.string.tropa_captcha_image_failed), fontSize = 13.sp, color = TropaColors.Problem)
            }
        }
        OutlinedTextField(
            value = answer,
            onValueChange = { answer = it.take(32) },
            label = { Text(stringResource(R.string.tropa_captcha_image_field)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onSolve(answer) }),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            TextButton(onClick = onRefuse) { Text(stringResource(R.string.tropa_captcha_refuse)) }
            Button(
                onClick = { onSolve(answer) },
                enabled = answer.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = TropaColors.Info),
            ) { Text(stringResource(R.string.tropa_captcha_send)) }
        }
    }
}

/** The VK page with the [CaptchaJs] interceptor; the token goes to [onToken] once, on the main thread. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun CaptchaWebView(url: String, onToken: (String) -> Unit, modifier: Modifier) {
    // A new captcha (another guest in the queue) gets a new WebView: the old page must not answer it.
    androidx.compose.runtime.key(url) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                val main = Handler(Looper.getMainLooper())
                var done = false
                addJavascriptInterface(object {
                    @JavascriptInterface
                    fun onResponse(requestUrl: String?, body: String?) {
                        val token = CaptchaJs.tokenFrom(requestUrl, body) ?: return
                        main.post {
                            // Only the captcha's own site may answer: a page it navigated away to may not.
                            if (!done && TurnStart.Captcha.sameSite(url, this@apply.url)) {
                                done = true
                                onToken(token)
                            }
                        }
                    }
                }, CaptchaJs.BRIDGE)
                webViewClient = object : WebViewClient() {
                    // https only (review 29a п. 4): no javascript:, intent:, file: or plain http pages.
                    override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean =
                        !TurnStart.Captcha.allowedUrl(request.url?.toString())

                    override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                        view.evaluateJavascript(CaptchaJs.SCRIPT, null)
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        view.evaluateJavascript(CaptchaJs.SCRIPT, null)
                    }
                }
                if (TurnStart.Captcha.allowedUrl(url)) loadUrl(url)
            }
        },
    )
    }
}

/**
 * The interceptor of the captcha page (by the pattern of qWDTT `CaptchaWebViewManager.kt:70-117`):
 * wraps `fetch` and `XMLHttpRequest`, hands every answer of `captchaNotRobot.check` to the bridge;
 * [tokenFrom] picks `response.success_token` out of it.
 */
object CaptchaJs {
    const val BRIDGE = "TropaCaptcha"
    const val METHOD = "captchaNotRobot.check"

    val SCRIPT = """
        (function () {
          if (window.__tropaCaptcha) return;
          window.__tropaCaptcha = true;
          function pass(url, text) {
            try {
              if (String(url).indexOf('$METHOD') < 0) return;
              window.$BRIDGE.onResponse(String(url), String(text));
            } catch (e) {}
          }
          if (window.fetch) {
            var originalFetch = window.fetch;
            window.fetch = function (input, init) {
              var url = (typeof input === 'string') ? input : (input && input.url);
              return originalFetch.apply(this, arguments).then(function (response) {
                try { response.clone().text().then(function (text) { pass(url, text); }); } catch (e) {}
                return response;
              });
            };
          }
          var open = XMLHttpRequest.prototype.open;
          var send = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.open = function (method, url) {
            this.__tropaUrl = url;
            return open.apply(this, arguments);
          };
          XMLHttpRequest.prototype.send = function () {
            var request = this;
            request.addEventListener('load', function () {
              try { pass(request.__tropaUrl, request.responseText); } catch (e) {}
            });
            return send.apply(this, arguments);
          };
        })();
    """.trimIndent()

    /** The token of a `captchaNotRobot.check` answer (`{"response":{"status":"OK","success_token":"…"}}`), else null. */
    fun tokenFrom(url: String?, body: String?): String? {
        if (url == null || !url.contains(METHOD) || body.isNullOrEmpty()) return null
        val response = runCatching { JsonParser.parseString(body).asJsonObject.getAsJsonObject("response") }.getOrNull() ?: return null
        val status = response.get("status")?.takeIf { it.isJsonPrimitive }?.asString
        if (status != null && status != "OK") return null
        return response.get("success_token")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }
    }
}
