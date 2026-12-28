package com.kerenpandi.musemanager;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.widget.EditText;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.util.Arrays;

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
    private final Set<Integer> failedProfiles = new HashSet<>();
    private long lastAutoRetryAt = 0;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private TextView titleView;
    private TextView statusView;
    private HorizontalScrollView profileScroller;
    private Button sidebarToggle;
    private boolean sidebarVisible = false;
    private LinearLayout sidebarActions;
    private static final int BACKUP_CREATE_REQUEST = 7315;
    private static final int BACKUP_OPEN_REQUEST = 7316;
    private byte[] pendingBackupBytes;
    private String pendingBackupPassword;
    private static final int FILE_CHOOSER_REQUEST = 7314;
    private static final int MEDIA_CAPTURE_REQUEST = 7317;
    private static final int NOTIFICATION_PERMISSION_REQUEST = 7318;
    private ValueCallback<Uri[]> pendingFileChooser;
    private Uri pendingCaptureUri;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestNotificationPermission();
        int requestedId = getIntent().getIntExtra(EXTRA_PROFILE_ID, -1);
        String requestedLabel = getIntent().getStringExtra(EXTRA_PROFILE_LABEL);
        if (requestedLabel == null) requestedLabel = "Profil";
        readProfiles(getIntent().getStringExtra(EXTRA_PROFILES), requestedId, requestedLabel);
        android.content.SharedPreferences activePrefs = getSharedPreferences("muse_manager_profiles", MODE_PRIVATE);
        int savedActiveProfileId = activePrefs.getInt("active_profile_id", -1);
        int preferredProfileId = savedActiveProfileId > 0 ? savedActiveProfileId : requestedId;
        for (int i = 0; i < profileIds.size(); i++) {
            if (profileIds.get(i) == preferredProfileId) { currentIndex = i; break; }
        }
        persistActiveProfile();

        Window window = getWindow();
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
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
            androidx.core.graphics.Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            int bottom = Math.max(bars.bottom, insets.isVisible(WindowInsetsCompat.Type.ime()) ? ime.bottom : 0);
            view.setPadding(0, bars.top, 0, bottom);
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
            sidebarActions.setVisibility(sidebarVisible ? View.VISIBLE : View.GONE);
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

        sidebarActions = new LinearLayout(this);
        sidebarActions.setOrientation(LinearLayout.HORIZONTAL);
        sidebarActions.setVisibility(View.GONE);
        Button backupButton = new Button(this);
        backupButton.setText("Backup");
        backupButton.setAllCaps(false);
        backupButton.setTextSize(11);
        backupButton.setOnClickListener(v -> showBackupPasswordDialog(true));
        Button restoreButton = new Button(this);
        restoreButton.setText("Restore");
        restoreButton.setAllCaps(false);
        restoreButton.setTextSize(11);
        restoreButton.setOnClickListener(v -> showBackupPasswordDialog(false));
        sidebarActions.addView(backupButton, new LinearLayout.LayoutParams(0, dp(42), 1));
        sidebarActions.addView(restoreButton, new LinearLayout.LayoutParams(0, dp(42), 1));
        Button bridgeButton = new Button(this);
        bridgeButton.setText("Ruang Kerja");
        bridgeButton.setAllCaps(false);
        bridgeButton.setTextSize(11);
        bridgeButton.setOnClickListener(v -> showBridgeDashboard());
        sidebarActions.addView(bridgeButton, new LinearLayout.LayoutParams(0, dp(42), 1));
        header.addView(sidebarActions);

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
        handleBridgeIntent(getIntent());
        registerNetworkMonitor();
        rebuildProfileChips();
        showSelectedProfile();
    }

    private BridgeDashboard bridgeDashboard;
    private View bridgeDashboardView;
    private Button bridgePill;

    private void showBridgeDashboard() {
        hideBridgePill();
        if (bridgeDashboardView != null) return;
        bridgeDashboard = new BridgeDashboard(this);
        bridgeDashboardView = bridgeDashboard.buildView(
                () -> hideBridgeDashboard(false),
                () -> hideBridgeDashboard(true));
        contentFrame.addView(bridgeDashboardView, new FrameLayout.LayoutParams(-1, -1));
    }

    /** Panel hilang total; bridge + layar kedua tetap jalan di belakang. */
    private void hideBridgeDashboard(boolean showPill) {
        if (bridgeDashboard != null) bridgeDashboard.detach();
        if (bridgeDashboardView != null && bridgeDashboardView.getParent() instanceof ViewGroup) {
            ((ViewGroup) bridgeDashboardView.getParent()).removeView(bridgeDashboardView);
        }
        bridgeDashboardView = null;
        bridgeDashboard = null;
        if (showPill && AndroidControlBridge.get(this).isRunning()) showBridgePill();
    }

    private void showBridgePill() {
        if (bridgePill != null) return;
        bridgePill = new Button(this);
        bridgePill.setText("Muse ●");
        bridgePill.setAllCaps(false);
        bridgePill.setTextSize(12);
        bridgePill.setTextColor(Color.WHITE);
        bridgePill.setBackground(pillBackground(Color.rgb(112, 79, 226)));
        bridgePill.setOnClickListener(v -> showBridgeDashboard());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(92), dp(40));
        lp.gravity = Gravity.BOTTOM | Gravity.END;
        lp.setMargins(0, 0, dp(10), dp(12));
        contentFrame.addView(bridgePill, lp);
    }

    private void hideBridgePill() {
        if (bridgePill != null && bridgePill.getParent() instanceof ViewGroup) {
            ((ViewGroup) bridgePill.getParent()).removeView(bridgePill);
        }
        bridgePill = null;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleBridgeIntent(intent);
    }

    private void handleBridgeIntent(Intent intent) {
        if (intent == null) return;
        if (intent.getBooleanExtra("bridge_stop", false)) {
            // Bridge + layar kedua tetap jalan saat panel/activity disembunyikan;
        // berhenti hanya lewat tombol STOP / notifikasi STOP.
            hideBridgePill();
            if (bridgeDashboardView != null) hideBridgeDashboard(false);
        } else if (intent.getBooleanExtra("bridge_open", false)) {
            showBridgeDashboard();
        }
    }

    private void requestNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION_REQUEST);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == NOTIFICATION_PERMISSION_REQUEST &&
                (grantResults.length == 0 || grantResults[0] != android.content.pm.PackageManager.PERMISSION_GRANTED)) {
            Toast.makeText(this, "Izin notifikasi belum diberikan. Aktifkan notifikasi Muse Manager di Pengaturan agar progres unduhan tampil.", Toast.LENGTH_LONG).show();
        }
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
        persistActiveProfile();
        rebuildProfileChips();
        showSelectedProfile();
    }

    private void persistActiveProfile() {
        if (profileIds.isEmpty() || currentIndex < 0 || currentIndex >= profileIds.size()) return;
        getSharedPreferences("muse_manager_profiles", MODE_PRIVATE)
                .edit()
                .putInt("active_profile_id", profileIds.get(currentIndex))
                .apply();
    }

    @Override
    protected void onPause() {
        persistActiveProfile();
        super.onPause();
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
        web.getSettings().setJavaScriptCanOpenWindowsAutomatically(true);
        web.getSettings().setSupportMultipleWindows(false);
        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        if (android.os.Build.VERSION.SDK_INT >= 21) cookieManager.setAcceptThirdPartyCookies(web, true);
        web.addJavascriptInterface(new BlobDownloadBridge(), "MuseDownloadBridge");
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                if (android.os.Build.VERSION.SDK_INT >= 21 && !request.isForMainFrame()) return false;
                String url = request.getUrl().toString();
                if (url.startsWith("http://") || url.startsWith("https://")) return false;
                try {
                    Intent intent;
                    if (url.startsWith("intent://")) {
                        intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                        if (intent.resolveActivity(getPackageManager()) != null) {
                            startActivity(intent);
                            return true;
                        }
                        String fallback = intent.getStringExtra("browser_fallback_url");
                        if (fallback != null && (fallback.startsWith("https://") || fallback.startsWith("http://"))) {
                            view.loadUrl(fallback);
                            return true;
                        }
                    } else {
                        intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                        if (intent.resolveActivity(getPackageManager()) != null) {
                            startActivity(intent);
                            return true;
                        }
                    }
                } catch (Exception ignored) { }
                return true;
            }
            @Override public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                int crashedProfileId = profileId;
                loadedProfiles.remove(crashedProfileId);
                failedProfiles.remove(crashedProfileId);
                if (profileViews.get(crashedProfileId) == view) profileViews.remove(crashedProfileId);
                try {
                    if (view.getParent() instanceof ViewGroup) ((ViewGroup)view.getParent()).removeView(view);
                    view.stopLoading();
                    view.destroy();
                } catch (Exception ignored) { }
                if (!isFinishing() && !isDestroyed()) {
                    runOnUiThread(() -> {
                        if (profileIds.isEmpty()) return;
                        int activeId = profileIds.get(currentIndex);
                        if (activeId == crashedProfileId) {
                            if (loadingTitle != null) loadingTitle.setText("Renderer Muse AI berhenti. Memulihkan profil...");
                            if (loadingOverlay.getParent() == null) contentFrame.addView(loadingOverlay, new FrameLayout.LayoutParams(-1, -1));
                            contentFrame.postDelayed(() -> {
                                if (isFinishing() || isDestroyed() || profileIds.isEmpty() || profileIds.get(currentIndex) != crashedProfileId) return;
                                WebView recovered = createProfileWebView(crashedProfileId);
                                if (recovered != null) {
                                    profileViews.put(crashedProfileId, recovered);
                                    showSelectedProfile();
                                }
                            }, 700);
                        }
                    });
                }
                return true;
            }
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                if (profileIds.get(currentIndex) == profileId && !loadedProfiles.contains(profileId)) updateLoadingMessage();
            }
            @Override public void onReceivedError(WebView view, android.webkit.WebResourceRequest request, android.webkit.WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request.isForMainFrame()) {
                    failedProfiles.add(profileId);
                    loadedProfiles.remove(profileId);
                    if (profileIds.get(currentIndex) == profileId) {
                        if (loadingTitle != null) loadingTitle.setText("Koneksi ke Muse AI terputus atau terlalu lama. Periksa internet, lalu tekan Coba lagi.");
                        if (loadingOverlay.getParent() == null) contentFrame.addView(loadingOverlay, new FrameLayout.LayoutParams(-1, -1));
                    }
                }
            }
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (failedProfiles.contains(profileId)) return;
                loadedProfiles.add(profileId);
                if (profileIds.get(currentIndex) == profileId) hideLoadingOverlay();
                view.evaluateJavascript("(function(){if(window.__museDownloadHook)return;window.__museDownloadHook=true;document.addEventListener('click',function(e){var a=e.target&&e.target.closest?e.target.closest('a[download],a[href^=\"blob:\"],a[href^=\"data:\"]'):null;if(!a)return;var h=a.href||'';if(h.indexOf('blob:')===0||h.indexOf('data:')===0){e.preventDefault();fetch(h).then(function(r){return r.blob()}).then(async function(b){var id=window.MuseDownloadBridge.start(a.download||'muse-download',b.type||'application/octet-stream',b.size);if(!id)throw new Error('Gagal membuat file');var reader=b.stream().getReader();while(true){var part=await reader.read();if(part.done)break;var bytes=part.value;for(var off=0;off<bytes.length;off+=196608){var chunk=bytes.subarray(off,Math.min(off+196608,bytes.length));var bin='';for(var i=0;i<chunk.length;i++)bin+=String.fromCharCode(chunk[i]);if(!window.MuseDownloadBridge.write(id,btoa(bin)))throw new Error('Gagal menulis bagian file');}}window.MuseDownloadBridge.finish(id);}).catch(function(err){console.error('Muse download failed',err);});}},true)})()", null);
                view.evaluateJavascript("(function(){if(window.__museKeyboardFix)return;window.__museKeyboardFix=true;var schedule=function(){setTimeout(function(){var e=document.activeElement;if(!e)return;var editable=e.matches&&e.matches('textarea,input,[contenteditable=true],[role=textbox]');if(editable&&e.scrollIntoView)e.scrollIntoView({block:'nearest',inline:'nearest',behavior:'smooth'});},180)};document.addEventListener('focusin',schedule,true);if(window.visualViewport)window.visualViewport.addEventListener('resize',schedule);})();", null);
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
                showMuseAttachmentMenu(params);
                return true;
            }

            @Override public void onProgressChanged(WebView view, int progress) {
                super.onProgressChanged(view, progress);
                if (profileIds.get(currentIndex) == profileId && !loadedProfiles.contains(profileId)) {
                    if (loadingTitle != null) loadingTitle.setText("Memuat Muse AI · " + progress + "%");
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

    private void showMuseAttachmentMenu(WebChromeClient.FileChooserParams params) {
        final String[] items = {"📷  Kamera", "🎥  Rekam video", "🖼  Foto & video", "📎  File"};
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Tambahkan ke Muse AI")
                .setItems(items, (d, which) -> {
                    try {
                        Intent intent;
                        if (which == 0 || which == 1) {
                            boolean video = which == 1;
                            ContentValues values = new ContentValues();
                            values.put(MediaStore.MediaColumns.DISPLAY_NAME, "muse_capture_" + System.currentTimeMillis() + (video ? ".mp4" : ".jpg"));
                            values.put(MediaStore.MediaColumns.MIME_TYPE, video ? "video/mp4" : "image/jpeg");
                            if (android.os.Build.VERSION.SDK_INT >= 29) values.put(MediaStore.MediaColumns.RELATIVE_PATH, video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES);
                            pendingCaptureUri = getContentResolver().insert(video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                            if (pendingCaptureUri == null) throw new IllegalStateException("Tidak dapat menyiapkan file kamera");
                            intent = new Intent(video ? android.provider.MediaStore.ACTION_VIDEO_CAPTURE : android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
                            intent.putExtra(MediaStore.EXTRA_OUTPUT, pendingCaptureUri);
                            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                        } else if (which == 2) {
                            intent = new Intent(Intent.ACTION_GET_CONTENT);
                            intent.setType("*/*");
                            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
                            intent.addCategory(Intent.CATEGORY_OPENABLE);
                            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } else {
                            intent = params != null ? params.createIntent() : new Intent(Intent.ACTION_OPEN_DOCUMENT);
                            intent.addCategory(Intent.CATEGORY_OPENABLE);
                            if (intent.getType() == null) intent.setType("*/*");
                        }
                        startActivityForResult(intent, which <= 1 ? MEDIA_CAPTURE_REQUEST : FILE_CHOOSER_REQUEST);
                    } catch (Exception error) {
                        if (pendingFileChooser != null) pendingFileChooser.onReceiveValue(null);
                        pendingFileChooser = null;
                        if (pendingCaptureUri != null) getContentResolver().delete(pendingCaptureUri, null, null);
                        pendingCaptureUri = null;
                        Toast.makeText(this, "Tidak dapat membuka pilihan media: " + error.getMessage(), Toast.LENGTH_LONG).show();
                    }
                })
                .setOnCancelListener(d -> cancelPendingChooser())
                .create();
        dialog.setOnCancelListener(d -> cancelPendingChooser());
        dialog.show();
    }

    private void cancelPendingChooser() {
        if (pendingFileChooser != null) pendingFileChooser.onReceiveValue(null);
        pendingFileChooser = null;
        if (pendingCaptureUri != null) getContentResolver().delete(pendingCaptureUri, null, null);
        pendingCaptureUri = null;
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

    private final HashMap<String, OutputStream> blobStreams = new HashMap<>();
    private final HashMap<String, Uri> blobUris = new HashMap<>();
    private final HashMap<String, Integer> blobNotificationIds = new HashMap<>();
    private final HashMap<String, Long> blobExpectedBytes = new HashMap<>();
    private final HashMap<String, Long> blobWrittenBytes = new HashMap<>();

    private class BlobDownloadBridge {
        @JavascriptInterface public synchronized String start(String fileName, String mimeType, long totalBytes) {
            try {
                String safeName = fileName == null || fileName.trim().isEmpty() ? "muse-download" : fileName;
                safeName = safeName.replace("/", "_").replace("\\", "_").replace(":", "_");
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
                values.put(MediaStore.Downloads.MIME_TYPE, mimeType == null || mimeType.isEmpty() ? "application/octet-stream" : mimeType);
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return "";
                OutputStream output = getContentResolver().openOutputStream(uri);
                if (output == null) { getContentResolver().delete(uri, null, null); return ""; }
                String id = java.util.UUID.randomUUID().toString();
                blobStreams.put(id, output);
                blobUris.put(id, uri);
                blobExpectedBytes.put(id, Math.max(0L, totalBytes));
                blobWrittenBytes.put(id, 0L);
                int notificationId = (int)(System.currentTimeMillis() & 0x7fffffff);
                blobNotificationIds.put(id, notificationId);
                postBlobProgress(id, safeName, 0, totalBytes <= 0);
                return id;
            } catch (Exception error) { return ""; }
        }
        @JavascriptInterface public synchronized boolean write(String id, String chunk) {
            try {
                OutputStream output = blobStreams.get(id);
                if (output == null) return false;
                byte[] data = Base64.decode(chunk, Base64.DEFAULT);
                output.write(data);
                long written = (blobWrittenBytes.containsKey(id) ? blobWrittenBytes.get(id) : 0L) + data.length;
                blobWrittenBytes.put(id, written);
                long expected = blobExpectedBytes.containsKey(id) ? blobExpectedBytes.get(id) : 0L;
                int percent = expected > 0 ? (int)Math.min(99L, (written * 100L) / expected) : 0;
                postBlobProgress(id, "Unduhan Muse AI", percent, expected <= 0);
                return true;
            } catch (Exception error) { return false; }
        }
        @JavascriptInterface public synchronized void finish(String id) {
            OutputStream output = blobStreams.remove(id);
            Uri uri = blobUris.remove(id);
            Integer notificationId = blobNotificationIds.remove(id);
            blobExpectedBytes.remove(id);
            blobWrittenBytes.remove(id);
            try {
                if (output != null) output.close();
                if (uri != null) {
                    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    String channel = "muse_downloads";
                    if (android.os.Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new NotificationChannel(channel, "Unduhan Muse AI", NotificationManager.IMPORTANCE_DEFAULT));
                    int nid = notificationId == null ? (int)(System.currentTimeMillis() & 0x7fffffff) : notificationId;
                    Notification.Builder n = buildDownloadNotification("Unduhan Muse AI selesai", "File tersimpan di folder Download", false);
                    n.setSmallIcon(android.R.drawable.stat_sys_download_done).setProgress(0, 0, false).setAutoCancel(true);
                    nm.notify(nid, n.build());
                    runOnUiThread(() -> Toast.makeText(MuseWebActivity.this, "Unduhan selesai · folder Download", Toast.LENGTH_LONG).show());
                }
            } catch (Exception error) {
                if (uri != null) getContentResolver().delete(uri, null, null);
            }
        }
    }

    private Notification.Builder buildDownloadNotification(String title, String message, boolean ongoing) {
        NotificationManager nm = (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
        String channel = "muse_downloads";
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(channel, "Unduhan Muse AI", NotificationManager.IMPORTANCE_LOW));
            return new Notification.Builder(this, channel).setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle(title).setContentText(message).setOngoing(ongoing).setOnlyAlertOnce(true);
        }
        return new Notification.Builder(this).setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle(title).setContentText(message).setOngoing(ongoing).setOnlyAlertOnce(true);
    }
    private synchronized void postBlobProgress(String id, String title, int percent, boolean indeterminate) {
        Integer nid = blobNotificationIds.get(id);
        if (nid == null) return;
        NotificationManager nm = (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
        Notification.Builder n = buildDownloadNotification(title, percent + "% · Muse AI", true);
        n.setProgress(100, percent, indeterminate);
        nm.notify(nid, n.build());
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
        retry.setOnClickListener(v -> retryProfile(profileIds.get(currentIndex)));
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(-2, dp(44));
        retryLp.topMargin = dp(18);
        panel.addView(retry, retryLp);

        loadingOverlay = new FrameLayout(this);
        loadingOverlay.setBackgroundColor(Color.rgb(250, 250, 252));
        loadingOverlay.setClickable(true);
        loadingOverlay.addView(panel, new FrameLayout.LayoutParams(-1, -1));
    }

    private void retryProfile(int profileId) {
        if (profileId < 1 || profileId > 100 || profileIds.isEmpty()) return;
        WebView active = profileViews.get(profileId);
        if (active == null) return;
        failedProfiles.remove(profileId);
        loadedProfiles.remove(profileId);
        if (profileIds.get(currentIndex) == profileId) {
            updateLoadingMessage();
            if (loadingOverlay.getParent() == null) {
                contentFrame.addView(loadingOverlay, new FrameLayout.LayoutParams(-1, -1));
            }
        }
        active.stopLoading();
        active.loadUrl(MUSE_URL);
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
            @Override public void onAvailable(Network network) {
                runOnUiThread(() -> {
                    updateNetworkState();
                    int activeId = profileIds.isEmpty() ? -1 : profileIds.get(currentIndex);
                    if (activeId > 0 && failedProfiles.contains(activeId)) {
                        long now = System.currentTimeMillis();
                        if (now - lastAutoRetryAt > 5000) {
                            lastAutoRetryAt = now;
                            contentFrame.postDelayed(() -> retryProfile(activeId), 1200);
                        }
                    }
                });
            }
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


    private void showBackupPasswordDialog(boolean backup) {
        EditText password = new EditText(this);
        password.setSingleLine(true);
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setHint("Minimal 8 karakter");
        int pad = dp(20);
        LinearLayout wrap = new LinearLayout(this);
        wrap.setPadding(pad, dp(8), pad, 0);
        wrap.addView(password, new LinearLayout.LayoutParams(-1, dp(52)));
        new AlertDialog.Builder(this)
            .setTitle(backup ? "Buat backup terenkripsi" : "Pulihkan backup")
            .setMessage(backup
                ? "Backup menyimpan daftar dan nama profil (maksimal 100), bukan sesi login/cookie Muse. Buat kata sandi minimal 8 karakter dan simpan baik-baik."
                : "Masukkan kata sandi yang digunakan saat membuat backup.")
            .setView(wrap)
            .setNegativeButton("Batal", null)
            .setPositiveButton(backup ? "Lanjutkan" : "Pilih file", (dialog, which) -> {
                String value = password.getText().toString();
                if (value.length() < 8) {
                    Toast.makeText(this, "Kata sandi minimal 8 karakter", Toast.LENGTH_LONG).show();
                    return;
                }
                if (backup) createEncryptedBackup(value);
                else {
                    pendingBackupPassword = value;
                    Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    open.addCategory(Intent.CATEGORY_OPENABLE);
                    open.setType("application/octet-stream");
                    startActivityForResult(open, BACKUP_OPEN_REQUEST);
                }
            }).show();
    }

    private JSONArray currentProfilesJson() throws Exception {
        JSONArray array = new JSONArray();
        for (int i = 0; i < profileIds.size(); i++) {
            JSONObject item = new JSONObject();
            item.put("id", profileIds.get(i));
            item.put("label", profileLabels.get(i));
            array.put(item);
        }
        return array;
    }

    private void createEncryptedBackup(String password) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("format", "muse-manager-backup");
            payload.put("version", 1);
            payload.put("createdAt", System.currentTimeMillis());
            payload.put("activeProfileId", profileIds.get(currentIndex));
            payload.put("profiles", currentProfilesJson());
            byte[] plain = payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] salt = new byte[16];
            byte[] iv = new byte[12];
            SecureRandom random = new SecureRandom();
            random.nextBytes(salt);
            random.nextBytes(iv);
            SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, 150000, 256);
            byte[] key = factory.generateSecret(spec).getEncoded();
            spec.clearPassword();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] encrypted = cipher.doFinal(plain);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            output.write("MUSEBK01".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            output.write(salt);
            output.write(iv);
            output.write(encrypted);
            pendingBackupBytes = output.toByteArray();
            pendingBackupPassword = password;
            Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            create.addCategory(Intent.CATEGORY_OPENABLE);
            create.setType("application/octet-stream");
            create.putExtra(Intent.EXTRA_TITLE, "MuseManager-Backup.musebackup");
            startActivityForResult(create, BACKUP_CREATE_REQUEST);
        } catch (Exception error) {
            Toast.makeText(this, "Tidak dapat membuat backup: " + error.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void restoreProfilesFromBackup(byte[] file, String password) {
        try {
            byte[] magic = "MUSEBK01".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            if (file.length < 8 + 16 + 12 + 16 || !Arrays.equals(Arrays.copyOfRange(file, 0, 8), magic)) {
                throw new IllegalArgumentException("Format file backup tidak dikenal");
            }
            byte[] salt = Arrays.copyOfRange(file, 8, 24);
            byte[] iv = Arrays.copyOfRange(file, 24, 36);
            byte[] encrypted = Arrays.copyOfRange(file, 36, file.length);
            SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, 150000, 256);
            byte[] key = factory.generateSecret(spec).getEncoded();
            spec.clearPassword();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            JSONObject payload = new JSONObject(new String(cipher.doFinal(encrypted), java.nio.charset.StandardCharsets.UTF_8));
            if (!"muse-manager-backup".equals(payload.optString("format")) || payload.optInt("version") != 1) {
                throw new IllegalArgumentException("Versi backup tidak didukung");
            }
            JSONArray restored = payload.optJSONArray("profiles");
            if (restored == null || restored.length() < 1 || restored.length() > 100) {
                throw new IllegalArgumentException("Daftar profil pada backup tidak valid");
            }
            ArrayList<Integer> newIds = new ArrayList<>();
            ArrayList<String> newLabels = new ArrayList<>();
            for (int i = 0; i < restored.length(); i++) {
                JSONObject item = restored.optJSONObject(i);
                if (item == null) continue;
                int id = item.optInt("id", -1);
                if (id < 1 || id > 100 || newIds.contains(id)) continue;
                newIds.add(id);
                newLabels.add(item.optString("label", String.format(Locale.US, "Profil %02d", id)));
            }
            if (newIds.isEmpty()) throw new IllegalArgumentException("Tidak ada profil yang dapat dipulihkan");
            profileIds.clear();
            profileIds.addAll(newIds);
            profileLabels.clear();
            profileLabels.addAll(newLabels);
            JSONArray savedProfiles = currentProfilesJson();
            getSharedPreferences("muse_manager_profiles", MODE_PRIVATE).edit()
                .putString("profiles_json", savedProfiles.toString()).apply();
            int activeId = payload.optInt("activeProfileId", profileIds.get(0));
            currentIndex = profileIds.indexOf(activeId);
            if (currentIndex < 0) currentIndex = 0;
            rebuildProfileChips();
            showSelectedProfile();
            Toast.makeText(this, "Restore selesai: " + profileIds.size() + " profil dipulihkan. Login Muse mungkin perlu dilakukan kembali.", Toast.LENGTH_LONG).show();
        } catch (javax.crypto.AEADBadTagException wrongPassword) {
            Toast.makeText(this, "Kata sandi salah atau file backup rusak", Toast.LENGTH_LONG).show();
        } catch (Exception error) {
            Toast.makeText(this, "Restore gagal: " + error.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == BACKUP_CREATE_REQUEST) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null && pendingBackupBytes != null) {
                try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
                    if (out == null) throw new IllegalStateException("Tidak dapat membuka file tujuan");
                    out.write(pendingBackupBytes);
                    Toast.makeText(this, "Backup terenkripsi berhasil disimpan", Toast.LENGTH_LONG).show();
                } catch (Exception error) {
                    Toast.makeText(this, "Backup gagal: " + error.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
            pendingBackupBytes = null;
            pendingBackupPassword = null;
            return;
        }
        if (requestCode == BACKUP_OPEN_REQUEST) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                try (InputStream in = getContentResolver().openInputStream(data.getData())) {
                    if (in == null) throw new IllegalStateException("Tidak dapat membaca file backup");
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = in.read(buffer)) != -1) bytes.write(buffer, 0, count);
                    restoreProfilesFromBackup(bytes.toByteArray(), pendingBackupPassword);
                } catch (Exception error) {
                    Toast.makeText(this, "Restore gagal: " + error.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
            pendingBackupPassword = null;
            return;
        }
        if (requestCode == MEDIA_CAPTURE_REQUEST) {
            if (pendingFileChooser == null) return;
            Uri[] results = resultCode == Activity.RESULT_OK && pendingCaptureUri != null ? new Uri[]{pendingCaptureUri} : null;
            if (results == null && pendingCaptureUri != null) getContentResolver().delete(pendingCaptureUri, null, null);
            pendingCaptureUri = null;
            pendingFileChooser.onReceiveValue(results);
            pendingFileChooser = null;
            return;
        }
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
        // Bridge + layar kedua tetap jalan saat panel/activity disembunyikan;
        // berhenti hanya lewat tombol STOP / notifikasi STOP.
        if (pendingFileChooser != null) {
            pendingFileChooser.onReceiveValue(null);
            pendingFileChooser = null;
        }
        if (connectivityManager != null && networkCallback != null) {
            try { connectivityManager.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) { }
        }
        for (OutputStream output : blobStreams.values()) { try { output.close(); } catch (Exception ignored) { } }
        blobStreams.clear();
        for (Uri uri : blobUris.values()) { try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) { } }
        blobUris.clear();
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
