package com.yajarvis.launcher

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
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
    private var currentDisplayTitle: String = "YaJarvis"
    private var remoteVolume: RemoteVolumeController? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySpeakerWebBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = SecretStore(this)

        speakerId = intent.getStringExtra(EXTRA_ID).orEmpty()
        baseUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "YaJarvis" }
        currentDisplayTitle = title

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
                installVolumeSyncHook()
                syncHouseName()
                remoteVolume?.refreshFromSpeaker()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (b.webView.canGoBack()) b.webView.goBack() else finish()
            }
        })

        if (baseUrl.isNotBlank()) {
            remoteVolume = RemoteVolumeController(
                activity = this,
                baseUrl = baseUrl,
                initialTitle = title,
                scope = scope,
                onUnauthorized = {
                    Toast.makeText(this, R.string.volume_login_required, Toast.LENGTH_SHORT).show()
                },
            )
            b.webView.addJavascriptInterface(VolumeJsBridge(), "YaJarvisHubBridge")
            b.webView.loadUrl(baseUrl)
        }
    }

    private inner class VolumeJsBridge {
        @JavascriptInterface
        fun onVolumeUpdate(percent: Int, fineStepsState: Int, fromUserSet: Boolean) {
            if (percent !in 0..100) return
            val fineHint = when (fineStepsState) {
                1 -> true
                0 -> false
                else -> null
            }
            remoteVolume?.onWebVolumeUpdate(percent, fineHint, fromUserSet)
        }
    }

    private fun installVolumeSyncHook() {
        b.webView.evaluateJavascript(VOLUME_SYNC_HOOK_JS, null)
    }

    override fun onResume() {
        super.onResume()
        if (store.hardwareVolumeEnabled) {
            remoteVolume?.start()
        } else {
            remoteVolume?.stop()
        }
    }

    override fun onPause() {
        remoteVolume?.stop()
        if (baseUrl.isNotBlank() && store.mediaNotificationEnabled) {
            MediaPlaybackService.syncSpeakerIfPlayingNow(applicationContext, speakerId, baseUrl, currentDisplayTitle)
        }
        super.onPause()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (store.hardwareVolumeEnabled && remoteVolume?.handleVolumeKeyDown(keyCode) == true) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (store.hardwareVolumeEnabled && remoteVolume?.handleVolumeKeyUp(keyCode) == true) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun syncHouseName() {
        if (speakerId.isBlank() || baseUrl.isBlank()) return
        scope.launch(Dispatchers.IO) {
            val name = SpeakerApi.fetchHouseName(baseUrl) ?: return@launch
            store.setCachedHouseName(speakerId, name)
            runOnUiThread {
                val display = store.getAlias(speakerId).ifBlank { name }
                currentDisplayTitle = display
                if (store.getAlias(speakerId).isBlank()) {
                    b.tvTitle.text = name
                }
                remoteVolume?.updateTitle(display)
            }
        }
    }

    override fun onDestroy() {
        remoteVolume?.release()
        remoteVolume = null
        scope.cancel()
        b.webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"

        private val VOLUME_SYNC_HOOK_JS = """
            (function() {
              if (window.__yjHubVolHooked || typeof window.fetch !== 'function') return;
              window.__yjHubVolHooked = true;
              var origFetch = window.fetch;
              window.fetch = function(input, init) {
                var rawUrl = '';
                try {
                  rawUrl = typeof input === 'string' ? input : (input && input.url) || '';
                } catch (e) {}
                var p = origFetch.apply(this, arguments);
                try {
                  var u = new URL(rawUrl, location.origin);
                  if (u.origin === location.origin) {
                    var path = u.pathname;
                    if (path === '/api/speaker/volume' || path === '/api/journal' || path === '/api/state') {
                      p.then(function(res) {
                        if (!res || !res.ok || !window.YaJarvisHubBridge) return;
                        res.clone().json().then(function(d) {
                          if (!d) return;
                          var pct = -1;
                          var fine = -1;
                          var fromSet = false;
                          if (path === '/api/speaker/volume') {
                            pct = typeof d.percent === 'number' ? d.percent : (typeof d.volume === 'number' && d.volume >= 0 ? d.volume * 10 : -1);
                            fromSet = true;
                          } else if (path === '/api/journal') {
                            pct = typeof d.volume_pct === 'number' && d.volume_pct >= 0 ? d.volume_pct : (typeof d.volume === 'number' && d.volume >= 0 ? d.volume * 10 : -1);
                          } else if (path === '/api/state') {
                            var sp = d.speaker;
                            if (sp) {
                              pct = typeof sp.volume_pct === 'number' && sp.volume_pct >= 0 ? sp.volume_pct : (typeof sp.volume === 'number' && sp.volume >= 0 ? sp.volume * 10 : -1);
                            }
                            var st = d.standalone;
                            fine = st ? ((!st.alice_running && !st.timers_ringing) ? 1 : 0) : 0;
                          }
                          if (pct >= 0 && pct <= 100) {
                            window.YaJarvisHubBridge.onVolumeUpdate(Math.round(pct), fine, fromSet);
                          }
                        }).catch(function() {});
                      }).catch(function() {});
                    }
                  }
                } catch (e) {}
                return p;
              };
            })();
        """.trimIndent()
    }
}
