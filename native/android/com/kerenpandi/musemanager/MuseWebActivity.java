package com.kerenpandi.musemanager;

import android.app.Activity;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ContentValues;
import android.content.Intent;
import android.content.ActivityNotFoundException;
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
import android.webkit.ValueCallback;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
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
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.HashSet;
import java.util.Set;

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
    private FrameLayout contentFrame;
    private FrameLayout loadingOverlay;
    private TextView loadingTitle;
    private TextView networkView;
    private final Set<Integer> loadedProfiles = new HashSet<>();
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private TextView titleView;
    private TextView statusView;
    private HorizontalScrollView profileScroller;
    private Button sidebarToggle;
    private boolean sidebarVisible = false;
    private static final int FILE_CHOOSER_REQUEST = 7314;
    private ValueCallback<Uri[]> pendingFileChooser;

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

        networkView = new TextView(this);
        networkView.setTextSize(10);
        networkView.setTextColor(Color.rgb(184, 166, 255));
        networkView.setPadding(dp(5), 0, dp(8), 0);
        titleRow.addView(networkView, new LinearLayout.LayoutParams(-2, dp(42)));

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
        contentFrame = new FrameLayout(this);
        webContainer.addView(contentFrame, new LinearLayout.LayoutParams(-1, -1));
        root.addView(webContainer, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(root);

        WindowInsetsControllerCompat barsController = WindowCompat.getInsetsController(window, root);
        barsController.hide(WindowInsetsCompat.Type.systemBars());
        barsController.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);

        buildNativeLoadingOverlay();
        registerNetworkMonitor();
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
        if (selected.getParent() instanceof ViewGroup) {
            ((ViewGroup) selected.getParent()).removeView(selected);
        }
        contentFrame.removeAllViews();
        contentFrame.addView(selected, new FrameLayout.LayoutParams(-1, -1));
        if (!loadedProfiles.contains(profileId)) {
            if (loadingOverlay.getParent() instanceof ViewGroup) ((ViewGroup) loadingOverlay.getParent()).removeView(loadingOverlay);
            contentFrame.addView(loadingOverlay, new FrameLayout.LayoutParams(-1, -1));
            updateLoadingMessage();
        }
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
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                if (profileIds.get(currentIndex) == profileId && !loadedProfiles.contains(profileId)) updateLoadingMessage();
            }
            @Override public void onReceivedError(WebView view, android.webkit.WebResourceRequest request, android.webkit.WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request.isForMainFrame() && profileIds.get(currentIndex) == profileId) {
                    if (loadingTitle != null) loadingTitle.setText(getNetworkDescription() + " · Muse AI belum dapat dimuat. Periksa koneksi lalu coba lagi.");
                    if (loadingOverlay.getParent() == null && contentFrame.getChildCount() > 0) contentFrame.addView(loadingOverlay, new FrameLayout.LayoutParams(-1, -1));
                }
            }
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                loadedProfiles.add(profileId);
                if (profileIds.get(currentIndex) == profileId) hideLoadingOverlay();
                view.evaluateJavascript("(function(){if(window.__museDownloadHook)return;window.__museDownloadHook=true;document.addEventListener('click',function(e){var a=e.target&&e.target.closest?e.target.closest('a[download],a[href^=\"blob:\"],a[href^=\"data:\"]'):null;if(!a)return;var h=a.href||'';if(h.indexOf('blob:')===0||h.indexOf('data:')===0){e.preventDefault();fetch(h).then(function(r){return r.blob()}).then(function(b){var f=new FileReader();f.onload=function(){window.MuseDownloadBridge.save(f.result,a.download||'muse-download',b.type||'application/octet-stream')};f.readAsDataURL(b)}).catch(function(){});}},true)})()", null);
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (pendingFileChooser != null) {
                    pendingFileChooser.onReceiveValue(null);
                    pendingFileChooser = null;
                }
                pendingFileChooser = callback;
                try {
                    Intent picker = params != null ? params.createIntent() : new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    picker.addCategory(Intent.CATEGORY_OPENABLE);
                    if (picker.getType() == null) picker.setType("*/*");
                    startActivityForResult(picker, FILE_CHOOSER_REQUEST);
                    return true;
                } catch (ActivityNotFoundException | SecurityException error) {
                    pendingFileChooser = null;
                    callback.onReceiveValue(null);
                    Toast.makeText(MuseWebActivity.this, "Pemilih file tidak tersedia di perangkat ini", Toast.LENGTH_LONG).show();
                    return false;
                } catch (Exception error) {
                    pendingFileChooser = null;
                    callback.onReceiveValue(null);
                    Toast.makeText(MuseWebActivity.this, "Tidak dapat membuka pemilih file: " + error.getMessage(), Toast.LENGTH_LONG).show();
                    return false;
                }
            }

            @Override public void onProgressChanged(WebView view, int progress) {
                super.onProgressChanged(view, progress);
                if (profileIds.get(currentIndex) == profileId && !loadedProfiles.contains(profileId)) {
                    if (loadingTitle != null) loadingTitle.setText("Memuat Muse AI · " + progress + "%");
                    if (progress >= 100) hideLoadingOverlay();
                }
            }
        });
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

    private void buildNativeLoadingOverlay() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setPadding(dp(24), dp(28), dp(24), dp(28));
        panel.setBackgroundColor(Color.rgb(250, 250, 252));

        TextView brand = new TextView(this);
        brand.setText("Muse AI");
        brand.setTextColor(Color.rgb(28, 29, 40));
        brand.setTextSize(24);
        brand.setTypeface(null, android.graphics.Typeface.BOLD);
        panel.addView(brand);

        loadingTitle = new TextView(this);
        loadingTitle.setText("Menyiapkan ruang akun...");
        loadingTitle.setTextColor(Color.rgb(95, 91, 115));
        loadingTitle.setTextSize(13);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(-1, -2);
        titleLp.topMargin = dp(8);
        panel.addView(loadingTitle, titleLp);

        ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        LinearLayout.LayoutParams progressLp = new LinearLayout.LayoutParams(-1, dp(5));
        progressLp.topMargin = dp(22);
        panel.addView(progress, progressLp);

        for (int i = 0; i < 3; i++) {
            View skeleton = new View(this);
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(Color.rgb(232, 233, 239));
            shape.setCornerRadius(dp(14));
            skeleton.setBackground(shape);
            LinearLayout.LayoutParams row = new LinearLayout.LayoutParams(-1, dp(i == 1 ? 72 : 48));
            row.topMargin = dp(16);
            panel.addView(skeleton, row);
        }

        Button retry = new Button(this);
        retry.setText("Coba lagi");
        retry.setAllCaps(false);
        retry.setOnClickListener(v -> {
            WebView active = profileViews.get(profileIds.get(currentIndex));
            if (active != null) active.reload();
        });
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(-2, dp(44));
        retryLp.topMargin = dp(18);
        panel.addView(retry, retryLp);

        loadingOverlay = new FrameLayout(this);
        loadingOverlay.setBackgroundColor(Color.rgb(250, 250, 252));
        loadingOverlay.setClickable(true);
        loadingOverlay.addView(panel, new FrameLayout.LayoutParams(-1, -1));
    }

    private void updateLoadingMessage() {
        if (loadingTitle == null) return;
        String network = getNetworkDescription();
        loadingTitle.setText(network + " · Menyiapkan Muse AI");
        if (networkView != null) networkView.setText(network);
    }

    private void hideLoadingOverlay() {
        if (loadingOverlay != null && loadingOverlay.getParent() instanceof ViewGroup) {
            ((ViewGroup) loadingOverlay.getParent()).removeView(loadingOverlay);
        }
    }

    private String getNetworkDescription() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities caps = active == null || cm == null ? null : cm.getNetworkCapabilities(active);
            if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return "Offline";
            int speed = caps.getLinkDownstreamBandwidthKbps();
            return speed > 0 && speed < 1500 ? "Koneksi lambat" : "Online";
        } catch (Exception ignored) { return "Memeriksa jaringan"; }
    }

    private void registerNetworkMonitor() {
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (connectivityManager == null || android.os.Build.VERSION.SDK_INT < 24) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) { runOnUiThread(() -> updateNetworkState()); }
            @Override public void onLost(Network network) { runOnUiThread(() -> updateNetworkState()); }
            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) { runOnUiThread(() -> updateNetworkState()); }
        };
        try {
            connectivityManager.registerDefaultNetworkCallback(networkCallback);
            updateNetworkState();
        } catch (Exception ignored) { }
    }

    private void updateNetworkState() {
        String state = getNetworkDescription();
        if (networkView != null) networkView.setText(state);
        if (loadingTitle != null && loadingOverlay.getParent() != null) loadingTitle.setText(state + " · Menyiapkan Muse AI");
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
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != FILE_CHOOSER_REQUEST) return;
        if (pendingFileChooser == null) return;
        Uri[] results = null;
        if (resultCode == Activity.RESULT_OK && data != null) {
            results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            if ((results == null || results.length == 0) && data.getData() != null) {
                results = new Uri[] { data.getData() };
            }
            if (results == null && data.getClipData() != null) {
                int count = data.getClipData().getItemCount();
                results = new Uri[count];
                for (int i = 0; i < count; i++) results[i] = data.getClipData().getItemAt(i).getUri();
            }
        }
        pendingFileChooser.onReceiveValue(results);
        pendingFileChooser = null;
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
        if (pendingFileChooser != null) {
            pendingFileChooser.onReceiveValue(null);
            pendingFileChooser = null;
        }
        if (connectivityManager != null && networkCallback != null) {
            try { connectivityManager.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) { }
        }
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
