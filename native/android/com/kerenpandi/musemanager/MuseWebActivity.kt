package com.kerenpandi.musemanager

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

class MuseWebActivity : Activity() {
    companion object {
        const val EXTRA_PROFILE_ID = "profile_id"
        const val EXTRA_PROFILE_LABEL = "profile_label"
        private const val MUSE_URL = "https://www.meta.ai/"
    }

    private var webView: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(EXTRA_PROFILE_ID, -1)
        val label = intent.getStringExtra(EXTRA_PROFILE_LABEL) ?: "Profil"
        if (id !in 1..100) {
            finish()
            return
        }

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            showMessage(label, "Android System WebView perangkat ini belum mendukung sesi multi-profil. Perbarui System WebView lalu coba lagi. Demi keamanan, login tidak dibuka dalam sesi bersama.")
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF10131C.toInt())
        }
        val header = TextView(this).apply {
            text = "$label  ·  Sesi terpisah"
            textSize = 15f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(18, 16, 18, 16)
        }
        root.addView(header, LinearLayout.LayoutParams(-1, -2))
        val web = WebView(this)
        try {
            // Assign the profile before attaching the WebView or navigating.
            WebViewCompat.setProfile(web, "muse_profile_%03d".format(id))
        } catch (error: Exception) {
            web.destroy()
            showMessage(label, "Sesi terpisah tidak tersedia: ${error.localizedMessage ?: "fitur tidak didukung"}. Login tidak dibuka agar cookie tidak tercampur.")
            return
        }
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.loadsImagesAutomatically = true
        web.settings.javaScriptCanOpenWindowsAutomatically = false
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        root.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        webView = web
        web.loadUrl(MUSE_URL)
    }

    private fun showMessage(title: String, message: String) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 30, 24, 24)
            setBackgroundColor(0xFF10131C.toInt())
        }
        root.addView(TextView(this).apply {
            text = title
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
        })
        root.addView(TextView(this).apply {
            text = message
            textSize = 15f
            setTextColor(0xFFD4D5DF.toInt())
            setPadding(0, 18, 0, 0)
        })
        setContentView(root)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val web = webView
        if (web?.canGoBack() == true) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        webView?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        webView = null
        super.onDestroy()
    }
}
