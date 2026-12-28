package com.kerenpandi.musemanager;

import android.app.Activity;
import android.os.Bundle;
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
import androidx.core.view.WindowCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;

public class MuseWebActivity extends Activity {
    public static final String EXTRA_PROFILE_ID = "profile_id";
    public static final String EXTRA_PROFILE_LABEL = "profile_label";
    public static final String EXTRA_PROFILES = "profiles_json";
    private static final String MUSE_URL = "https://muse.ai/";
    private final ArrayList<Integer> profileIds = new ArrayList<>();
    private final ArrayList<String> profileLabels = new ArrayList<>();
    private final HashMap<Integer, WebView> profileViews = new HashMap<>();
    private int currentIndex = 0;
    private LinearLayout root;
    private LinearLayout chipRow;
    private LinearLayout webContainer;
    private TextView titleView;
    private TextView statusView;
    private HorizontalScrollView profileScroller;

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
        WindowCompat.setDecorFitsSystemWindows(window, true);
        window.setStatusBarColor(Color.rgb(16, 19, 28));
        window.setNavigationBarColor(Color.rgb(16, 19, 28));
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setFocusableInTouchMode(true);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(Color.rgb(16, 19, 28));
        header.setPadding(dp(10), dp(5), dp(10), dp(8));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        Button previous = new Button(this);
        previous.setText("‹");
        previous.setTextSize(23);
        previous.setTextColor(Color.WHITE);
        previous.setAllCaps(false);
        previous.setPadding(0, 0, 0, 0);
        previous.setMinWidth(dp(42));
        previous.setOnClickListener(v -> selectProfile(currentIndex - 1));
        titleRow.addView(previous, new LinearLayout.LayoutParams(dp(42), dp(40)));

        titleView = new TextView(this);
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(14);
        titleView.setTypeface(null, android.graphics.Typeface.BOLD);
        titleView.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(titleView, new LinearLayout.LayoutParams(0, dp(40), 1));

        Button next = new Button(this);
        next.setText("›");
        next.setTextSize(23);
        next.setTextColor(Color.WHITE);
        next.setAllCaps(false);
        next.setPadding(0, 0, 0, 0);
        next.setMinWidth(dp(42));
        next.setOnClickListener(v -> selectProfile(currentIndex + 1));
        titleRow.addView(next, new LinearLayout.LayoutParams(dp(42), dp(40)));
        header.addView(titleRow);

        profileScroller = new HorizontalScrollView(this);
        profileScroller.setHorizontalScrollBarEnabled(false);
        profileScroller.setFillViewport(false);
        profileScroller.setClipToPadding(false);
        profileScroller.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        profileScroller.addView(chipRow, new HorizontalScrollView.LayoutParams(-2, dp(46)));
        header.addView(profileScroller, new LinearLayout.LayoutParams(-1, dp(46)));

        statusView = new TextView(this);
        statusView.setTextColor(Color.rgb(184, 166, 255));
        statusView.setTextSize(10);
        statusView.setText("Pilih profil untuk berpindah akun");
        header.addView(statusView);

        root.addView(header, new LinearLayout.LayoutParams(-1, -2));
        webContainer = new LinearLayout(this);
        webContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(webContainer, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(root);

        rebuildProfileChips();
        showSelectedProfile();
    }

    private void readProfiles(String json, int fallbackId, String fallbackLabel) {
        try {
            JSONArray array = new JSONArray(json == null ? "[]" : json);
            for (int i = 0; i < array.length() && i < 100; i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                int id = item.optInt("id", -1);
                if (id < 1 || id > 100 || profileIds.contains(id)) continue;
                profileIds.add(id);
                profileLabels.add(item.optString("label", "Profil " + id));
            }
        } catch (Exception ignored) { }
        if (profileIds.isEmpty() && fallbackId >= 1 && fallbackId <= 100) {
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
            chip.setText(String.format(Locale.US, "%02d · %s", profileIds.get(i), profileLabels.get(i)));
            chip.setTextSize(10);
            chip.setMinHeight(dp(40));
            chip.setMinimumHeight(dp(40));
            chip.setPadding(dp(9), 0, dp(9), 0);
            chip.setMaxWidth(dp(132));
            chip.setFocusable(true);
            chip.setClickable(true);
            chip.setTextColor(i == currentIndex ? Color.WHITE : Color.rgb(205, 207, 220));
            chip.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                i == currentIndex ? Color.rgb(112, 79, 226) : Color.rgb(39, 44, 59)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(40));
            lp.setMargins(0, 0, dp(7), 0);
            chipRow.addView(chip, lp);
            chip.setOnClickListener(v -> selectProfile(index));
        }
        if (titleView != null && currentIndex < profileLabels.size()) {
            titleView.setText(profileLabels.get(currentIndex) + "  ·  Muse AI");
        }
        if (currentIndex < profileLabels.size() && profileScroller != null) {
            profileScroller.post(() -> {
                View selected = chipRow.getChildAt(currentIndex);
                if (selected != null) profileScroller.smoothScrollTo(Math.max(0, selected.getLeft() - dp(70)), 0);
            });
        }
    }

    private void selectProfile(int index) {
        if (index < 0 || index >= profileIds.size() || index == currentIndex) return;
        currentIndex = index;
        rebuildProfileChips();
        showSelectedProfile();
    }

    private void showSelectedProfile() {
        int profileId = profileIds.get(currentIndex);
        WebView selected = profileViews.get(profileId);
        if (selected == null) {
            selected = createProfileWebView(profileId);
            if (selected == null) return;
            profileViews.put(profileId, selected);
        }
        if (selected.getParent() instanceof ViewGroup) {
            ((ViewGroup) selected.getParent()).removeView(selected);
        }
        webContainer.removeAllViews();
        webContainer.addView(selected, new LinearLayout.LayoutParams(-1, -1));
        statusView.setText("Akun aktif: " + profileLabels.get(currentIndex) + "  ·  Geser daftar akun di atas");
    }

    private WebView createProfileWebView(int profileId) {
        WebView web = new WebView(this);
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            web.destroy();
            showUnsupportedMessage();
            return null;
        }
        try {
            WebViewCompat.setProfile(web, String.format(Locale.US, "muse_profile_%03d", profileId));
        } catch (Exception error) {
            web.destroy();
            showUnsupportedMessage();
            return null;
        }
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setLoadsImagesAutomatically(true);
        web.getSettings().setJavaScriptCanOpenWindowsAutomatically(false);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.loadUrl(MUSE_URL);
        return web;
    }

    private void showUnsupportedMessage() {
        webContainer.removeAllViews();
        TextView body = new TextView(this);
        body.setText("Fitur sesi akun terpisah belum didukung Android System WebView pada perangkat ini. Perbarui Android System WebView dari sumber resmi perangkat, lalu buka kembali aplikasi. Pemilih akun di atas tetap bisa digunakan, tetapi sesi terisolasi tidak dapat dijamin pada versi WebView ini.");
        body.setTextSize(15);
        body.setTextColor(Color.rgb(35, 38, 49));
        body.setPadding(dp(22), dp(24), dp(22), dp(24));
        webContainer.addView(body, new LinearLayout.LayoutParams(-1, -2));
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        WebView active = profileViews.get(profileIds.get(currentIndex));
        if (active != null && active.canGoBack()) active.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        for (WebView web : profileViews.values()) {
            if (web.getParent() instanceof ViewGroup) {
                ((ViewGroup) web.getParent()).removeView(web);
            }
            web.destroy();
        }
        profileViews.clear();
        super.onDestroy();
    }
}
