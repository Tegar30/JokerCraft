package dev.localbridge.launcher.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import dev.localbridge.launcher.R
import dev.localbridge.launcher.data.LauncherPrefs

class AdminWebViewActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var prefs: LauncherPrefs
    private lateinit var tvToolbarPin: TextView
    private lateinit var webViewProgress: ProgressBar
    private lateinit var webViewErrorContainer: LinearLayout
    private lateinit var tvWebViewErrorDetail: TextView
    private lateinit var btnWebViewRetry: MaterialButton

    private var isPinVisible = false
    private var hasMainFrameError = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_admin_webview)

        val rootLayout = findViewById<LinearLayout>(R.id.adminRootLayout)
        val initialLeft = rootLayout.paddingLeft
        val initialTop = rootLayout.paddingTop
        val initialRight = rootLayout.paddingRight
        val initialBottom = rootLayout.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(
                initialLeft + bars.left,
                initialTop + bars.top,
                initialRight + bars.right,
                initialBottom + bars.bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(rootLayout)

        prefs = LauncherPrefs(this)
        val pin = prefs.getOrCreateAdminPin()

        tvToolbarPin = findViewById(R.id.tvToolbarPin)
        webViewProgress = findViewById(R.id.webViewProgress)
        webViewErrorContainer = findViewById(R.id.webViewErrorContainer)
        tvWebViewErrorDetail = findViewById(R.id.tvWebViewErrorDetail)
        btnWebViewRetry = findViewById(R.id.btnWebViewRetry)

        renderToolbarPin(pin)
        tvToolbarPin.setOnClickListener {
            isPinVisible = !isPinVisible
            renderToolbarPin(pin)
        }

        findViewById<MaterialButton>(R.id.btnBackMain).setOnClickListener { finish() }
        findViewById<MaterialButton>(R.id.btnToolbarCopyPin).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Admin PIN", pin))
            Toast.makeText(this, "PIN copied", Toast.LENGTH_SHORT).show()
        }

        webView = findViewById(R.id.webViewAdmin)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    webViewProgress.visibility = View.VISIBLE
                    webViewProgress.progress = newProgress
                } else {
                    webViewProgress.visibility = View.GONE
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                hasMainFrameError = false
                webViewErrorContainer.visibility = View.GONE
                webView.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                webViewProgress.visibility = View.GONE
                if (!hasMainFrameError) {
                    webViewErrorContainer.visibility = View.GONE
                    webView.visibility = View.VISIBLE
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame == true) {
                    hasMainFrameError = true
                    webViewProgress.visibility = View.GONE
                    webView.visibility = View.GONE
                    webViewErrorContainer.visibility = View.VISIBLE
                    val desc = error?.description?.toString().orEmpty()
                    tvWebViewErrorDetail.text = if (desc.isNotBlank()) {
                        "Unable to connect to 127.0.0.1:8080 ($desc). Make sure the server is running."
                    } else {
                        "Unable to connect to 127.0.0.1:8080. Make sure the server is running."
                    }
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val url = request?.url ?: return true
                return !isAllowedAdminOrigin(url)
            }
        }

        btnWebViewRetry.setOnClickListener {
            hasMainFrameError = false
            webViewErrorContainer.visibility = View.GONE
            webView.visibility = View.VISIBLE
            webView.loadUrl(ADMIN_URL)
        }

        webView.loadUrl(ADMIN_URL)
    }

    private fun renderToolbarPin(pin: String) {
        tvToolbarPin.text = if (isPinVisible) "PIN: $pin" else "PIN: ••••••"
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    private fun isAllowedAdminOrigin(uri: Uri): Boolean {
        val schemeOk = uri.scheme.equals("http", ignoreCase = true)
        val hostOk = uri.host == "127.0.0.1"
        val portOk = uri.port == 8080
        return schemeOk && hostOk && portOk
    }

    companion object {
        private const val ADMIN_URL = "http://127.0.0.1:8080/"
    }
}
