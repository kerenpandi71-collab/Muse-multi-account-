package com.kerenpandi.musemanager;

import android.app.Activity;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import java.util.Locale;

public class MuseWebActivity extends Activity {
    public static final String EXTRA_PROFILE_ID = "profile_id";
    public static final String EXTRA_PROFILE_LABEL = "profile_label";
    private static final String MUSE_URL = "https://platform.muse.ai/login?return_to=%2F";
    private WebView webView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int id = getIntent().getIntExtra(EXTRA_PROFILE_ID, -1);
        String label = getIntent().getStringExtra(EXTRA_PROFILE_LABEL);
        if (label == null) label = "Profil";
        if (id < 1 || id > 100) { finish(); return; }

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            showMessage(label, "Android System WebView perangkat ini belum mendukung sesi multi-profil. Perbarui System WebView lalu coba lagi. Demi keamanan, login tidak dibuka dalam sesi bersama.");
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF10131C);
        TextView header = new TextView(this);
        header.setText(label + "  ·  Sesi terpisah");
        header.setTextSize(15f);
        header.setTextColor(0xFFFFFFFF);
        header.setPadding(18, 16, 18, 16);
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));

        WebView web = new WebView(this);
        try {
            WebViewCompat.setProfile(web, String.format(Locale.US, "muse_profile_%03d", id));
        } catch (Exception error) {
            web.destroy();
            showMessage(label, "Sesi terpisah tidak tersedia: " + error.getMessage() + ". Login tidak dibuka agar cookie tidak tercampur.");
            return;
        }
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setLoadsImagesAutomatically(true);
        web.getSettings().setJavaScriptCanOpenWindowsAutomatically(false);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(root);
        webView = web;
        web.loadUrl(MUSE_URL);
    }

    private void showMessage(String title, String message) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 30, 24, 24);
        root.setBackgroundColor(0xFF10131C);
        TextView heading = new TextView(this);
        heading.setText(title);
        heading.setTextSize(20f);
        heading.setTextColor(0xFFFFFFFF);
        root.addView(heading);
        TextView body = new TextView(this);
        body.setText(message);
        body.setTextSize(15f);
        body.setTextColor(0xFFD4D5DF);
        body.setPadding(0, 18, 0, 0);
        root.addView(body);
        setContentView(root);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            if (webView.getParent() instanceof ViewGroup) {
                ((ViewGroup) webView.getParent()).removeView(webView);
            }
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
