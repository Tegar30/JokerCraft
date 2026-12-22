package dev.localbridge.launcher.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import dev.localbridge.launcher.R
import dev.localbridge.launcher.data.LauncherPrefs

class AdminWebViewActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var prefs: LauncherPrefs

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_admin_webview)

        prefs = LauncherPrefs(this)
        val pin = prefs.getOrCreateAdminPin()

        findViewById<TextView>(R.id.tvToolbarPin).text = "PIN: $pin"
        findViewById<Button>(R.id.btnBackMain).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnToolbarCopyPin).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Admin PIN", pin))
            Toast.makeText(this, "PIN disalin", Toast.LENGTH_SHORT).show()
        }

        webView = findViewById(R.id.webViewAdmin)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val url = request?.url ?: return true
                return !isAllowedAdminOrigin(url)
            }
        }
        webView.loadUrl(ADMIN_URL)
    }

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
