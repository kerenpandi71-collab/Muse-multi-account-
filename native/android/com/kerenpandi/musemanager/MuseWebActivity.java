package com.kerenpandi.musemanager;

import android.app.Activity;
import android.os.Bundle;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.graphics.Color;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Locale;

public class MuseWebActivity extends Activity {
    public static final String EXTRA_PROFILE_ID = "profile_id";
    public static final String EXTRA_PROFILE_LABEL = "profile_label";
    public static final String EXTRA_PROFILES = "profiles_json";
    private static final String MUSE_URL = "https://muse.ai/";
    private final ArrayList<Integer> profileIds = new ArrayList<>();
    private final ArrayList<String> profileLabels = new ArrayList<>();
    private int currentIndex = 0;
    private WebView webView;
    private LinearLayout root;
    private LinearLayout chipRow;
    private TextView titleView;
    private GestureDetector gestureDetector;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int requestedId = getIntent().getIntExtra(EXTRA_PROFILE_ID, -1);
        String requestedLabel = getIntent().getStringExtra(EXTRA_PROFILE_LABEL);
        if (requestedLabel == null) requestedLabel = "Profil";
        readProfiles(getIntent().getStringExtra(EXTRA_PROFILES), requestedId, requestedLabel);
        for (int i = 0; i < profileIds.size(); i++) {
            if (profileIds.get(i) == requestedId) { currentIndex = i; break; }
        }

        Window window = getWindow();
        window.setStatusBarColor(Color.rgb(16, 19, 28));
        window.setNavigationBarColor(Color.rgb(16, 19, 28));
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setFitsSystemWindows(true);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(Color.rgb(16, 19, 28));
        header.setPadding(dp(10), dp(5), dp(10), dp(8));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleView = new TextView(this);
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(14);
        titleView.setTypeface(null, android.graphics.Typeface.BOLD);
        titleRow.addView(titleView, new LinearLayout.LayoutParams(0, dp(36), 1));
        TextView hint = new TextView(this);
        hint.setText("GESER ↔");
        hint.setTextColor(Color.rgb(184, 166, 255));
        hint.setTextSize(10);
        titleRow.addView(hint);
        header.addView(titleRow);

        HorizontalScrollView scroller = new HorizontalScrollView(this);
        scroller.setHorizontalScrollBarEnabled(false);
        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        scroller.addView(chipRow);
        header.addView(scroller, new LinearLayout.LayoutParams(-1, dp(42)));
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
        rebuildProfileChips();
        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                if (Math.abs(e2.getX() - e1.getX()) > dp(70) && Math.abs(velocityX) > dp(250)) {
                    if (e2.getX() < e1.getX()) selectProfile(currentIndex + 1);
                    else selectProfile(currentIndex - 1);
                    return true;
                }
                return false;
            }
        });

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            showMessage("Multi-Profile belum didukung", "Perbarui Android System WebView agar setiap akun memiliki sesi terpisah. Demi keamanan, aplikasi tidak akan membuka akun dalam sesi bersama.");
            return;
        }
        createProfileWebView();
    }

    private void readProfiles(String json, int fallbackId, String fallbackLabel) {
        try {
            JSONArray array = new JSONArray(json == null ? "[]" : json);
            for (int i = 0; i < array.length() && i < 100; i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                int id = item.optInt("id", -1);
                if (id < 1 || id > 100) continue;
                profileIds.add(id);
                profileLabels.add(item.optString("label", "Profil " + id));
            }
        } catch (Exception ignored) { }
        if (profileIds.isEmpty()) {
            profileIds.add(fallbackId);
            profileLabels.add(fallbackLabel);
        }
    }

    private void rebuildProfileChips() {
        chipRow.removeAllViews();
        for (int i = 0; i < profileIds.size(); i++) {
            final int index = i;
            Button chip = new Button(this);
            chip.setAllCaps(false);
            chip.setText(profileLabels.get(i));
            chip.setTextSize(11);
            chip.setMinHeight(dp(36));
            chip.setMinimumHeight(dp(36));
            chip.setPadding(dp(10), 0, dp(10), 0);
            chip.setTextColor(i == currentIndex ? Color.WHITE : Color.rgb(205, 207, 220));
            chip.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                i == currentIndex ? Color.rgb(112, 79, 226) : Color.rgb(39, 44, 59)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(36));
            lp.setMargins(0, 0, dp(7), 0);
            chipRow.addView(chip, lp);
            chip.setOnClickListener(v -> selectProfile(index));
        }
        if (titleView != null && currentIndex < profileLabels.size()) {
            titleView.setText(profileLabels.get(currentIndex) + "  ·  Muse AI");
        }
    }

    private void selectProfile(int index) {
        if (index < 0 || index >= profileIds.size() || index == currentIndex) return;
        currentIndex = index;
        rebuildProfileChips();
        if (webView != null) {
            if (webView.getParent() instanceof ViewGroup) ((ViewGroup) webView.getParent()).removeView(webView);
            webView.destroy();
            webView = null;
        }
        createProfileWebView();
    }

    private void createProfileWebView() {
        int profileId = profileIds.get(currentIndex);
        WebView web = new WebView(this);
        try {
            WebViewCompat.setProfile(web, String.format(Locale.US, "muse_profile_%03d", profileId));
        } catch (Exception error) {
            web.destroy();
            showMessage("Sesi profil tidak tersedia", "WebView gagal membuka sesi terpisah untuk akun ini. Perbarui Android System WebView lalu coba lagi.");
            return;
        }
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setLoadsImagesAutomatically(true);
        web.getSettings().setJavaScriptCanOpenWindowsAutomatically(false);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.setOnTouchListener((v, event) -> {
            gestureDetector.onTouchEvent(event);
            return false;
        });
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1f));
        webView = web;
        web.loadUrl(MUSE_URL);
    }

    private void showMessage(String title, String message) {
        TextView body = new TextView(this);
        body.setText(title + "\n\n" + message);
        body.setTextSize(15);
        body.setTextColor(Color.rgb(35, 38, 49));
        body.setPadding(dp(22), dp(24), dp(22), dp(24));
        root.addView(body, new LinearLayout.LayoutParams(-1, -2));
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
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
