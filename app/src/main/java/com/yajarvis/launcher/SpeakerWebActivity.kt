package com.yajarvis.launcher

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.yajarvis.launcher.databinding.ActivitySpeakerWebBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SpeakerWebActivity : AppCompatActivity() {
    private lateinit var b: ActivitySpeakerWebBinding
    private lateinit var store: SecretStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var speakerId: String = ""
    private var baseUrl: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySpeakerWebBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = SecretStore(this)

        speakerId = intent.getStringExtra(EXTRA_ID).orEmpty()
        baseUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "YaJarvis" }

        b.tvTitle.text = title
        b.tvSubtitle.text = baseUrl
        b.btnBack.setOnClickListener { finish() }
        b.btnReload.setOnClickListener { b.webView.reload() }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(b.webView, true)
        }

        b.webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            mediaPlaybackRequiresUserGesture = false
        }

        b.webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                b.progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                b.progressBar.progress = newProgress
            }
        }

        b.webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                syncHouseName()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (b.webView.canGoBack()) b.webView.goBack() else finish()
            }
        })

        if (baseUrl.isNotBlank()) {
            b.webView.loadUrl(baseUrl)
        }
    }

    private fun syncHouseName() {
        if (speakerId.isBlank() || baseUrl.isBlank()) return
        scope.launch(Dispatchers.IO) {
            val pwd = store.loadPanelPassword()
            val name = SpeakerApi.fetchHouseName(baseUrl, pwd) ?: return@launch
            store.setCachedHouseName(speakerId, name)
            runOnUiThread {
                if (store.getAlias(speakerId).isBlank()) {
                    b.tvTitle.text = name
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        b.webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
    }
}
