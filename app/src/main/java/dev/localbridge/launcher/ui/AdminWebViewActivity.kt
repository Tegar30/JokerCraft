package dev.localbridge.launcher.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import dev.localbridge.launcher.R
import dev.localbridge.launcher.data.LauncherPrefs
import dev.localbridge.launcher.net.PortProbe

class AdminWebViewActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var prefs: LauncherPrefs
    private lateinit var pinToggleContainer: LinearLayout
    private lateinit var tvToolbarPin: TextView
    private lateinit var ivToolbarPinEye: ImageView
    private lateinit var webViewProgress: ProgressBar
    private lateinit var webViewErrorContainer: LinearLayout
    private lateinit var tvWebViewErrorDetail: TextView
    private lateinit var tvWebViewErrorTech: TextView
    private lateinit var btnWebViewBack: MaterialButton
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

        pinToggleContainer = findViewById(R.id.pinToggleContainer)
        tvToolbarPin = findViewById(R.id.tvToolbarPin)
        ivToolbarPinEye = findViewById(R.id.ivToolbarPinEye)
        webViewProgress = findViewById(R.id.webViewProgress)
        webViewErrorContainer = findViewById(R.id.webViewErrorContainer)
        tvWebViewErrorDetail = findViewById(R.id.tvWebViewErrorDetail)
        tvWebViewErrorTech = findViewById(R.id.tvWebViewErrorTech)
        btnWebViewBack = findViewById(R.id.btnWebViewBack)
        btnWebViewRetry = findViewById(R.id.btnWebViewRetry)

        renderToolbarPin(pin)
        pinToggleContainer.setOnClickListener {
            isPinVisible = !isPinVisible
            renderToolbarPin(pin)
        }

        findViewById<MaterialButton>(R.id.btnBackMain).setOnClickListener { finish() }
        btnWebViewBack.setOnClickListener { finish() }
        findViewById<MaterialButton>(R.id.btnToolbarCopyPin).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Admin PIN", pin))
            Toast.makeText(this, R.string.toast_pin_copied, Toast.LENGTH_SHORT).show()
        }

        webView = findViewById(R.id.webViewAdmin)
        webView.setBackgroundColor(androidx.core.content.ContextCompat.getColor(this, R.color.bg_base))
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
                    tvWebViewErrorDetail.text = getString(R.string.webview_error_msg)
                    if (desc.isNotBlank()) {
                        tvWebViewErrorTech.text = desc
                        tvWebViewErrorTech.visibility = View.VISIBLE
                    } else {
                        tvWebViewErrorTech.text = ""
                        tvWebViewErrorTech.visibility = View.GONE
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
            webView.loadUrl(adminUrl())
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (this@AdminWebViewActivity::webView.isInitialized && webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            },
        )

        webView.loadUrl(adminUrl())
    }

    private fun renderToolbarPin(pin: String) {
        tvToolbarPin.text = if (isPinVisible) {
            getString(R.string.webview_pin_shown, pin)
        } else {
            getString(R.string.webview_pin_hidden)
        }
        ivToolbarPinEye.setImageResource(
            if (isPinVisible) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
        )
    }

    private fun isAllowedAdminOrigin(uri: Uri): Boolean {
        val schemeOk = uri.scheme.equals("http", ignoreCase = true)
        val hostOk = uri.host == ADMIN_HOST
        val portOk = uri.port == PortProbe.ADMIN_PORT
        return schemeOk && hostOk && portOk
    }

    override fun onDestroy() {
        if (this::webView.isInitialized) {
            try {
                webView.stopLoading()
                webView.webChromeClient = null
                webView.webViewClient = WebViewClient()
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
            } catch (_: Throwable) {
                // Best-effort WebView teardown
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val ADMIN_HOST = "127.0.0.1"
        private fun adminUrl(): String = "http://$ADMIN_HOST:${PortProbe.ADMIN_PORT}/"
    }
}
