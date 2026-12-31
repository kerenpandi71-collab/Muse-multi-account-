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
    /**
     * Hook unduhan blob/data. Akar selalu gagal sebelumnya: Muse membuat
     * anchor sementara yang TIDAK menempel di dokumen lalu a.click(), jadi
     * listener klik di document tidak pernah kena; WebView lalu memanggil
     * DownloadListener dengan URL blob: yang ditolak enqueueDownload.
     * Sekarang HTMLAnchorElement.prototype.click juga dicegat (anchor
     * lepas pun kena), dan DownloadListener blob/data memanggil
     * __museDownloadUrl yang sama.
     */
    private static final String DOWNLOAD_HOOK_JS =
        "(function(){if(window.__museDownloadHook)return;window.__museDownloadHook=true;"
        + "var lastKey='',lastAt=0;"
        + "window.__museDownloadUrl=function(url,name){"
        + "var key=url+'|'+(name||'');var now=Date.now();"
        + "if(key===lastKey&&now-lastAt<3000)return;lastKey=key;lastAt=now;"
        + "var id='';try{window.MuseDownloadBridge.begin(name||'muse-download')}catch(e){}"
        + "var getBlob=function(){return fetch(url).then(function(r){if(!r.ok&&url.indexOf('blob:')!==0&&url.indexOf('data:')!==0)throw new Error('HTTP '+r.status);return r.blob()})"
        + ".catch(function(fe){return new Promise(function(res,rej){var x=new XMLHttpRequest();x.open('GET',url,true);x.responseType='blob';"
        + "x.onload=function(){if(x.status===0||(x.status>=200&&x.status<300))res(x.response);else rej(new Error('HTTP '+x.status))};"
        + "x.onerror=function(){rej(fe)};x.send();})})};"
        + "getBlob()"
        + ".then(async function(b){"
        + "id=window.MuseDownloadBridge.start(name||'muse-download',b.type||'application/octet-stream',b.size);"
        + "if(!id)throw new Error('Gagal membuat file di folder Download');"
        + "var buf=new Uint8Array(await b.arrayBuffer());"
        + "for(var off=0;off<buf.length;off+=65536){var chunk=buf.subarray(off,Math.min(off+65536,buf.length));var bin='';"
        + "for(var i=0;i<chunk.length;i+=8192){bin+=String.fromCharCode.apply(null,chunk.subarray(i,Math.min(i+8192,chunk.length)));}"
        + "if(!window.MuseDownloadBridge.write(id,btoa(bin)))throw new Error('Gagal menulis bagian file');}"
        + "window.MuseDownloadBridge.finish(id);})"
        + ".catch(function(err){try{if(id)window.MuseDownloadBridge.fail(id,String(err&&err.message||err));"
        + "else window.MuseDownloadBridge.fail('',String(err&&err.message||err));}catch(e){}});};"
        + "function tryAnchor(a){if(!a)return false;var h=a.href||'';"
        + "if(h.indexOf('blob:')===0||h.indexOf('data:')===0){window.__museDownloadUrl(h,a.download||'muse-download');return true;}return false;}"
        + "document.addEventListener('click',function(e){var a=e.target&&e.target.closest?e.target.closest('a[download],a[href^=\"blob:\"],a[href^=\"data:\"]'):null;"
        + "if(a&&tryAnchor(a)){e.preventDefault();e.stopPropagation();}},true);"
        + "var origClick=HTMLAnchorElement.prototype.click;"
        + "HTMLAnchorElement.prototype.click=function(){if(tryAnchor(this))return;return origClick.apply(this,arguments);};"
        + "var origOpen=window.open;"
        + "window.open=function(u){if(u&&(String(u).indexOf('blob:')===0||String(u).indexOf('data:')===0)){window.__museDownloadUrl(String(u),'muse-download');return null;}"
        + "return origOpen.apply(window,arguments);};"
        + "})()";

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
    private boolean bridgePanelOpen = false;
    private LinearLayout sidebarActions;
    private static final int BACKUP_CREATE_REQUEST = 7315;
    private static final int BACKUP_OPEN_REQUEST = 7316;
    private byte[] pendingBackupBytes;
    private String pendingBackupPassword;
    private static final int FILE_CHOOSER_REQUEST = 7314;
    private static final int MEDIA_CAPTURE_REQUEST = 7317;
    private static final int NOTIFICATION_PERMISSION_REQUEST = 7318;
    private ValueCallback<Uri[]> pendingFileChooser;
    private LinearLayout downloadBar;
    private TextView downloadBarText;
    private Uri pendingCaptureUri;
    private LinearLayout popupOverlay;
    private WebView popupWebView;
    private TextView popupTitle;
    private boolean popupAwaitingFirstNavigation;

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
        window.setStatusBarColor(Color.rgb(22, 22, 22));
        window.setNavigationBarColor(Color.rgb(22, 22, 22));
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
        header.setBackgroundColor(Color.rgb(22, 22, 22));
        header.setPadding(dp(14), dp(8), dp(14), dp(10));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleView = new TextView(this);
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(15);
        titleView.setTypeface(null, android.graphics.Typeface.BOLD);
        titleView.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(titleView, new LinearLayout.LayoutParams(0, dp(48), 1));

        networkView = new TextView(this);
        networkView.setTextSize(11);
        networkView.setTextColor(Color.rgb(190, 190, 190));
        networkView.setPadding(dp(5), 0, dp(8), 0);
        titleRow.addView(networkView, new LinearLayout.LayoutParams(-2, dp(42)));

        sidebarToggle = new Button(this);
        sidebarToggle.setAllCaps(false);
        sidebarToggle.setText("Profil");
        sidebarToggle.setTextSize(13);
        sidebarToggle.setTypeface(null, android.graphics.Typeface.BOLD);
        sidebarToggle.setCompoundDrawables(MuseIcons.icon(MuseIcons.PROFIL,
                Color.WHITE, dp(20)), null, null, null);
        sidebarToggle.setCompoundDrawablePadding(dp(7));
        sidebarToggle.setTextColor(Color.WHITE);
        sidebarToggle.setPadding(dp(15), 0, dp(15), 0);
        sidebarToggle.setMinHeight(dp(44));
        sidebarToggle.setMinimumHeight(dp(44));
        sidebarToggle.setBackground(pillBackground(Color.rgb(38, 128, 82)));
        sidebarToggle.setOnClickListener(v -> {
            if (bridgePanelOpen) { hideBridgeDashboard(false); return; }
            sidebarVisible = !sidebarVisible;
            profileScroller.setVisibility(sidebarVisible ? View.VISIBLE : View.GONE);
            statusView.setVisibility(sidebarVisible ? View.VISIBLE : View.GONE);
            sidebarActions.setVisibility(sidebarVisible ? View.VISIBLE : View.GONE);
            sidebarToggle.setText(sidebarVisible ? "Tutup" : "Profil");
            sidebarToggle.setCompoundDrawables(MuseIcons.icon(
                    sidebarVisible ? MuseIcons.SEMBUNYI : MuseIcons.PROFIL,
                    Color.WHITE, dp(20)), null, null, null);
        });
        titleRow.addView(sidebarToggle, new LinearLayout.LayoutParams(-2, dp(44)));
        header.addView(titleRow);

        profileScroller = new HorizontalScrollView(this);
        profileScroller.setHorizontalScrollBarEnabled(false);
        profileScroller.setFillViewport(false);
        profileScroller.setClipToPadding(false);
        profileScroller.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        profileScroller.setVisibility(View.GONE);
        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        profileScroller.addView(chipRow, new HorizontalScrollView.LayoutParams(-2, dp(50)));
        LinearLayout.LayoutParams scrollerLp = new LinearLayout.LayoutParams(-1, dp(50));
        scrollerLp.topMargin = dp(7);
        header.addView(profileScroller, scrollerLp);

        sidebarActions = new LinearLayout(this);
        sidebarActions.setOrientation(LinearLayout.HORIZONTAL);
        sidebarActions.setVisibility(View.GONE);
        Button backupButton = headerActionButton("Backup", MuseIcons.LOG);
        backupButton.setOnClickListener(v -> showBackupPasswordDialog(true));
        Button restoreButton = headerActionButton("Restore", MuseIcons.PROFIL);
        restoreButton.setOnClickListener(v -> showBackupPasswordDialog(false));
        sidebarActions.addView(backupButton, new LinearLayout.LayoutParams(0, dp(48), 1));
        sidebarActions.addView(restoreButton, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button bridgeButton = headerActionButton("Ruang Kerja", MuseIcons.RUANG);
        bridgeButton.setOnClickListener(v -> showBridgeDashboard());
        sidebarActions.addView(bridgeButton, new LinearLayout.LayoutParams(0, dp(48), 1));
        header.addView(sidebarActions);

        statusView = new TextView(this);
        statusView.setTextColor(Color.rgb(190, 190, 190));
        statusView.setTextSize(11);
        statusView.setText("Pilih profil untuk berpindah akun");
        statusView.setVisibility(View.GONE);
        header.addView(statusView);
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));
        webContainer = new LinearLayout(this);
        webContainer.setOrientation(LinearLayout.VERTICAL);
        contentFrame = new FrameLayout(this);
        webContainer.addView(contentFrame, new LinearLayout.LayoutParams(-1, -1));
        root.addView(webContainer, new LinearLayout.LayoutParams(-1, 0, 1f));
        buildDownloadBar();
        root.addView(downloadBar, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
        MuseDownloadKeeper.init(this);
        MuseDownloadKeeper.setUiListener((text, active, failed) -> showDownloadBar(text, failed));

        WindowInsetsControllerCompat barsController = WindowCompat.getInsetsController(window, root);
        barsController.hide(WindowInsetsCompat.Type.systemBars());
        barsController.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);

        buildNativeLoadingOverlay();
        handleBridgeIntent(getIntent());
        registerNetworkMonitor();
        rebuildProfileChips();
        showSelectedProfile();
    }

    private void buildDownloadBar() {
        downloadBar = new LinearLayout(this);
        downloadBar.setOrientation(LinearLayout.HORIZONTAL);
        downloadBar.setGravity(Gravity.CENTER_VERTICAL);
        downloadBar.setBackgroundColor(Color.rgb(31, 31, 31));
        downloadBar.setPadding(dp(12), dp(8), dp(8), dp(8));
        downloadBar.setVisibility(View.GONE);
        downloadBarText = new TextView(this);
        downloadBarText.setTextColor(Color.WHITE);
        downloadBarText.setTextSize(12);
        downloadBar.addView(downloadBarText, new LinearLayout.LayoutParams(0, -2, 1f));
        Button copyLog = new Button(this);
        copyLog.setText("Salin Log");
        copyLog.setAllCaps(false);
        copyLog.setTextSize(11);
        copyLog.setOnClickListener(v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText(
                    "log unduhan", MuseDownloadKeeper.stageLogText()));
            Toast.makeText(this, "Log unduhan tersalin, tempel ke chat Muse", Toast.LENGTH_LONG).show();
        });
        downloadBar.addView(copyLog, new LinearLayout.LayoutParams(-2, dp(38)));
        Button close = new Button(this);
        close.setText("Tutup");
        close.setAllCaps(false);
        close.setTextSize(11);
        close.setOnClickListener(v -> downloadBar.setVisibility(View.GONE));
        downloadBar.addView(close, new LinearLayout.LayoutParams(-2, dp(38)));
    }

    private void showDownloadBar(String text, boolean failed) {
        if (downloadBar == null) return;
        downloadBarText.setText(text);
        downloadBar.setBackgroundColor(failed ? Color.rgb(90, 28, 36) : Color.rgb(31, 31, 31));
        downloadBar.setVisibility(View.VISIBLE);
    }

    private void injectDownloadHook(WebView view) {
        if (view == null) return;
        try { view.evaluateJavascript(DOWNLOAD_HOOK_JS, null); } catch (Exception ignored) { }
    }

    private BridgeDashboard bridgeDashboard;
    private View bridgeDashboardView;

    private void showBridgeDashboard() {
        // Referensi basi: view pernah dilepas removeAllViews() saat ganti
        // profil, jadi guard lama membuat panel tidak bisa dibuka lagi.
        if (bridgeDashboardView != null
                && bridgeDashboardView.getParent() == contentFrame) {
            bridgeDashboardView.bringToFront();
            bridgeDashboardView.setVisibility(View.VISIBLE);
            setBridgePanelChrome(true);
            return;
        }
        if (bridgeDashboardView != null
                && bridgeDashboardView.getParent() instanceof ViewGroup) {
            ((ViewGroup) bridgeDashboardView.getParent()).removeView(bridgeDashboardView);
        }
        if (bridgeDashboard != null) bridgeDashboard.detach();
        bridgeDashboard = null;
        bridgeDashboardView = null;
        try {
            bridgeDashboard = new BridgeDashboard(this);
            bridgeDashboardView = bridgeDashboard.buildView(
                    () -> hideBridgeDashboard(false),
                    () -> hideBridgeDashboard(true));
            contentFrame.addView(bridgeDashboardView,
                    new FrameLayout.LayoutParams(-1, -1));
            bridgeDashboardView.bringToFront();
            setBridgePanelChrome(true);
        } catch (Exception e) {
            bridgeDashboard = null;
            bridgeDashboardView = null;
            Toast.makeText(this, "Panel Ruang Kerja gagal dibuka, coba tombol Ruang Kerja lagi",
                    Toast.LENGTH_LONG).show();
        }
    }

    /** Panel selalu di atas WebView + loading overlay. Tanpa pill melayang. */
    private void bringBridgeChromeToFront() {
        if (bridgeDashboardView != null
                && bridgeDashboardView.getParent() == contentFrame) {
            bridgeDashboardView.bringToFront();
        }
    }

    /** Panel hilang total; bridge + layar kedua tetap jalan di belakang.
     *  Buka lagi hanya lewat tombol Ruang Kerja atau notifikasi. */
    /** Di Ruang Kerja: daftar profil, Backup/Restore, dan teks geser
     *  profil disembunyikan. Tutup panel lewat tombol Tutup hijau
     *  pojok kanan atas (sidebarToggle). */
    private void setBridgePanelChrome(boolean open) {
        bridgePanelOpen = open;
        if (open) {
            sidebarVisible = false;
            if (profileScroller != null) profileScroller.setVisibility(View.GONE);
            if (sidebarActions != null) sidebarActions.setVisibility(View.GONE);
            if (statusView != null) statusView.setVisibility(View.GONE);
        }
        if (sidebarToggle != null) {
            sidebarToggle.setText(open ? "Tutup" : "Profil");
            sidebarToggle.setCompoundDrawables(MuseIcons.icon(
                    open ? MuseIcons.SEMBUNYI : MuseIcons.PROFIL,
                    Color.WHITE, dp(20)), null, null, null);
        }
    }

    private void hideBridgeDashboard(boolean ignored) {
        if (bridgeDashboard != null) bridgeDashboard.detach();
        if (bridgeDashboardView != null && bridgeDashboardView.getParent() instanceof ViewGroup) {
            ((ViewGroup) bridgeDashboardView.getParent()).removeView(bridgeDashboardView);
        }
        bridgeDashboardView = null;
        bridgeDashboard = null;
        setBridgePanelChrome(false);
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
            chip.setTextSize(12);
            chip.setMinHeight(dp(44));
            chip.setMinimumHeight(dp(44));
            chip.setPadding(dp(12), 0, dp(12), 0);
            chip.setCompoundDrawables(MuseIcons.icon(MuseIcons.PROFIL,
                    i == currentIndex ? Color.rgb(22, 22, 22) : Color.rgb(190, 190, 190),
                    dp(18)), null, null, null);
            chip.setCompoundDrawablePadding(dp(6));
            chip.setMaxWidth(dp(132));
            chip.setFocusable(true);
            chip.setClickable(true);
            chip.setTextColor(i == currentIndex ? Color.rgb(22, 22, 22) : Color.rgb(225, 225, 225));
            GradientDrawable chipBg = new GradientDrawable();
            chipBg.setColor(i == currentIndex ? Color.rgb(242, 242, 242) : Color.rgb(38, 38, 38));
            chipBg.setCornerRadius(dp(12));
            if (i != currentIndex) chipBg.setStroke(dp(1), Color.rgb(64, 64, 64));
            chip.setBackground(chipBg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(44));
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
    protected void onResume() {
        super.onResume();
        if (!profileIds.isEmpty()) injectDownloadHook(profileViews.get(profileIds.get(currentIndex)));
        checkFailedHttpDownloads();
        bringBridgeChromeToFront();
    }

    /** Simpan cookie semua profil ke disk sekarang. Tanpa flush,
     *  cookie login hanya di memori dan hilang saat proses dibunuh
     *  sistem/update -> semua profil logout sendiri. */
    private void flushProfileCookies() {
        try {
            for (WebView web : profileViews.values()) {
                try {
                    CookieManager cm = profileCookieManager(web);
                    if (cm != null) cm.flush();
                } catch (Exception ignored) {}
            }
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {}
    }

    @Override
    protected void onPause() {
        persistActiveProfile();
        flushProfileCookies();
        super.onPause();
    }

    @Override
    protected void onStop() {
        flushProfileCookies();
        super.onStop();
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
        boolean dashboardWasOpen = bridgeDashboardView != null
                && bridgeDashboardView.getParent() == contentFrame;
        closePopup();
        contentFrame.removeAllViews();
        contentFrame.addView(selected, new FrameLayout.LayoutParams(-1, -1));
        if (!loadedProfiles.contains(profileId)) {
            if (loadingOverlay.getParent() instanceof ViewGroup) ((ViewGroup) loadingOverlay.getParent()).removeView(loadingOverlay);
            contentFrame.addView(loadingOverlay, new FrameLayout.LayoutParams(-1, -1)); updateLoadingMessage();
        }
        // removeAllViews ikut melepas panel: pasang lagi di paling atas
        // supaya Ruang Kerja tetap bisa dibuka sesudah ganti profil.
        if (dashboardWasOpen && bridgeDashboardView != null) {
            contentFrame.addView(bridgeDashboardView,
                    new FrameLayout.LayoutParams(-1, -1));
        }
        bringBridgeChromeToFront();
        statusView.setText("Akun aktif: " + profileLabels.get(currentIndex) + "  ·  Geser daftar akun di atas");
    }

    private static boolean hostIs(String host, String domain) {
        return host != null && (host.equals(domain) || host.endsWith("." + domain));
    }

    /**
     * Login/OAuth harus tetap di WebView profil yang sama agar cookie dan
     * callback tidak bocor ke browser utama atau profil lain. Tautan biasa
     * di luar Muse dibuka ke browser; sebelumnya target=_blank masuk popup
     * tersembunyi sehingga klik kartu GitHub terasa tidak terjadi apa-apa.
     */
    private static boolean isAuthUrl(Uri uri) {
        if (uri == null) return false;
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.US);
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.US);
        if (host.startsWith("login.") || host.startsWith("accounts.")
                || host.startsWith("auth.") || host.startsWith("oauth.")
                || hostIs(host, "accountscenter.meta.com")
                || hostIs(host, "appleid.apple.com")) return true;
        String[] authPaths = {"/login", "/signin", "/sign-in", "/oauth",
                "/authorize", "/auth/", "/checkpoint", "/accountscenter",
                "/connect", "/sso", "/saml"};
        for (String marker : authPaths) {
            if (path.equals(marker) || path.startsWith(marker + "/")
                    || path.contains(marker + "/")) return true;
        }
        String query = uri.getQuery() == null ? "" : uri.getQuery().toLowerCase(Locale.US);
        return query.contains("response_type=") && query.contains("client_id=")
                || query.contains("code_challenge=");
    }

    private static boolean shouldOpenInBrowser(Uri uri) {
        if (uri == null) return false;
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.US);
        if (!scheme.equals("http") && !scheme.equals("https")) return false;
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.US);
        if (hostIs(host, "muse.ai")) return false;
        return !isAuthUrl(uri);
    }

    private boolean openExternalUrl(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            startActivity(intent);
            Toast.makeText(this, "Membuka tautan di browser", Toast.LENGTH_SHORT).show();
            return true;
        } catch (Exception error) {
            Toast.makeText(this, "Browser tidak ditemukan, tautan dibuka di Muse Manager",
                    Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private boolean handleHttpNavigation(WebView view,
                                         android.webkit.WebResourceRequest request,
                                         boolean popup) {
        if (android.os.Build.VERSION.SDK_INT >= 21 && !request.isForMainFrame()) return false;
        Uri uri = request.getUrl();
        boolean firstPopupNavigation = popup && popupAwaitingFirstNavigation;
        if (popup) popupAwaitingFirstNavigation = false;
        boolean userGesture = android.os.Build.VERSION.SDK_INT < 21 || request.hasGesture();
        if (shouldOpenInBrowser(uri) && (userGesture || firstPopupNavigation)) {
            if (openExternalUrl(uri.toString())) {
                if (popup) closePopup();
                return true;
            }
            // Browser tidak ada: jangan telan klik, muat di WebView ini.
            return false;
        }
        if (popup && popupTitle != null && uri.getHost() != null) {
            popupTitle.setText(uri.getHost());
        }
        return false;
    }

    private void showPopup(WebView popup) {
        closePopup();
        popupWebView = popup;
        popupAwaitingFirstNavigation = true;
        popupOverlay = new LinearLayout(this);
        popupOverlay.setOrientation(LinearLayout.VERTICAL);
        popupOverlay.setBackgroundColor(Color.rgb(22, 22, 22));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), dp(6), dp(8), dp(6));
        popupTitle = new TextView(this);
        popupTitle.setText("Tautan profil");
        popupTitle.setTextColor(Color.WHITE);
        popupTitle.setTextSize(14);
        popupTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        popupTitle.setSingleLine(true);
        header.addView(popupTitle, new LinearLayout.LayoutParams(0, dp(44), 1));
        Button close = new Button(this);
        close.setAllCaps(false);
        close.setText("Tutup");
        close.setTextSize(13);
        close.setTextColor(Color.WHITE);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setColor(Color.rgb(38, 128, 82));
        closeBg.setCornerRadius(dp(12));
        close.setBackground(closeBg);
        close.setOnClickListener(v -> closePopup());
        header.addView(close, new LinearLayout.LayoutParams(-2, dp(44)));
        popupOverlay.addView(header, new LinearLayout.LayoutParams(-1, dp(56)));
        popupOverlay.addView(popup, new LinearLayout.LayoutParams(-1, 0, 1));
        contentFrame.addView(popupOverlay, new FrameLayout.LayoutParams(-1, -1));
        bringBridgeChromeToFront();
    }

    private void closePopup() {
        WebView popup = popupWebView;
        LinearLayout overlay = popupOverlay;
        popupWebView = null;
        popupOverlay = null;
        popupTitle = null;
        popupAwaitingFirstNavigation = false;
        if (overlay != null && overlay.getParent() instanceof ViewGroup) {
            ((ViewGroup) overlay.getParent()).removeView(overlay);
        }
        if (popup != null) {
            try {
                if (popup.getParent() instanceof ViewGroup) {
                    ((ViewGroup) popup.getParent()).removeView(popup);
                }
                popup.stopLoading();
                popup.destroy();
            } catch (Exception ignored) { }
            flushProfileCookies();
        }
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
        web.getSettings().setDatabaseEnabled(true);
        web.getSettings().setCacheMode(android.webkit.WebSettings.LOAD_DEFAULT);
        web.getSettings().setLoadsImagesAutomatically(true);
        web.getSettings().setJavaScriptCanOpenWindowsAutomatically(true);
        web.getSettings().setSupportMultipleWindows(true);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            try { web.getSettings().setSafeBrowsingEnabled(true); }
            catch (Exception ignored) {}
        }
        // CookieManager PROFIL ini, bukan default: dulu yang diatur
        // default dan flush tidak pernah dipanggil, jadi login hilang
        // saat proses mati/update. Sekarang terima + pihak ketiga di
        // profilnya dan flush berkala (lihat flushProfileCookies).
        CookieManager cookieManager = profileCookieManager(web);
        if (cookieManager == null) cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        if (android.os.Build.VERSION.SDK_INT >= 21) cookieManager.setAcceptThirdPartyCookies(web, true);
        web.addJavascriptInterface(new BlobDownloadBridge(web, profileId), "MuseDownloadBridge");
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                java.util.Set<String> origins = new java.util.HashSet<>();
                origins.add("*");
                WebViewCompat.class.getMethod("addDocumentStartJavaScript",
                        WebView.class, String.class, java.util.Set.class)
                        .invoke(null, web, DOWNLOAD_HOOK_JS, origins);
            }
        } catch (Exception ignored) { }
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                if (android.os.Build.VERSION.SDK_INT >= 21 && !request.isForMainFrame()) return false;
                String url = request.getUrl().toString();
                if (url.startsWith("blob:") || url.startsWith("data:")) {
                    MuseDownloadKeeper.init(MuseWebActivity.this);
                    MuseDownloadKeeper.stage("navigasi blob/data ditangkap");
                    view.evaluateJavascript(DOWNLOAD_HOOK_JS
                            + ";window.__museDownloadUrl(" + JSONObject.quote(url)
                            + ",'muse-download')", null);
                    return true;
                }
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    return handleHttpNavigation(view, request, false);
                }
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
                            if (!shouldOpenInBrowser(Uri.parse(fallback))
                                    || !openExternalUrl(fallback)) {
                                view.loadUrl(fallback);
                            }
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
                            if (loadingOverlay.getParent() == null) contentFrame.addView(loadingOverlay, new FrameLayout.LayoutParams(-1, -1)); bringBridgeChromeToFront();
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
                injectDownloadHook(view);
                if (profileIds.get(currentIndex) == profileId && !loadedProfiles.contains(profileId)) updateLoadingMessage();
            }
            @Override public void onReceivedError(WebView view, android.webkit.WebResourceRequest request, android.webkit.WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request.isForMainFrame()) {
                    failedProfiles.add(profileId);
                    loadedProfiles.remove(profileId);
                    if (profileIds.get(currentIndex) == profileId) {
                        if (loadingTitle != null) loadingTitle.setText("Koneksi ke Muse AI terputus atau terlalu lama. Periksa internet, lalu tekan Coba lagi.");
                        if (loadingOverlay.getParent() == null) contentFrame.addView(loadingOverlay, new FrameLayout.LayoutParams(-1, -1)); bringBridgeChromeToFront();
                    }
                }
            }
            @Override public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                injectDownloadHook(view);
            }
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                injectDownloadHook(view);
                if (failedProfiles.contains(profileId)) return;
                loadedProfiles.add(profileId);
                flushProfileCookies();
                if (profileIds.get(currentIndex) == profileId) hideLoadingOverlay();
                view.evaluateJavascript("(function(){if(window.__museKeyboardFix)return;window.__museKeyboardFix=true;var schedule=function(){setTimeout(function(){var e=document.activeElement;if(!e)return;var editable=e.matches&&e.matches('textarea,input,[contenteditable=true],[role=textbox]');if(editable&&e.scrollIntoView)e.scrollIntoView({block:'nearest',inline:'nearest',behavior:'smooth'});},180)};document.addEventListener('focusin',schedule,true);if(window.visualViewport)window.visualViewport.addEventListener('resize',schedule);})();", null);
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture,
                                          android.os.Message resultMsg) {
                try {
                    WebView popup = new WebView(MuseWebActivity.this);
                    try { WebViewCompat.setProfile(popup,
                            String.format(Locale.US, "muse_profile_%03d", profileId)); }
                    catch (Exception ignored) { }
                    popup.getSettings().setJavaScriptEnabled(true);
                    popup.getSettings().setDomStorageEnabled(true);
                    popup.getSettings().setDatabaseEnabled(true);
                    popup.getSettings().setJavaScriptCanOpenWindowsAutomatically(true);
                    popup.getSettings().setSupportMultipleWindows(true);
                    try {
                        CookieManager pcm = profileCookieManager(popup);
                        if (pcm == null) pcm = CookieManager.getInstance();
                        pcm.setAcceptCookie(true);
                        if (android.os.Build.VERSION.SDK_INT >= 21)
                            pcm.setAcceptThirdPartyCookies(popup, true);
                    } catch (Exception ignored) {}
                    popup.addJavascriptInterface(new BlobDownloadBridge(popup, profileId), "MuseDownloadBridge");
                    popup.setDownloadListener((url, ua, cd, mime, len) -> {
                        MuseDownloadKeeper.init(MuseWebActivity.this);
                        MuseDownloadKeeper.stage("unduhan dari jendela popup");
                        if (url != null && (url.startsWith("blob:") || url.startsWith("data:"))) {
                            String name = URLUtil.guessFileName(url, cd, mime);
                            popup.evaluateJavascript(DOWNLOAD_HOOK_JS
                                    + ";window.__museDownloadUrl(" + JSONObject.quote(url)
                                    + "," + JSONObject.quote(name) + ")", null);
                        } else {
                            enqueueDownload(popup, profileId, url, ua, cd, mime);
                        }
                    });
                    popup.setWebViewClient(new WebViewClient() {
                        @Override public void onPageStarted(WebView v, String url,
                                                            android.graphics.Bitmap favicon) {
                            injectDownloadHook(v);
                            Uri uri = Uri.parse(url);
                            if (popupTitle != null && uri.getHost() != null) {
                                popupTitle.setText(uri.getHost());
                            }
                        }
                        @Override public void onPageFinished(WebView v, String url) {
                            injectDownloadHook(v);
                            flushProfileCookies();
                        }
                        @Override public boolean shouldOverrideUrlLoading(WebView v,
                                android.webkit.WebResourceRequest request) {
                            String url = request.getUrl().toString();
                            if (url.startsWith("blob:") || url.startsWith("data:")) {
                                v.evaluateJavascript(DOWNLOAD_HOOK_JS
                                        + ";window.__museDownloadUrl(" + JSONObject.quote(url)
                                        + ",'muse-download')", null);
                                return true;
                            }
                            if (url.startsWith("http://") || url.startsWith("https://")) {
                                return handleHttpNavigation(v, request, true);
                            }
                            try {
                                Intent intent = url.startsWith("intent://")
                                        ? Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                                        : new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                                startActivity(intent);
                            } catch (Exception ignored) { }
                            return true;
                        }
                    });
                    popup.setWebChromeClient(new WebChromeClient() {
                        @Override public void onCloseWindow(WebView window) {
                            if (window == popupWebView) closePopup();
                        }
                        @Override public boolean onShowFileChooser(
                                WebView view, ValueCallback<Uri[]> callback,
                                FileChooserParams params) {
                            if (pendingFileChooser != null) {
                                pendingFileChooser.onReceiveValue(null);
                            }
                            pendingFileChooser = callback;
                            showMuseAttachmentMenu(params);
                            return true;
                        }
                    });
                    showPopup(popup);
                    WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                    transport.setWebView(popup);
                    resultMsg.sendToTarget();
                    MuseDownloadKeeper.init(MuseWebActivity.this);
                    MuseDownloadKeeper.stage("jendela popup terlihat dibuka halaman");
                    return true;
                } catch (Exception error) {
                    MuseDownloadKeeper.init(MuseWebActivity.this);
                    MuseDownloadKeeper.stage("popup gagal: " + error);
                    return false;
                }
            }
            @Override public void onCloseWindow(WebView window) {
                if (window == popupWebView) closePopup();
            }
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
                if (url != null && (url.startsWith("blob:") || url.startsWith("data:"))) {
                    // Blob hanya hidup di halaman ini: unduh lewat bridge JS.
                    String name = URLUtil.guessFileName(url, contentDisposition, mimeType);
                    MuseDownloadKeeper.init(MuseWebActivity.this);
                    MuseDownloadKeeper.stage("blob/data via DownloadListener: " + name);
                    web.evaluateJavascript(DOWNLOAD_HOOK_JS
                            + ";window.__museDownloadUrl(" + JSONObject.quote(url)
                            + "," + JSONObject.quote(name) + ")", null);
                    Toast.makeText(MuseWebActivity.this, "Unduhan dimulai · " + name, Toast.LENGTH_LONG).show();
                    return;
                }
                enqueueDownload(web, profileId, url, userAgent, contentDisposition, mimeType);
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

    private void enqueueDownload(WebView web, int profileId, String url, String userAgent, String contentDisposition, String mimeType) {
        try {
            if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
                Toast.makeText(this, "Tautan unduhan tidak didukung", Toast.LENGTH_LONG).show();
                return;
            }
            // Downloader sendiri jadi jalur utama: DownloadManager sistem gagal
            // ERROR_HTTP_DATA_ERROR sesudah ~6 menit untuk URL bertanda tangan
            // muse.ai dan memotong nama jadi .bin. DownloadManager hanya
            // fallback bila downloader sendiri gagal dimulai.
            String referer = null;
            try { if (web != null) referer = web.getUrl(); } catch (Exception ignored) { }
            String fileName = MuseHttpDownloader.initialName(url, contentDisposition, mimeType);
            MuseDownloadKeeper.init(this);
            MuseHttpDownloader.start(this, profileId, url, userAgent, referer,
                    contentDisposition, mimeType, profileCookieManager(web));
            Toast.makeText(this, "Unduhan dimulai \u00b7 " + fileName, Toast.LENGTH_LONG).show();
        } catch (Exception error) {
            MuseDownloadKeeper.init(this);
            MuseDownloadKeeper.stage("http downloader sendiri gagal mulai, fallback DownloadManager: " + error);
            enqueueDownloadManagerFallback(web, profileId, url, userAgent, contentDisposition, mimeType);
        }
    }

    private void enqueueDownloadManagerFallback(WebView web, int profileId, String url,
                                                String userAgent, String contentDisposition,
                                                String mimeType) {
        try {
            String fileName = uniqueDownloadName(
                    MuseHttpDownloader.initialName(url, contentDisposition, mimeType));
            DownloadManager manager = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (manager == null) {
                Toast.makeText(this, "Layanan unduhan Android tidak tersedia", Toast.LENGTH_LONG).show();
                return;
            }
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            request.setTitle(fileName);
            request.setDescription("Muse AI \u00b7 Menyimpan ke folder Unduhan");
            request.setMimeType(mimeType == null || mimeType.isEmpty() ? "application/octet-stream" : mimeType);
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
            request.setAllowedOverMetered(true);
            request.setAllowedOverRoaming(true);
            if (userAgent != null && !userAgent.isEmpty()) request.addRequestHeader("User-Agent", userAgent);
            try {
                if (web != null && web.getUrl() != null) request.addRequestHeader("Referer", web.getUrl());
            } catch (Exception ignored) { }
            String cookie = profileCookie(web, url);
            if (cookie != null && !cookie.isEmpty()) request.addRequestHeader("Cookie", cookie);
            long downloadId = manager.enqueue(request);
            rememberHttpDownload(downloadId, profileId, url, userAgent, contentDisposition, mimeType, fileName);
            MuseDownloadKeeper.init(this);
            MuseDownloadKeeper.stage("http mulai fallback DownloadManager " + fileName + " (profil " + profileId + ")");
            MuseDownloadKeeper.ui("\u2b07 Mengunduh " + fileName + " \u2026 (DownloadManager)", true, false);
            MuseDownloadKeeper.warnIfNotificationsOff();
            Toast.makeText(this, "Unduhan dimulai \u00b7 " + fileName, Toast.LENGTH_LONG).show();
        } catch (Exception error) {
            MuseDownloadKeeper.init(this);
            MuseDownloadKeeper.stage("http gagal mulai: " + error);
            Toast.makeText(this, "Gagal memulai unduhan: " + error.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** CookieManager sesi profil WebView ini (multi-profile), bukan default. */
    private CookieManager profileCookieManager(WebView web) {
        try {
            Object profile = WebViewCompat.class.getMethod("getProfile", WebView.class).invoke(null, web);
            if (profile != null) {
                Object cm = profile.getClass().getMethod("getCookieManager").invoke(profile);
                if (cm instanceof CookieManager) return (CookieManager) cm;
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** DownloadManager menolak nama yang sudah ada (ERROR_FILE_ALREADY_EXISTS),
     *  jadi unduhan kedua dengan nama sama selalu gagal. Beri nama unik. */
    private String uniqueDownloadName(String fileName) {
        try {
            java.io.File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (fileName == null || fileName.trim().isEmpty()) fileName = "muse-download";
            fileName = fileName.replaceAll("[\\\\/:*?\"<>|]", "_");
            if (dir == null || !new java.io.File(dir, fileName).exists()) return fileName;
            int dot = fileName.lastIndexOf('.');
            String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
            String ext = dot > 0 ? fileName.substring(dot) : "";
            for (int i = 1; i < 1000; i++) {
                String candidate = stem + " (" + i + ")" + ext;
                if (!new java.io.File(dir, candidate).exists()) return candidate;
            }
        } catch (Exception ignored) { }
        return fileName;
    }

    /** Cookie sesi profil WebView ini (multi-profile), bukan cookie default. */
    private String profileCookie(WebView web, String url) {
        try {
            Object profile = WebViewCompat.class.getMethod("getProfile", WebView.class).invoke(null, web);
            if (profile != null) {
                Object cm = profile.getClass().getMethod("getCookieManager").invoke(profile);
                if (cm instanceof CookieManager) {
                    String cookie = ((CookieManager) cm).getCookie(url);
                    if (cookie != null && !cookie.isEmpty()) return cookie;
                }
            }
        } catch (Exception ignored) { }
        try { return CookieManager.getInstance().getCookie(url); } catch (Exception ignored) { return null; }
    }

    private void rememberHttpDownload(long downloadId, int profileId, String url, String userAgent,
                                      String contentDisposition, String mimeType, String fileName) {
        try {
            android.content.SharedPreferences prefs = getSharedPreferences("muse_downloads_retry", MODE_PRIVATE);
            JSONArray list = new JSONArray(prefs.getString("http_downloads", "[]"));
            JSONArray kept = new JSONArray();
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item != null && item.optLong("id", -1) != downloadId) kept.put(item);
            }
            JSONObject item = new JSONObject();
            item.put("id", downloadId);
            item.put("profileId", profileId);
            item.put("url", url);
            item.put("userAgent", userAgent == null ? "" : userAgent);
            item.put("contentDisposition", contentDisposition == null ? "" : contentDisposition);
            item.put("mimeType", mimeType == null ? "" : mimeType);
            item.put("fileName", fileName);
            kept.put(item);
            prefs.edit().putString("http_downloads", kept.toString()).apply();
        } catch (Exception ignored) { }
    }

    /** Unduhan HTTP jalan di DownloadManager sistem (tahan keluar aplikasi);
     *  yang gagal ditawarkan Coba Lagi dengan cookie sesi profil segar. */
    private void checkFailedHttpDownloads() {
        try {
            android.content.SharedPreferences prefs = getSharedPreferences("muse_downloads_retry", MODE_PRIVATE);
            JSONArray list = new JSONArray(prefs.getString("http_downloads", "[]"));
            if (list.length() == 0) return;
            DownloadManager manager = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (manager == null) return;
            JSONArray kept = new JSONArray();
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                long id = item.optLong("id", -1);
                int status = -1; int reason = 0;
                try (android.database.Cursor cursor = manager.query(
                        new DownloadManager.Query().setFilterById(id))) {
                    if (cursor != null && cursor.moveToFirst()) {
                        status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                        reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON));
                    }
                } catch (Exception ignored) { }
                if (status == DownloadManager.STATUS_FAILED) {
                    MuseDownloadKeeper.init(this);
                    MuseDownloadKeeper.stage("http gagal " + item.optString("fileName", "file")
                            + ": " + httpReasonText(reason));
                    showHttpDownloadRetry(item, reason);
                } else if (status == DownloadManager.STATUS_RUNNING
                        || status == DownloadManager.STATUS_PENDING
                        || status == DownloadManager.STATUS_PAUSED) {
                    kept.put(item);
                }
            }
            prefs.edit().putString("http_downloads", kept.toString()).apply();
        } catch (Exception ignored) { }
    }

    private void showHttpDownloadRetry(final JSONObject item, int reason) {
        if (isFinishing() || isDestroyed()) return;
        String fileName = item.optString("fileName", "file");
        new AlertDialog.Builder(this)
                .setTitle("Unduhan gagal")
                .setMessage(fileName + "\nAlasan: " + httpReasonText(reason)
                        + ". Coba lagi sekarang?")
                .setNegativeButton("Nanti", null)
                .setPositiveButton("Coba Lagi", (dialog, which) -> {
                    int profileId = item.optInt("profileId", -1);
                    WebView web = profileViews.get(profileId);
                    enqueueDownload(web, profileId, item.optString("url"),
                            item.optString("userAgent"), item.optString("contentDisposition"),
                            item.optString("mimeType"));
                })
                .show();
    }

    private static String httpReasonText(int reason) {
        switch (reason) {
            case DownloadManager.ERROR_FILE_ALREADY_EXISTS: return "file dengan nama sama sudah ada";
            case DownloadManager.ERROR_FILE_ERROR: return "tidak bisa menulis file (penyimpanan/izin)";
            case DownloadManager.ERROR_HTTP_DATA_ERROR: return "data HTTP terputus";
            case DownloadManager.ERROR_TOO_MANY_REDIRECTS: return "terlalu banyak redirect";
            case DownloadManager.ERROR_UNHANDLED_HTTP_CODE: return "server menolak (kode HTTP tidak ditangani, mungkin sesi/login kedaluwarsa)";
            case DownloadManager.ERROR_CANNOT_RESUME: return "unduhan tidak bisa dilanjutkan";
            case DownloadManager.ERROR_DEVICE_NOT_FOUND: return "penyimpanan tidak ditemukan";
            case DownloadManager.ERROR_INSUFFICIENT_SPACE: return "penyimpanan penuh";
            default: return "kode " + reason + " (koneksi/server)";
        }
    }

    private class BlobDownloadBridge {
        private final WebView web;
        private final int profileId;
        BlobDownloadBridge(WebView web, int profileId) {
            this.web = web;
            this.profileId = profileId;
        }
        @JavascriptInterface public void begin(String fileName) {
            MuseDownloadKeeper.begin(MuseWebActivity.this, fileName);
        }
        @JavascriptInterface public String start(String fileName, String mimeType, long totalBytes) {
            return MuseDownloadKeeper.start(MuseWebActivity.this, web, profileId, fileName, mimeType, totalBytes);
        }
        @JavascriptInterface public boolean write(String id, String chunk) {
            return MuseDownloadKeeper.write(id, chunk);
        }
        @JavascriptInterface public void finish(String id) {
            MuseDownloadKeeper.finish(id);
        }
        @JavascriptInterface public void fail(String id, String reason) {
            if (id == null || id.isEmpty()) {
                MuseDownloadKeeper.init(MuseWebActivity.this);
                MuseDownloadKeeper.stage("blob gagal sebelum file dibuat: " + reason);
                runOnUiThread(() -> Toast.makeText(MuseWebActivity.this,
                        "Unduhan gagal: " + reason, Toast.LENGTH_LONG).show());
                return;
            }
            MuseDownloadKeeper.fail(id, reason);
        }
    }

    private void buildNativeLoadingOverlay() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setPadding(dp(24), dp(28), dp(24), dp(28));
        panel.setBackgroundColor(Color.rgb(247, 247, 247));

        android.widget.ImageView brandIcon = new android.widget.ImageView(this);
        brandIcon.setImageDrawable(MuseIcons.icon(MuseIcons.PROFIL,
                Color.rgb(22, 22, 22), dp(44)));
        panel.addView(brandIcon, new LinearLayout.LayoutParams(dp(52), dp(52)));
        TextView brand = new TextView(this);
        brand.setText("Muse AI");
        brand.setTextColor(Color.rgb(22, 22, 22));
        brand.setTextSize(24);
        brand.setTypeface(null, android.graphics.Typeface.BOLD);
        panel.addView(brand);

        loadingTitle = new TextView(this);
        loadingTitle.setText("Menyiapkan ruang akun...");
        loadingTitle.setTextColor(Color.rgb(90, 90, 90));
        loadingTitle.setTextSize(13);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(-1, -2);
        titleLp.topMargin = dp(8);
        panel.addView(loadingTitle, titleLp);

        ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setIndeterminateTintList(android.content.res.ColorStateList
                .valueOf(Color.rgb(38, 128, 82)));
        LinearLayout.LayoutParams progressLp = new LinearLayout.LayoutParams(-1, dp(5));
        progressLp.topMargin = dp(22);
        panel.addView(progress, progressLp);

        for (int i = 0; i < 3; i++) {
            View skeleton = new View(this);
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(Color.rgb(232, 232, 232));
            shape.setCornerRadius(dp(12));
            skeleton.setBackground(shape);
            LinearLayout.LayoutParams row = new LinearLayout.LayoutParams(-1, dp(i == 1 ? 72 : 48));
            row.topMargin = dp(16);
            panel.addView(skeleton, row);
        }

        Button retry = new Button(this);
        retry.setText("Coba lagi");
        retry.setAllCaps(false);
        retry.setTextColor(Color.WHITE);
        GradientDrawable retryBg = new GradientDrawable();
        retryBg.setColor(Color.rgb(22, 22, 22));
        retryBg.setCornerRadius(dp(12));
        retry.setBackground(retryBg);
        retry.setPadding(dp(20), 0, dp(20), 0);
        retry.setOnClickListener(v -> retryProfile(profileIds.get(currentIndex)));
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(-2, dp(44));
        retryLp.topMargin = dp(18);
        panel.addView(retry, retryLp);

        loadingOverlay = new FrameLayout(this);
        loadingOverlay.setBackgroundColor(Color.rgb(247, 247, 247));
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
                contentFrame.addView(loadingOverlay, new FrameLayout.LayoutParams(-1, -1)); bringBridgeChromeToFront();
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
        body.setTextColor(Color.rgb(34, 34, 34));
        body.setPadding(dp(22), dp(24), dp(22), dp(24));
        webContainer.addView(body, new LinearLayout.LayoutParams(-1, -2));
    }

    private android.graphics.drawable.Drawable pillBackground(int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(12));
        shape.setStroke(dp(1), Color.rgb(38, 128, 82));
        return shape;
    }

    /** Tombol menu header: permukaan arang datar, ikon gambar sendiri + label. */
    private Button headerActionButton(String label, int iconKind) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(12);
        button.setTextColor(Color.rgb(242, 242, 242));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(38, 38, 38));
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), Color.rgb(64, 64, 64));
        button.setBackground(bg);
        button.setCompoundDrawables(MuseIcons.icon(iconKind,
                Color.rgb(242, 242, 242), dp(18)), null, null, null);
        button.setCompoundDrawablePadding(dp(6));
        return button;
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
        if (popupWebView != null) {
            if (popupWebView.canGoBack()) popupWebView.goBack();
            else closePopup();
            return;
        }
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
        closePopup();
        if (connectivityManager != null && networkCallback != null) {
            try { connectivityManager.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) { }
        }
        // Unduhan blob yang berjalan TIDAK ditutup/dihapus di sini:
        // state-nya di MuseDownloadKeeper (application-scope) dan WebView
        // pengunduh dipertahankan sampai selesai/gagal.
        for (WebView web : profileViews.values()) {
            if (web.getParent() instanceof ViewGroup) {
                ((ViewGroup) web.getParent()).removeView(web);
            }
            if (!MuseDownloadKeeper.isKept(web)) web.destroy();
        }
        profileViews.clear();
        super.onDestroy();
    }
}
