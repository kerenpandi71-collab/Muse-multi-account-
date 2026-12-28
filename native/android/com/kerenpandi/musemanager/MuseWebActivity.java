package com.kerenpandi.musemanager;

import android.app.Activity;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ContentValues;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import java.io.OutputStream;
import android.content.Context;
import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.URLUtil;
import android.os.Environment;
import android.widget.Toast;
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
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import androidx.core.view.WindowCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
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
    private Button sidebarToggle;
    private boolean sidebarVisible = false;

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
        WindowCompat.setDecorFitsSystemWindows(window, false);
        window.setStatusBarColor(Color.rgb(16, 19, 28));
        window.setNavigationBarColor(Color.rgb(16, 19, 28));
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window.setNavigationBarContrastEnforced(false);
            window.setStatusBarContrastEnforced(false);
        }

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setFocusableInTouchMode(true);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            view.setPadding(0, bars.top, 0, bars.bottom);
            return insets;
        });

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
        titleView.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(titleView, new LinearLayout.LayoutParams(0, dp(42), 1));

        sidebarToggle = new Button(this);
        sidebarToggle.setAllCaps(false);
        sidebarToggle.setText("☰  Profil");
        sidebarToggle.setTextSize(11);
        sidebarToggle.setTextColor(Color.WHITE);
        sidebarToggle.setPadding(dp(15), 0, dp(15), 0);
        sidebarToggle.setMinHeight(dp(38));
        sidebarToggle.setMinimumHeight(dp(38));
        sidebarToggle.setBackground(pillBackground(Color.rgb(112, 79, 226)));
        sidebarToggle.setOnClickListener(v -> {
            sidebarVisible = !sidebarVisible;
            profileScroller.setVisibility(sidebarVisible ? View.VISIBLE : View.GONE);
            statusView.setVisibility(sidebarVisible ? View.VISIBLE : View.GONE);
            sidebarToggle.setText(sidebarVisible ? "✕  Tutup" : "☰  Profil");
        });
        titleRow.addView(sidebarToggle, new LinearLayout.LayoutParams(-2, dp(38)));
        header.addView(titleRow);

        profileScroller = new HorizontalScrollView(this);
        profileScroller.setHorizontalScrollBarEnabled(false);
        profileScroller.setFillViewport(false);
        profileScroller.setClipToPadding(false);
        profileScroller.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        profileScroller.setVisibility(View.GONE);
        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        profileScroller.addView(chipRow, new HorizontalScrollView.LayoutParams(-2, dp(46)));
        LinearLayout.LayoutParams scrollerLp = new LinearLayout.LayoutParams(-1, dp(46));
        scrollerLp.topMargin = dp(7);
        header.addView(profileScroller, scrollerLp);

        statusView = new TextView(this);
        statusView.setTextColor(Color.rgb(184, 166, 255));
        statusView.setTextSize(10);
        statusView.setText("Pilih profil untuk berpindah akun");
        statusView.setVisibility(View.GONE);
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
        web.addJavascriptInterface(new BlobDownloadBridge(), "MuseDownloadBridge");
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                view.evaluateJavascript("(function(){if(window.__museDownloadHook)return;window.__museDownloadHook=true;document.addEventListener('click',function(e){var a=e.target&&e.target.closest?e.target.closest('a[download],a[href^=\"blob:\"],a[href^=\"data:\"]'):null;if(!a)return;var h=a.href||'';if(h.indexOf('blob:')===0||h.indexOf('data:')===0){e.preventDefault();fetch(h).then(function(r){return r.blob()}).then(function(b){var f=new FileReader();f.onload=function(){window.MuseDownloadBridge.save(f.result,a.download||'muse-download',b.type||'application/octet-stream')};f.readAsDataURL(b)}).catch(function(){});}},true)})()", null);
            }
        });
        web.setWebChromeClient(new WebChromeClient());
        web.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimeType, long contentLength) {
                enqueueDownload(url, userAgent, contentDisposition, mimeType);
            }
        });
        web.loadUrl(MUSE_URL);
        return web;
    }

    private void enqueueDownload(String url, String userAgent, String contentDisposition, String mimeType) {
        try {
            if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
                Toast.makeText(this, "Tautan unduhan tidak didukung", Toast.LENGTH_LONG).show();
                return;
            }
            String fileName = URLUtil.guessFileName(url, contentDisposition, mimeType);
            DownloadManager manager = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (manager == null) {
                Toast.makeText(this, "Layanan unduhan Android tidak tersedia", Toast.LENGTH_LONG).show();
                return;
            }
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            request.setTitle(fileName);
            request.setDescription("Muse AI · Menyimpan ke folder Unduhan");
            request.setMimeType(mimeType == null || mimeType.isEmpty() ? "application/octet-stream" : mimeType);
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
            request.setAllowedOverMetered(true);
            request.setAllowedOverRoaming(false);
            if (userAgent != null && !userAgent.isEmpty()) request.addRequestHeader("User-Agent", userAgent);
            String cookie = CookieManager.getInstance().getCookie(url);
            if (cookie != null && !cookie.isEmpty()) request.addRequestHeader("Cookie", cookie);
            manager.enqueue(request);
            Toast.makeText(this, "Unduhan dimulai · " + fileName, Toast.LENGTH_LONG).show();
        } catch (Exception error) {
            Toast.makeText(this, "Gagal memulai unduhan: " + error.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private class BlobDownloadBridge {
        @JavascriptInterface public void save(String dataUrl, String fileName, String mimeType) {
            runOnUiThread(() -> saveBlobToDownloads(dataUrl, fileName, mimeType));
        }
    }
    private void saveBlobToDownloads(String dataUrl, String fileName, String mimeType) {
        String safeName = (fileName == null || fileName.trim().isEmpty() ? "muse-download" : fileName).replaceAll("[\\\\/:*?\"<>|]", "_");
        String type = mimeType == null || mimeType.isEmpty() ? "application/octet-stream" : mimeType;
        String channelId = "muse_downloads";
        try {
            int comma = dataUrl == null ? -1 : dataUrl.indexOf(',');
            if (comma < 0) throw new IllegalArgumentException("Data unduhan tidak valid");
            byte[] bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
            values.put(MediaStore.Downloads.MIME_TYPE, type);
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IllegalStateException("Tidak dapat membuat file di folder Download");
            try (OutputStream output = getContentResolver().openOutputStream(uri)) { if (output == null) throw new IllegalStateException("Tidak dapat menulis file"); output.write(bytes); }
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (android.os.Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new NotificationChannel(channelId, "Unduhan Muse AI", NotificationManager.IMPORTANCE_DEFAULT));
            Notification.Builder n = android.os.Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, channelId) : new Notification.Builder(this);
            n.setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle(safeName).setContentText("Unduhan selesai · folder Download").setAutoCancel(true);
            nm.notify((int)(System.currentTimeMillis() & 0x7fffffff), n.build());
            Toast.makeText(this, "Tersimpan di Download · " + safeName, Toast.LENGTH_LONG).show();
        } catch (Exception error) { Toast.makeText(this, "Unduhan gagal: " + error.getMessage(), Toast.LENGTH_LONG).show(); }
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

    private android.graphics.drawable.Drawable pillBackground(int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(30));
        shape.setStroke(dp(1), Color.rgb(150, 128, 255));
        return shape;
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
