package com.kerenpandi.musemanager;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;

/**
 * Panel sederhana: ini "ruang kerja kedua" untuk Muse.
 * Pengguna cukup tap Mulai Kerja sekali; panel bisa disembunyikan dan
 * bridge + layar kedua tetap jalan. Detail teknis ada di menu Lanjutan.
 */
public final class BridgeDashboard {
    private final Activity activity;
    private final AndroidControlBridge bridge;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView bigStatus;
    private TextView detailStatus;
    private TextView advancedView;
    private TextView logView;
    private LinearLayout advancedBox;
    private LinearLayout pairingBox;
    private LinearLayout agentsList;
    private String agentsSignature = "";
    private TextView queueStatus;
    private LinearLayout displaysList;
    private String displaysSignature = "";
    private Button forceReleaseButton;
    private TextView accessibilityStatus;
    private Button accessibilityButton;
    private LinearLayout updateBox;
    private TextView updateDetail;
    private TextView pairingCodeView;
    private TextView pairingCountdown;
    private EditText terminalInput;
    private ScrollView terminalScroll;
    private TextView terminalPrompt;
    private int terminalHistoryIndex = -1;
    private boolean terminalCtrlArmed;
    private TextView terminalOutput;
    private LinearLayout terminalHistoryBox;
    private final java.util.List<String> terminalHistory = new java.util.ArrayList<>();
    private volatile boolean terminalRunning;
    private String terminalShell = "shizuku";
    private TextView termuxStatusView;
    private Button termuxActivateButton;
    private Button termuxDeleteButton;
    private String lastAdvancedText = "";
    private String lastLogText = "";
    private Button shellShizukuButton;
    private Button shellTermuxButton;
    private TextView mcpSshStatusView;
    private TextView chatgptTunnelStatusView;
    private Button chatgptTunnelButton;
    private EditText sshKeyInput;
    private boolean attached;
    // ANR fix: status berat dihitung background, UI hanya menerapkan.
    private volatile boolean refreshRunning;
    private volatile JSONObject cachedStatus;
    private volatile JSONObject cachedTermux;
    private volatile JSONObject cachedSsh;
    // Status tap Mulai Kerja: tidak boleh diam/reset tanpa penjelasan.
    private volatile boolean startPreparing;
    private volatile boolean refreshPending;
    private volatile String startError = "";
    private volatile long startStartedAt;
    private Runnable onHide;
    private Runnable onClose;
    private int currentTab = 0;
    private JSONObject lastUpdateInfo;
    private long lastUpdateCheckAt;
    private java.util.function.IntConsumer selectTab;

    public BridgeDashboard(Activity activity) {
        this.activity = activity;
        this.bridge = AndroidControlBridge.get(activity);
    }

    public View buildView(Runnable onClose, Runnable onHide) {
        this.onHide = onHide;
        this.onClose = onClose;
        // Desain pengguna (DesainUI 2026-12-30): latar hitam, kartu atas
        // tengah, Mulai putih besar, STOP merah,
        // ruang kosong lega, menu bawah tetap.
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setPadding(dp(16), dp(12), dp(16), dp(24));

        LinearLayout statusCard = new LinearLayout(activity);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setGravity(Gravity.CENTER);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.rgb(20, 20, 25));
        cardBg.setCornerRadius(dp(16));
        statusCard.setBackground(cardBg);
        statusCard.setPadding(dp(20), dp(36), dp(20), dp(36));
        TextView title = text("Ruang Kerja", 20, Color.WHITE, false);
        title.setGravity(Gravity.CENTER);
        statusCard.addView(title);
        bigStatus = text("Belum mulai", 20, Color.WHITE, false);
        bigStatus.setGravity(Gravity.CENTER);
        bigStatus.setPadding(0, dp(6), 0, 0);
        statusCard.addView(bigStatus);
        detailStatus = text("", 13, Color.rgb(190, 190, 190), false);
        detailStatus.setGravity(Gravity.CENTER);
        detailStatus.setPadding(0, dp(10), 0, 0);
        detailStatus.setLineSpacing(dp(2), 1f);
        statusCard.addView(detailStatus);
        root.addView(statusCard, new LinearLayout.LayoutParams(-1, -2));

        Button start = designButton("Mulai Kerja",
                Color.rgb(245, 245, 245), Color.rgb(20, 20, 25));
        start.setOnClickListener(v -> mulaiKerja());
        LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(-1, dp(56));
        startLp.setMargins(0, dp(12), 0, 0);
        root.addView(start, startLp);

        Button stop = designButton("STOP",
                Color.rgb(198, 40, 40), Color.WHITE);
        stop.setOnClickListener(v -> {
            new Thread(() -> { bridge.stop(); handler.post(this::refresh); },
                    "muse-panel-stop").start();
        });
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(-1, dp(56));
        stopLp.setMargins(0, dp(12), 0, 0);
        root.addView(stop, stopLp);

        final Button privacyToggle = designButton("", Color.rgb(31, 31, 36),
                Color.WHITE);
        Runnable privacyLabel = () -> privacyToggle.setText(
                BridgePrivacy.isTextBlocked(activity)
                        ? "Blokir teks: HIDUP (agent hanya lihat gambar)"
                        : "Blokir teks: mati");
        privacyLabel.run();
        privacyToggle.setTextSize(14);
        privacyToggle.setOnClickListener(v -> {
            boolean now = !BridgePrivacy.isTextBlocked(activity);
            BridgePrivacy.setTextBlocked(activity, now);
            privacyLabel.run();
            Toast.makeText(activity, now
                    ? "Blokir teks hidup: agent hanya lihat gambar layar"
                    : "Blokir teks mati: agent bisa baca teks lagi",
                    Toast.LENGTH_LONG).show();
        });
        LinearLayout.LayoutParams privacyLp =
                new LinearLayout.LayoutParams(-1, dp(52));
        privacyLp.setMargins(0, dp(12), 0, 0);
        root.addView(privacyToggle, privacyLp);

        Button adbPair = designButton("Pairing ADB (sekali, tanpa root)",
                Color.rgb(31, 31, 36), Color.WHITE);
        adbPair.setTextSize(14);
        adbPair.setOnClickListener(v -> showAdbPairing());
        LinearLayout.LayoutParams adbLp =
                new LinearLayout.LayoutParams(-1, dp(52));
        adbLp.setMargins(0, dp(12), 0, 0);
        root.addView(adbPair, adbLp);


        Button floatingPreview = button("Lihat layar melayang", v -> {
            if (!bridge.isRunning()) {
                Toast.makeText(activity, "Tap Mulai Kerja dulu",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (!bridge.displays().isActive()) {
                Toast.makeText(activity,
                        "Belum ada layar aktif; layar dibuat saat agent kerja",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            detach();
            if (this.onHide != null) this.onHide.run();
            BridgeFloatingPreview.show(activity);
        });
        floatingPreview.setCompoundDrawables(MuseIcons.icon(MuseIcons.RUANG,
                Color.rgb(242, 242, 242), dp(20)), null, null, null);
        floatingPreview.setCompoundDrawablePadding(dp(8));
        LinearLayout.LayoutParams previewLp =
                new LinearLayout.LayoutParams(-1, dp(52));
        previewLp.setMargins(0, dp(12), 0, dp(4));
        floatingPreview.setLayoutParams(previewLp);

        // ---- Menu: Profil / Agent / Terminal / Log (ikon + label) ----
        LinearLayout tabBar = new LinearLayout(activity);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackgroundColor(Color.rgb(27, 27, 33));
        tabBar.setPadding(dp(8), dp(10), dp(8), dp(12));
        final LinearLayout tabProfil = new LinearLayout(activity);
        final LinearLayout tabAgent = new LinearLayout(activity);
        final LinearLayout tabTerminal = new LinearLayout(activity);
        final LinearLayout tabLog = new LinearLayout(activity);
        for (LinearLayout tab : new LinearLayout[]{tabProfil, tabAgent, tabTerminal, tabLog}) {
            tab.setOrientation(LinearLayout.VERTICAL);
        }
        final Button[] tabButtons = new Button[4];
        final LinearLayout[] tabPages = {tabProfil, tabAgent, tabTerminal, tabLog};
        String[] tabNames = {"Profil", "Agent", "Terminal", "Log"};
        // Ikon persis desain pengguna: rumah, kaca pembesar, orang, matahari.
        int[] tabIcons = {MuseIcons.RUMAH, MuseIcons.CARI,
                MuseIcons.PROFIL, MuseIcons.MATAHARI};
        selectTab = index -> {
            currentTab = index;
            for (int j = 0; j < tabPages.length; j++) {
                boolean aktif = j == index;
                tabPages[j].setVisibility(aktif ? View.VISIBLE : View.GONE);
                int fg = aktif ? Color.WHITE : Color.rgb(175, 175, 185);
                tabButtons[j].setTextColor(fg);
                tabButtons[j].setTypeface(null,
                        aktif ? Typeface.BOLD : Typeface.NORMAL);
                tabButtons[j].setBackgroundColor(Color.TRANSPARENT);
                tabButtons[j].setCompoundDrawables(null,
                        MuseIcons.icon(tabIcons[j], fg, dp(30)), null, null);
            }
        };
        for (int i = 0; i < tabNames.length; i++) {
            final int tabIndex = i;
            tabButtons[i] = button(tabNames[i], v -> {
                selectTab.accept(tabIndex);
                refresh();
            });
            tabButtons[i].setTextSize(13);
            tabButtons[i].setCompoundDrawablePadding(dp(4));
            tabButtons[i].setPadding(dp(2), dp(6), dp(2), dp(4));
            LinearLayout.LayoutParams tabLp =
                    new LinearLayout.LayoutParams(0, dp(72), 1);
            tabBar.addView(tabButtons[i], tabLp);
        }
        for (LinearLayout tab : tabPages) {
            tab.setPadding(dp(4), dp(18), dp(4), 0);
            root.addView(tab);
        }
        tabAgent.addView(floatingPreview, 0);
        // Sedang jalan: langsung Agent (kode pairing di sana).
        // Belum mulai: Profil, panel tetap sederhana.
        selectTab.accept(bridge.isRunning() ? 1 : 0);

        // ---- Profil: pintu balik ke daftar profil Muse ----
        LinearLayout profilCard = card(Color.rgb(31, 31, 31), Color.rgb(64, 64, 64));
        LinearLayout profilRow = new LinearLayout(activity);
        profilRow.setOrientation(LinearLayout.HORIZONTAL);
        profilRow.setGravity(Gravity.CENTER_VERTICAL);
        ImageView profilIcon = new ImageView(activity);
        profilIcon.setImageDrawable(MuseIcons.icon(MuseIcons.PROFIL,
                Color.rgb(242, 242, 242), dp(34)));
        LinearLayout.LayoutParams profilIconLp =
                new LinearLayout.LayoutParams(dp(40), dp(40));
        profilIconLp.setMargins(0, 0, dp(12), 0);
        profilRow.addView(profilIcon, profilIconLp);
        LinearLayout profilTexts = new LinearLayout(activity);
        profilTexts.setOrientation(LinearLayout.VERTICAL);
        profilTexts.addView(text("Profil Muse", 17, Color.WHITE, true));
        profilTexts.addView(text("100 profil, akun dan login terpisah.",
                13, Color.rgb(190, 190, 190), false));
        profilRow.addView(profilTexts, new LinearLayout.LayoutParams(0, -2, 1));
        profilCard.addView(profilRow);
        Button bukaProfil = bigButton("Buka Profil",
                Color.rgb(242, 242, 242), Color.rgb(22, 22, 22), MuseIcons.PROFIL);
        bukaProfil.setOnClickListener(v -> {
            detach();
            if (onClose != null) onClose.run();
        });
        LinearLayout.LayoutParams bukaLp = new LinearLayout.LayoutParams(-1, dp(56));
        bukaLp.setMargins(0, dp(14), 0, 0);
        profilCard.addView(bukaProfil, bukaLp);
        tabProfil.addView(profilCard);
        TextView profilNote = text(
                "Ruang Kerja tetap jalan di belakang saat kamu "
                        + "memakai profil. Berhenti hanya lewat STOP.",
                12, Color.rgb(170, 170, 170), false);
        profilNote.setLineSpacing(dp(2), 1f);
        profilNote.setPadding(dp(2), dp(8), dp(2), 0);
        tabProfil.addView(profilNote);

        // Kotak kode pairing di panel utama: besar, monospace, tap = salin.
        pairingBox = card(Color.rgb(31, 31, 31), Color.rgb(38, 128, 82));
        pairingBox.setVisibility(View.GONE);
        pairingBox.addView(text("Kode pairing — tap kode atau Salin Kode, lalu tempel ke chat Muse",
                12, Color.rgb(205, 205, 205), false));
        pairingCodeView = text("", 26, Color.WHITE, true);
        pairingCodeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pairingCodeView.setGravity(Gravity.CENTER);
        pairingCodeView.setPadding(0, dp(8), 0, dp(4));
        pairingCodeView.setOnClickListener(v -> copyPairingCode());
        pairingBox.addView(pairingCodeView);
        pairingCountdown = text("", 12, Color.rgb(240, 196, 96), false);
        pairingCountdown.setGravity(Gravity.CENTER);
        pairingBox.addView(pairingCountdown);
        LinearLayout pairingRow = new LinearLayout(activity);
        pairingRow.setOrientation(LinearLayout.HORIZONTAL);
        pairingRow.setPadding(0, dp(8), 0, 0);
        pairingRow.addView(button("Salin Kode", v -> copyPairingCode()),
                new LinearLayout.LayoutParams(0, dp(52), 1));
        pairingRow.addView(button("Kode Pairing Baru", v -> {
            bridge.newPairingCode();
            refresh();
        }), new LinearLayout.LayoutParams(0, dp(52), 1));
        pairingBox.addView(pairingRow);
        tabAgent.addView(pairingBox);

        // ---- Agent terhubung (multi-agent) ----
        TextView agentsTitle = text("Agent Terhubung", 17, Color.WHITE, true);
        agentsTitle.setPadding(0, dp(16), 0, dp(2));
        tabAgent.addView(agentsTitle);
        TextView agentsNote = text(
                "Tiap agent pairing sendiri, bisa dicabut satu-satu. "
                        + "Maks 4 agent kerja bersamaan, tiap agent layar "
                        + "sendiri; agent kelima antre.",
                12, Color.rgb(170, 170, 170), false);
        agentsNote.setLineSpacing(dp(2), 1f);
        agentsNote.setPadding(0, 0, 0, dp(8));
        tabAgent.addView(agentsNote);
        LinearLayout agentsCard = card(Color.rgb(31, 31, 31), Color.rgb(64, 64, 64));
        agentsList = new LinearLayout(activity);
        agentsList.setOrientation(LinearLayout.VERTICAL);
        agentsCard.addView(agentsList);
        LinearLayout agentsRow = new LinearLayout(activity);
        agentsRow.setOrientation(LinearLayout.HORIZONTAL);
        agentsRow.setPadding(0, dp(10), 0, 0);
        agentsRow.addView(button("Kode Agent Baru", v -> {
            if (bridge.agentCount() >= bridge.maxAgents()) {
                Toast.makeText(activity, "Agent sudah penuh (maks "
                        + bridge.maxAgents() + "). Cabut satu dulu.",
                        Toast.LENGTH_LONG).show();
                return;
            }
            if (!bridge.isRunning()) {
                Toast.makeText(activity, "Tap Mulai Kerja dulu",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            bridge.newPairingCode();
            refresh();
            Toast.makeText(activity,
                    "Kode agent baru tampil di kotak kode pairing di atas",
                    Toast.LENGTH_SHORT).show();
        }), new LinearLayout.LayoutParams(0, dp(52), 1));
        agentsRow.addView(button("Salin Instruksi Agent", v -> copyText(
                "Instruksi agent Muse", agentInstructions(),
                "Instruksi tersalin, tempel ke Muse lain")),
                new LinearLayout.LayoutParams(0, dp(52), 1));
        agentsCard.addView(agentsRow);
        tabAgent.addView(agentsCard);

        // ---- Empat layar agent: status + melayang + STOP per layar ----
        TextView queueTitle = text("Empat Layar Agent", 17, Color.WHITE, true);
        queueTitle.setPadding(0, dp(16), 0, dp(2));
        tabAgent.addView(queueTitle);
        TextView queueNote = text(
                "Tiap agent layar sendiri, tidak berebutan. Layar dibuat "
                        + "saat agent mulai kerja, dilepas saat idle lama "
                        + "atau STOP layarnya.",
                12, Color.rgb(170, 170, 170), false);
        queueNote.setLineSpacing(dp(2), 1f);
        queueNote.setPadding(0, 0, 0, dp(8));
        tabAgent.addView(queueNote);
        LinearLayout queueCard = card(Color.rgb(31, 31, 31), Color.rgb(64, 64, 64));
        displaysList = new LinearLayout(activity);
        displaysList.setOrientation(LinearLayout.VERTICAL);
        queueCard.addView(displaysList);
        queueStatus = text("", 12, Color.rgb(170, 170, 170), false);
        queueStatus.setLineSpacing(dp(2), 1f);
        queueStatus.setPadding(0, dp(8), 0, 0);
        queueCard.addView(queueStatus);
        forceReleaseButton = button("Bebaskan Semua Layar", v -> {
            bridge.forceReleaseScreenLock();
            Toast.makeText(activity, "Semua layar dibebaskan, bridge tetap jalan",
                    Toast.LENGTH_SHORT).show();
            handler.postDelayed(this::refresh, 600);
        });
        LinearLayout queueRow = new LinearLayout(activity);
        queueRow.setOrientation(LinearLayout.HORIZONTAL);
        queueRow.setPadding(0, dp(10), 0, 0);
        queueRow.addView(forceReleaseButton,
                new LinearLayout.LayoutParams(0, dp(52), 1));
        queueCard.addView(queueRow);
        tabAgent.addView(queueCard);

        // ---- Aksesibilitas: mata + jari akurat khusus layar kedua ----
        TextView a11yTitle = text("Aksesibilitas (kontrol akurat)", 17, Color.WHITE, true);
        a11yTitle.setPadding(0, dp(16), 0, dp(2));
        tabAgent.addView(a11yTitle);
        TextView a11yNote = text(
                "Muse membaca tombol dan tap persis di layar kedua. "
                        + "Layar utamamu tidak dibaca. STOP langsung mematikan.",
                12, Color.rgb(170, 170, 170), false);
        a11yNote.setLineSpacing(dp(2), 1f);
        a11yNote.setPadding(0, 0, 0, dp(8));
        tabAgent.addView(a11yNote);
        LinearLayout a11yCard = card(Color.rgb(31, 31, 31), Color.rgb(64, 64, 64));
        accessibilityStatus = text("Aksesibilitas: memeriksa…", 14, Color.WHITE, false);
        accessibilityStatus.setLineSpacing(dp(2), 1f);
        a11yCard.addView(accessibilityStatus);
        accessibilityButton = bigButton("Aktifkan Aksesibilitas",
                Color.rgb(38, 128, 82), Color.WHITE, MuseIcons.AGENT);
        accessibilityButton.setOnClickListener(v -> {
            try {
                android.content.Intent intent = new android.content.Intent(
                        android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(intent);
                Toast.makeText(activity,
                        "Cari \"Muse Manager\" lalu nyalakan, terus kembali ke sini",
                        Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(activity,
                        "Buka Pengaturan > Aksesibilitas > Muse Manager, lalu nyalakan",
                        Toast.LENGTH_LONG).show();
            }
        });
        LinearLayout.LayoutParams a11yBtnLp =
                new LinearLayout.LayoutParams(-1, dp(56));
        a11yBtnLp.setMargins(0, dp(10), 0, 0);
        a11yCard.addView(accessibilityButton, a11yBtnLp);
        tabAgent.addView(a11yCard);

        // Kotak update sendiri: muncul hanya bila APK update terverifikasi menunggu.
        updateBox = card(Color.rgb(27, 38, 32), Color.rgb(74, 178, 124));
        updateBox.setVisibility(View.GONE);
        updateBox.addView(text("Update tersedia", 17, Color.WHITE, true));
        updateDetail = text("", 13, Color.rgb(210, 235, 220), false);
        updateDetail.setPadding(0, dp(4), 0, dp(10));
        updateBox.addView(updateDetail);
        Button updateButton = bigButton("Update sekarang", Color.rgb(38, 128, 82), Color.WHITE, MuseIcons.PLAY);
        updateButton.setOnClickListener(v -> {
            BridgeUpdateManager.install(activity, bridge.audit());
            refresh();
        });
        updateBox.addView(updateButton);
        updateBox.addView(text("Install menimpa dengan konfirmasi sistem. "
                + "Data dan profil tetap, tidak dihapus.",
                12, Color.rgb(170, 200, 185), false));
        tabAgent.addView(updateBox);


        // ---- Terminal serba guna (shell Shizuku uid 2000) ----
        TextView terminalTitle = text("Terminal", 20, Color.WHITE, false);
        terminalTitle.setPadding(0, dp(4), 0, dp(8));
        tabTerminal.addView(terminalTitle);
        // Pilihan shell: Shizuku (sistem) / Termux (bash + pkg, unduh saat diminta)
        LinearLayout shellRow = new LinearLayout(activity);
        shellRow.setOrientation(LinearLayout.HORIZONTAL);
        shellShizukuButton = button("Shizuku", v -> {
            terminalShell = "shizuku";
            if (terminalPrompt != null) terminalPrompt.setText("$ ");
            refreshTermuxUi();
        });
        shellTermuxButton = button("Termux", v -> {
            terminalShell = "termux";
            if (terminalPrompt != null) terminalPrompt.setText("~ $ ");
            refreshTermuxUi();
        });
        shellRow.addView(shellShizukuButton, new LinearLayout.LayoutParams(0, dp(48), 1));
        shellRow.addView(shellTermuxButton, new LinearLayout.LayoutParams(0, dp(48), 1));
        tabTerminal.addView(shellRow);
        termuxStatusView = text("", 12, Color.rgb(150, 230, 175), false);
        termuxStatusView.setLineSpacing(dp(2), 1f);
        termuxStatusView.setPadding(0, dp(6), 0, dp(6));
        tabTerminal.addView(termuxStatusView);
        LinearLayout termuxRow = new LinearLayout(activity);
        termuxRow.setOrientation(LinearLayout.HORIZONTAL);
        termuxActivateButton = button("Aktifkan Termux (±35 MB)", v -> {
            BridgeTermux.installAsync(activity, bridge.audit());
            appendTerminal("[Termux] mengunduh bootstrap resmi…");
            refreshTermuxUi();
        });
        termuxDeleteButton = button("Hapus Termux", v ->
                new AlertDialog.Builder(activity)
                        .setTitle("Hapus Termux?")
                        .setMessage("Bootstrap, paket terinstall, dan home Termux "
                                + "dihapus, ruang kembali. Shell Shizuku tetap jalan.")
                        .setNegativeButton("Batal", null)
                        .setPositiveButton("Ya, hapus", (d, w) -> new Thread(() -> {
                            JSONObject r = BridgeTermux.delete(activity, bridge.audit());
                            handler.post(() -> {
                                appendTerminal("[Termux] dihapus, ruang kembali "
                                        + (r.optLong("freedBytes") / 1048576) + " MB");
                                if ("termux".equals(terminalShell)) {
                                    terminalShell = "shizuku";
                                }
                                refreshTermuxUi();
                            });
                        }).start())
                        .show());
        termuxRow.addView(termuxActivateButton,
                new LinearLayout.LayoutParams(0, dp(48), 1));
        termuxRow.addView(termuxDeleteButton,
                new LinearLayout.LayoutParams(0, dp(48), 1));
        tabTerminal.addView(termuxRow);

        // ---- MCP + SSH: colokan standar AI + pintu terminal jarak jauh ----
        TextView mcpSshTitle = text("MCP & SSH", 17, Color.WHITE, true);
        mcpSshTitle.setPadding(0, dp(16), 0, dp(2));
        tabTerminal.addView(mcpSshTitle);
        TextView mcpSshNote = text(
                "MCP: colokan standar buat AI lain. "
                        + "SSH: terminal jarak jauh, Tailscale saja, kunci saja.",
                12, Color.rgb(170, 170, 170), false);
        mcpSshNote.setLineSpacing(dp(2), 1f);
        mcpSshNote.setPadding(0, 0, 0, dp(8));
        tabTerminal.addView(mcpSshNote);
        LinearLayout mcpSshCard = card(Color.rgb(31, 31, 31), Color.rgb(64, 64, 64));
        mcpSshStatusView = text("MCP & SSH: memeriksa…", 13,
                Color.rgb(225, 225, 225), false);
        mcpSshStatusView.setLineSpacing(dp(2), 1f);
        mcpSshCard.addView(mcpSshStatusView);
        LinearLayout mcpRow = new LinearLayout(activity);
        mcpRow.setOrientation(LinearLayout.HORIZONTAL);
        mcpRow.setPadding(0, dp(10), 0, 0);
        mcpRow.addView(button("Salin Konfig MCP", v -> copyText(
                "Konfig MCP Muse Manager", mcpConfig(),
                "Konfig MCP tersalin (tanpa token)")),
                new LinearLayout.LayoutParams(0, dp(52), 1));
        mcpRow.addView(button("Salin Instruksi SSH", v -> copyText(
                "Instruksi SSH Muse Manager",
                BridgeSsh.instructions(bridge),
                "Instruksi SSH tersalin")),
                new LinearLayout.LayoutParams(0, dp(52), 1));
        mcpSshCard.addView(mcpRow);
        LinearLayout chatgptRow = new LinearLayout(activity);
        chatgptRow.setOrientation(LinearLayout.HORIZONTAL);
        chatgptRow.setPadding(0, dp(8), 0, 0);
        chatgptRow.addView(button("Salin Instruksi ChatGPT", v -> copyText(
                "Instruksi ChatGPT Muse Manager", chatgptInstructions(),
                "Instruksi ChatGPT tersalin")),
                new LinearLayout.LayoutParams(0, dp(52), 1));
        mcpSshCard.addView(chatgptRow);
        chatgptTunnelStatusView = text(BridgeChatGptTunnel.statusLine(), 13,
                Color.rgb(225, 225, 225), false);
        chatgptTunnelStatusView.setLineSpacing(dp(2), 1f);
        chatgptTunnelStatusView.setPadding(0, dp(10), 0, 0);
        chatgptTunnelStatusView.setTextIsSelectable(true);
        mcpSshCard.addView(chatgptTunnelStatusView);
        LinearLayout tunnelRow = new LinearLayout(activity);
        tunnelRow.setOrientation(LinearLayout.HORIZONTAL);
        tunnelRow.setPadding(0, dp(8), 0, 0);
        chatgptTunnelButton = button("Mulai Tunnel ChatGPT", v -> {
            if (BridgeChatGptTunnel.statusJson().optBoolean("wantRunning")) {
                BridgeChatGptTunnel.stop(activity, bridge.audit());
                Toast.makeText(activity, "Tunnel ChatGPT dimatikan",
                        Toast.LENGTH_SHORT).show();
            } else {
                JSONObject r = BridgeChatGptTunnel.startAsync(
                        activity, bridge.audit());
                Toast.makeText(activity, r.optBoolean("ok")
                        ? "Tunnel ChatGPT disiapkan, URL tampil di sini"
                        : r.optString("error", "gagal"),
                        Toast.LENGTH_LONG).show();
            }
            refresh();
        });
        tunnelRow.addView(chatgptTunnelButton,
                new LinearLayout.LayoutParams(0, dp(52), 1));
        tunnelRow.addView(button("Salin URL MCP", v -> {
            String mcpUrl = BridgeChatGptTunnel.mcpUrl();
            String login = BridgeChatGptTunnel.loginUrl();
            if (!mcpUrl.isEmpty()) {
                copyText("URL MCP ChatGPT Muse Manager", mcpUrl,
                        "URL MCP tersalin");
            } else if (!login.isEmpty()) {
                copyText("Login Tailscale Muse Manager", login,
                        "Link login Tailscale tersalin, buka di browser");
            } else {
                Toast.makeText(activity,
                        "URL belum ada, tap Mulai Tunnel ChatGPT dulu",
                        Toast.LENGTH_LONG).show();
            }
        }), new LinearLayout.LayoutParams(0, dp(52), 1));
        mcpSshCard.addView(tunnelRow);
        TextView chatgptNote = text(
                "ChatGPT: OAuth + tools terbatas (tanpa stop/SSH). "
                + "URL stabil gratis Tailscale Funnel, setup sekali "
                + "di instruksi tersalin.",
                12, Color.rgb(170, 170, 170), false);
        chatgptNote.setLineSpacing(dp(2), 1f);
        chatgptNote.setPadding(0, dp(8), 0, 0);
        mcpSshCard.addView(chatgptNote);
        sshKeyInput = new EditText(activity);
        sshKeyInput.setHint("tempel kunci publik ssh-ed25519 … (.pub)");
        sshKeyInput.setTextColor(Color.WHITE);
        sshKeyInput.setHintTextColor(Color.rgb(150, 150, 150));
        sshKeyInput.setTypeface(Typeface.MONOSPACE);
        sshKeyInput.setTextSize(11);
        sshKeyInput.setSingleLine(false);
        sshKeyInput.setMinLines(1);
        sshKeyInput.setMaxLines(3);
        GradientDrawable sshInputBg = new GradientDrawable();
        sshInputBg.setColor(Color.rgb(18, 18, 18));
        sshInputBg.setCornerRadius(dp(12));
        sshInputBg.setStroke(dp(1), Color.rgb(80, 80, 80));
        sshKeyInput.setBackground(sshInputBg);
        sshKeyInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams sshInputLp =
                new LinearLayout.LayoutParams(-1, -2);
        sshInputLp.setMargins(0, dp(10), 0, dp(8));
        mcpSshCard.addView(sshKeyInput, sshInputLp);
        LinearLayout sshRow = new LinearLayout(activity);
        sshRow.setOrientation(LinearLayout.HORIZONTAL);
        sshRow.addView(button("Tambah Kunci", v -> {
            JSONObject r = BridgeSsh.addAuthorizedKey(activity,
                    bridge.audit(), sshKeyInput.getText().toString());
            Toast.makeText(activity, r.optBoolean("ok")
                    ? "Kunci terdaftar, total "
                            + r.optInt("authorizedKeys")
                    : r.optString("error", "gagal"),
                    Toast.LENGTH_LONG).show();
            if (r.optBoolean("ok")) sshKeyInput.setText("");
            refresh();
        }), new LinearLayout.LayoutParams(0, dp(52), 1));
        sshRow.addView(button("Aktifkan SSH", v -> {
            JSONObject r = BridgeSsh.startAsync(bridge, bridge.audit());
            Toast.makeText(activity, r.optBoolean("ok")
                    ? "SSH disiapkan di latar…"
                    : r.optString("error", "gagal"),
                    Toast.LENGTH_LONG).show();
            refresh();
        }), new LinearLayout.LayoutParams(0, dp(52), 1));
        sshRow.addView(button("Stop SSH", v -> {
            BridgeSsh.stop(activity, bridge.audit(), true);
            Toast.makeText(activity, "SSH dimatikan",
                    Toast.LENGTH_SHORT).show();
            refresh();
        }), new LinearLayout.LayoutParams(0, dp(52), 1));
        mcpSshCard.addView(sshRow);
        tabTerminal.addView(mcpSshCard);

        // Halaman terminal asli ala Termux: hitam penuh, monospace
        // hijau/putih, prompt ketik langsung, tombol khusus.
        LinearLayout terminalCard = new LinearLayout(activity);
        terminalCard.setOrientation(LinearLayout.VERTICAL);
        terminalCard.setBackgroundColor(Color.BLACK);
        GradientDrawable termBg = new GradientDrawable();
        termBg.setColor(Color.BLACK);
        termBg.setCornerRadius(dp(16));
        termBg.setStroke(dp(1), Color.rgb(45, 45, 55));
        terminalCard.setBackground(termBg);
        terminalCard.setPadding(dp(12), dp(12), dp(12), dp(12));
        terminalOutput = text("Muse Manager Terminal\nKetik perintah lalu Enter. ↑↓ riwayat, Ctrl+C berhenti, Ctrl+L bersih.",
                13, Color.rgb(120, 255, 150), false);
        terminalOutput.setTypeface(Typeface.MONOSPACE);
        terminalOutput.setTextIsSelectable(true);
        terminalOutput.setLineSpacing(dp(2), 1f);
        terminalScroll = new ScrollView(activity);
        terminalScroll.setVerticalScrollBarEnabled(false);
        terminalScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        terminalScroll.addView(terminalOutput);
        terminalCard.addView(terminalScroll,
                new LinearLayout.LayoutParams(-1, dp(400)));
        LinearLayout promptRow = new LinearLayout(activity);
        promptRow.setOrientation(LinearLayout.HORIZONTAL);
        promptRow.setGravity(Gravity.CENTER_VERTICAL);
        terminalPrompt = text("$ ", 14, Color.rgb(120, 255, 150), true);
        terminalPrompt.setTypeface(Typeface.MONOSPACE);
        promptRow.addView(terminalPrompt);
        terminalInput = new EditText(activity);
        terminalInput.setHint("ketik perintah…");
        terminalInput.setTextColor(Color.WHITE);
        terminalInput.setHintTextColor(Color.rgb(110, 110, 120));
        terminalInput.setTypeface(Typeface.MONOSPACE);
        terminalInput.setTextSize(14);
        terminalInput.setSingleLine(true);
        terminalInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        terminalInput.setBackgroundColor(Color.TRANSPARENT);
        terminalInput.setPadding(dp(2), dp(10), dp(2), dp(10));
        terminalInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN)) {
                runTerminalFromPanel(false);
                return true;
            }
            return false;
        });
        terminalInput.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                terminalHistoryStep(1); return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                terminalHistoryStep(-1); return true;
            }
            if (keyCode == KeyEvent.KEYCODE_TAB) {
                terminalInsert("\t"); return true;
            }
            return false;
        });
        promptRow.addView(terminalInput, new LinearLayout.LayoutParams(0, -2, 1));
        terminalCard.addView(promptRow);
        LinearLayout keysRow = new LinearLayout(activity);
        keysRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] keyLabels = {"ESC", "TAB", "CTRL", "↑", "↓", "←", "→", "⏎"};
        for (String label : keyLabels) {
            Button key = button(label, v -> terminalSpecialKey(label));
            key.setTextSize(12);
            key.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            GradientDrawable keyBg = new GradientDrawable();
            keyBg.setColor(Color.rgb(27, 27, 33));
            keyBg.setCornerRadius(dp(10));
            key.setBackground(keyBg);
            keysRow.addView(key, new LinearLayout.LayoutParams(0, dp(44), 1));
        }
        terminalCard.addView(keysRow);
        LinearLayout terminalRow2 = new LinearLayout(activity);
        terminalRow2.setOrientation(LinearLayout.HORIZONTAL);
        terminalRow2.setPadding(0, dp(6), 0, 0);
        terminalRow2.addView(button("Salin Output", v -> copyText("Output terminal Muse",
                terminalOutput.getText().toString(), "Output tersalin")),
                new LinearLayout.LayoutParams(0, dp(44), 1));
        terminalRow2.addView(button("Bersihkan", v -> terminalClear()),
                new LinearLayout.LayoutParams(0, dp(44), 1));
        terminalCard.addView(terminalRow2);
        terminalHistoryBox = new LinearLayout(activity);
        terminalHistoryBox.setOrientation(LinearLayout.VERTICAL);
        terminalHistoryBox.setPadding(0, dp(8), 0, 0);
        terminalCard.addView(terminalHistoryBox);
        // Terminal di atas, MCP/SSH + Termux di bawahnya.
        tabTerminal.addView(terminalCard, 2);

        Button advancedToggle = button("Lanjutan ▾", v -> {
            boolean show = advancedBox.getVisibility() != View.VISIBLE;
            advancedBox.setVisibility(show ? View.VISIBLE : View.GONE);
            refresh();
        });
        LinearLayout.LayoutParams advToggleLp = new LinearLayout.LayoutParams(-1, dp(48));
        advToggleLp.setMargins(0, dp(12), 0, 0);
        tabLog.addView(advancedToggle, advToggleLp);

        advancedBox = new LinearLayout(activity);
        advancedBox.setOrientation(LinearLayout.VERTICAL);
        advancedBox.setVisibility(View.GONE);
        advancedView = text("", 12, Color.rgb(240, 196, 96), false);
        advancedView.setPadding(0, dp(8), 0, dp(8));
        advancedBox.addView(advancedView);


        TextView logTitle = text("Log aktivitas", 13, Color.WHITE, true);
        logTitle.setPadding(0, dp(12), 0, dp(4));
        advancedBox.addView(logTitle);
        logView = text("", 11, Color.rgb(205, 205, 205), false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        advancedBox.addView(logView);
        Button copyLog = button("Salin Log", v -> copyText("Log aktivitas Muse",
                logView.getText().toString(), "Log tersalin"));
        LinearLayout.LayoutParams copyLogLp = new LinearLayout.LayoutParams(-1, dp(48));
        copyLogLp.setMargins(0, dp(8), 0, dp(4));
        advancedBox.addView(copyLog, copyLogLp);
        tabLog.addView(advancedBox);

        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.setSmoothScrollingEnabled(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setBackgroundColor(Color.BLACK);
        scroll.addView(root);
        LinearLayout outer = new LinearLayout(activity);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(Color.BLACK);
        outer.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        outer.addView(tabBar, new LinearLayout.LayoutParams(-1, -2));
        attached = true;
        bridge.shizuku().initListeners();
        refresh();
        scheduleRefresh();
        return outer;
    }

    /** Baris empat layar: nomor, pemilik, aplikasi, aktif/kosong,
     *  tombol Lihat melayang + STOP per layar. Dibangun ulang hanya
     *  bila tanda tangannya berubah supaya scroll tetap ringan. */
    private void renderDisplays(org.json.JSONArray displays) {
        if (displaysList == null || displays == null) return;
        StringBuilder sig = new StringBuilder();
        for (int i = 0; i < displays.length(); i++) {
            JSONObject d = displays.optJSONObject(i);
            if (d == null) continue;
            sig.append(d.optInt("slot")).append(':')
                    .append(d.optString("agent")).append(':')
                    .append(d.optString("stateLabel")).append(':')
                    .append(d.optString("app")).append(':')
                    .append(d.optInt("displayId")).append(':')
                    .append(d.optBoolean("previewFloating")).append(';');
        }
        String signature = sig.toString();
        if (signature.equals(displaysSignature)) return;
        displaysSignature = signature;
        displaysList.removeAllViews();
        for (int i = 0; i < displays.length(); i++) {
            JSONObject d = displays.optJSONObject(i);
            if (d == null) continue;
            final int slot = d.optInt("slot", i + 1);
            String agent = d.optString("agent", "");
            String state = d.optString("stateLabel", "kosong");
            String app = d.optString("app", "");
            boolean active = d.optBoolean("active");
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, dp(8), 0, dp(8));
            if (i > 0) {
                View divider = new View(activity);
                divider.setBackgroundColor(Color.rgb(64, 64, 64));
                row.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
            }
            LinearLayout head = new LinearLayout(activity);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            ImageView icon = new ImageView(activity);
            icon.setImageDrawable(MuseIcons.icon(MuseIcons.RUANG,
                    active ? Color.rgb(150, 230, 175)
                            : Color.rgb(150, 150, 150), dp(24)));
            LinearLayout.LayoutParams iconLp =
                    new LinearLayout.LayoutParams(dp(30), dp(30));
            iconLp.setMargins(0, 0, dp(10), 0);
            head.addView(icon, iconLp);
            String title = "Layar " + slot
                    + (agent.isEmpty() ? "" : " · " + agent);
            String detail = "kosong".equals(state) ? "Kosong"
                    : ("aktif".equals(state) ? "Aktif" : "Dipesan")
                            + (app.isEmpty() ? "" : " · " + app)
                            + (active ? " · ID " + d.optInt("displayId") : "");
            LinearLayout texts = new LinearLayout(activity);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(text(title, 15, Color.WHITE, true));
            texts.addView(text(detail, 12, Color.rgb(190, 190, 190), false));
            head.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));
            row.addView(head);
            LinearLayout actions = new LinearLayout(activity);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setPadding(0, dp(8), 0, 0);
            Button lihat = button(d.optBoolean("previewFloating")
                    ? "Tutup melayang" : "Lihat melayang", v -> {
                if (!bridge.isRunning()) {
                    Toast.makeText(activity, "Tap Mulai Kerja dulu",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if (BridgeFloatingPreview.isShowing(slot)) {
                    BridgeFloatingPreview.hideSlot(slot);
                    displaysSignature = "";
                    refresh();
                    return;
                }
                SecondaryDisplayManager manager =
                        bridge.displays().managerForSlotPanel(slot);
                if (manager == null || !manager.isActive()) {
                    Toast.makeText(activity, "Layar " + slot
                            + " kosong; dibuat saat agent kerja",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                // Panel disembunyikan dulu: kotak melayang tidak
                // menutupi panel, panel tidak tampil di dalamnya.
                // Kotak layar lain yang sudah terbuka tetap terbuka.
                detach();
                if (onHide != null) onHide.run();
                BridgeFloatingPreview.showSlot(activity, slot);
            });
            lihat.setCompoundDrawables(MuseIcons.icon(MuseIcons.RUANG,
                    Color.rgb(242, 242, 242), dp(18)), null, null, null);
            lihat.setCompoundDrawablePadding(dp(6));
            actions.addView(lihat, new LinearLayout.LayoutParams(0, dp(48), 1));
            Button stop = button("STOP layar", v -> {
                bridge.stopDisplaySlot(slot);
                Toast.makeText(activity, "Layar " + slot
                        + " berhenti; layar lain tetap jalan",
                        Toast.LENGTH_SHORT).show();
                displaysSignature = "";
                handler.postDelayed(this::refresh, 600);
            });
            GradientDrawable stopBg = new GradientDrawable();
            stopBg.setColor(Color.rgb(176, 42, 36));
            stopBg.setCornerRadius(dp(12));
            stop.setBackground(stopBg);
            stop.setTextColor(Color.WHITE);
            stop.setEnabled(active || !agent.isEmpty());
            actions.addView(stop, new LinearLayout.LayoutParams(0, dp(48), 1));
            row.addView(actions);
            displaysList.addView(row);
        }
    }

    private void renderAgents(org.json.JSONArray agents) {
        if (agentsList == null) return;
        StringBuilder sig = new StringBuilder();
        if (agents != null) {
            for (int i = 0; i < agents.length(); i++) {
                org.json.JSONObject a = agents.optJSONObject(i);
                if (a == null) continue;
                sig.append(a.optInt("id")).append(':')
                        .append(a.optString("name")).append(':')
                        .append(a.optLong("lastSeen") / 60000).append(';');
            }
        }
        String signature = sig.toString();
        if (signature.equals(agentsSignature)) return;
        agentsSignature = signature;
        agentsList.removeAllViews();
        if (agents == null || agents.length() == 0) {
            agentsList.addView(text("Belum ada agent terhubung. Tap Mulai Kerja, "
                    + "lalu kirim kode pairing ke Muse.",
                    13, Color.rgb(205, 205, 205), false));
            return;
        }
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat(
                "dd MMM HH:mm", java.util.Locale.US);
        for (int i = 0; i < agents.length(); i++) {
            org.json.JSONObject agent = agents.optJSONObject(i);
            if (agent == null) continue;
            final int id = agent.optInt("id");
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(4), 0, dp(4));
            ImageView agentIcon = new ImageView(activity);
            agentIcon.setImageDrawable(MuseIcons.icon(MuseIcons.AGENT,
                    Color.rgb(150, 230, 175), dp(26)));
            LinearLayout.LayoutParams agentIconLp =
                    new LinearLayout.LayoutParams(dp(32), dp(32));
            agentIconLp.setMargins(0, 0, dp(10), 0);
            row.addView(agentIcon, agentIconLp);
            long lastSeen = agent.optLong("lastSeen");
            TextView label = text(agent.optString("name", "Agent " + id)
                    + (lastSeen > 0 ? "\n  terakhir aktif "
                            + fmt.format(new java.util.Date(lastSeen)) : ""),
                    13, Color.rgb(225, 225, 225), false);
            label.setLineSpacing(dp(2), 1f);
            row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
            row.addView(button("Cabut", v -> new AlertDialog.Builder(activity)
                    .setTitle("Cabut " + agent.optString("name", "Agent " + id) + "?")
                    .setMessage("Token agent ini langsung tidak berlaku. "
                            + "Agent lain tetap terhubung.")
                    .setNegativeButton("Batal", null)
                    .setPositiveButton("Cabut", (d, w) -> {
                        bridge.revokeAgent(id);
                        agentsSignature = "";
                        refresh();
                    }).show()),
                    new LinearLayout.LayoutParams(dp(96), dp(48)));
            agentsList.addView(row);
        }
    }

    /**
     * Teks siap tempel ke Muse lain. Berisi host/port/cara pair dan
     * perintah, TANPA token rahasia. Kode pairing sekali pakai ikut bila
     * sedang aktif, karena memang itu yang harus dipakai agent baru.
     */
    private String agentInstructions() {
        java.util.List<String> hosts = bridge.hostAddresses();
        String host = hosts.isEmpty() ? "<IP-Tailscale-HP>" : hosts.get(0);
        StringBuilder sb = new StringBuilder();
        sb.append("Kamu terhubung ke Ruang Kerja Muse Manager di HP saya ")
          .append("(layar kedua terisolasi, layar utama tidak boleh diganggu).\n\n");
        sb.append("Host: ").append(host).append("\n");
        sb.append("Port: ").append(AndroidControlBridge.PORT)
          .append(" (HTTPS, sertifikat self-signed)\n");
        if (!bridge.fingerprint().isEmpty()) {
            sb.append("Fingerprint SHA-256 sertifikat: ")
              .append(bridge.fingerprint()).append("\n");
        }
        String code = bridge.pairingCode();
        if (bridge.isRunning() && code != null && !code.isEmpty()
                && bridge.pairingRemainingMs() > 0) {
            sb.append("Kode pairing sekali pakai (sisa ")
              .append(Math.max(1, bridge.pairingRemainingMs() / 60000))
              .append(" menit): ").append(code).append("\n");
        } else {
            sb.append("Kode pairing: minta saya tap Kode Agent Baru di panel ")
              .append("Ruang Kerja, lalu saya kirim kodenya.\n");
        }
        sb.append("\nCara pairing:\n");
        sb.append("POST https://").append(host).append(':')
          .append(AndroidControlBridge.PORT).append("/v1/pair\n");
        sb.append("Body JSON: {\"pairingCode\":\"<kode di atas>\"}\n");
        sb.append("Respons berisi token + nama agent-mu. Simpan token itu ")
          .append("privat, jangan tampilkan di chat/log, pakai sebagai header ")
          .append("Authorization: Bearer <token> di semua request berikutnya.\n\n");
        sb.append("Perintah (semua wajib Bearer token):\n");
        sb.append("- GET /v1/status — status bridge, layar kedua, daftar agent\n");
        sb.append("- GET /v1/apps — daftar aplikasi launcher (nama + package)\n");
        sb.append("- POST /v1/lock — layar kamu sendiri langsung dibuat, TANPA antre selama agent bersamaan <=4 (maks 4 agent; ")
          .append("agent kelima antre FIFO, ulangi berkala sampai locked=true). Pilihan slot eksplisit: POST /v1/lock {slot:3} atau {slot:4} dihormati; slot terisi agent lain = antre/conflict, tidak direbut dan tidak diam-diam dapat layar lain. ")
          .append("Balasan berisi slot + displayId layar kamu. ")
          .append("POST /v1/unlock / display/stop melepas layar kamu saja. ")
          .append("Diam 10 menit layar lepas otomatis.\n");
        sb.append("- POST /v1/launch {\"package\":\"com.contoh.app\"} ")
          .append("— buka aplikasi di layar kamu saja\n");
        sb.append("- GET /v1/screen.jpg — tangkapan layar kamu buat dilihat\n");
        sb.append("- GET /v1/ui — teks/tombol layar kamu + posisi ")
          .append("(aksesibilitas bila aktif)\n");
        sb.append("- POST /v1/tap-text {\"text\":\"Musik\"} — tap tombol ")
          .append("berdasarkan teks persis di layar kamu (aksesibilitas); ")
          .append("lebih akurat daripada koordinat\n");
        sb.append("- GET /v1/accessibility — status izin aksesibilitas\n");
        sb.append("- POST /v1/input {\"type\":\"tap\",\"displayId\":<dari status>,")
          .append("\"x\":360,\"y\":640} — tap/swipe/key/ketik layar kedua\n");
        sb.append("- GET /v1/ram — RAM + proses teratas\n");
        sb.append("- POST /v1/terminal {\"command\":\"id\"} ")
          .append("— shell Shizuku uid 2000; perintah destruktif ditolak ")
          .append("tanpa konfirmasi saya\n");
        sb.append("- TERMUX TERINTEGRASI (jangan install Termux terpisah!): ")
          .append("POST /v1/terminal {\"shell\":\"termux\",\"command\":")
          .append("\"bash -c 'pwd; ls ~/storage/shared/Download'\"} — bash ")
          .append("PRoot Muse Manager, home /data/data/com.termux/files/home, ")
          .append("~/storage/shared = /sdcard, pkg/apt tersedia. Cek dulu ")
          .append("GET /v1/termux/status; belum aktif -> POST ")
          .append("/v1/termux/install (bootstrap resmi di dalam Muse ")
          .append("Manager), BUKAN install aplikasi Termux sendiri. ")
          .append("Jangan ubah appop/izin storage Muse Manager, itu ")
          .append("mematikan proses bridge.\n");
        sb.append("- POST /v1/stop — hentikan bridge + semua layar (darurat)\n");
        sb.append("- MCP: POST /mcp JSON-RPC (initialize/tools/list/")
          .append("tools/call), header Bearer token yang sama. ")
          .append("Tools sama seperti perintah di atas.\n");
        sb.append("- SSH Termux terintegrasi Muse Manager (bukan Termux ")
          .append("terpisah): GET /v1/ssh/status, POST /v1/ssh/start, ")
          .append("POST /v1/ssh/authorized-key {\"publicKey\":\"ssh-ed25519 …\"} ")
          .append("— port 8022 Tailscale saja, kunci saja.\n\n");
        sb.append("Aturan: hanya layar kamu, jangan pernah input ke layar ")
          .append("utama, jangan tap koordinat buta (lihat screen.jpg dulu), ")
          .append("dan berhenti bila saya bilang STOP.");
        return sb.toString();
    }

    /**
     * Konfig MCP siap tempel ke AI/klien MCP lain. TANPA token rahasia:
     * agent pairing dulu pakai kode sekali pakai, token hasil pairing
     * dia isi sendiri sebagai Bearer.
     */
    private String mcpConfig() {
        java.util.List<String> hosts = bridge.hostAddresses();
        String host = hosts.isEmpty() ? "<IP-Tailscale-HP>" : hosts.get(0);
        StringBuilder sb = new StringBuilder();
        sb.append("MCP Ruang Kerja Muse Manager\n\n");
        sb.append("Endpoint MCP (streamable HTTP, JSON-RPC):\n");
        sb.append("https://").append(host).append(':')
          .append(AndroidControlBridge.PORT).append("/mcp\n");
        if (!bridge.fingerprint().isEmpty()) {
            sb.append("Fingerprint SHA-256 sertifikat: ")
              .append(bridge.fingerprint()).append('\n');
        }
        String code = bridge.pairingCode();
        if (bridge.isRunning() && code != null && !code.isEmpty()
                && bridge.pairingRemainingMs() > 0) {
            sb.append("Kode pairing sekali pakai (sisa ")
              .append(Math.max(1, bridge.pairingRemainingMs() / 60000))
              .append(" menit): ").append(code).append('\n');
        } else {
            sb.append("Kode pairing: minta saya tap Kode Agent Baru.\n");
        }
        sb.append("\n1. Pairing dulu: POST https://").append(host).append(':')
          .append(AndroidControlBridge.PORT)
          .append("/v1/pair {\"pairingCode\":\"<kode>\"} ")
          .append("-> dapat token + nama agent.\n");
        sb.append("2. Pakai MCP dengan header ")
          .append("Authorization: Bearer <token hasil pairing> ")
          .append("(token jangan ditampilkan di chat/log).\n");
        sb.append("3. initialize -> tools/list -> tools/call. Tools: ")
          .append("status, apps, ram, lock, unlock, launch, look, ")
          .append("look_full, tree, ui, windows, accessibility, ")
          .append("tap_text, input, node, set_text, scroll, wait_for, ")
          .append("nav, ocr, terminal, termux_status, termux_install, ")
          .append("ssh_status, ssh_start, ssh_stop, display_start, ")
          .append("display_stop, stop.\n\n");
        sb.append("Aturan: hanya layar kamu, lock opsional, perintah layar langsung membuat layarmu sendiri; ")
          .append("launch/input/tap_text, lihat look/tree dulu, "
          + "perintah terminal destruktif butuh konfirmasi saya.");
        return sb.toString();
    }


    /**
     * Instruksi jalur ChatGPT. ChatGPT cloud tidak bisa menjangkau IP
     * Tailscale privat / sertifikat self-signed dan tidak bisa kirim
     * API key: wajib HTTPS publik (tunnel gratis) + OAuth. Kode pairing
     * TIDAK ikut tersalin; pengguna memasukkannya sendiri di halaman
     * persetujuan OAuth.
     */
    private String chatgptInstructions() {
        StringBuilder sb = new StringBuilder();
        sb.append("Hubungkan ChatGPT ke Muse Manager (HP saya)\n\n");
        sb.append("ChatGPT tidak bisa masuk jaringan Tailscale privat ")
          .append("dan tidak bisa kirim API key, jadi jalurnya: ")
          .append("tunnel HTTPS gratis -> HP ini -> OAuth kode pairing ")
          .append("-> tools terbatas (layar kedua + Termux, tanpa ")
          .append("stop bridge/SSH/install).\n\n");
        sb.append("LANGKAH 1 \u2014 Nyalakan tunnel URL STABIL gratis:\n");
        sb.append("Jalur utama Tailscale Funnel: URL ")
          .append("https://muse-manager.<tailnet>.ts.net/mcp-chatgpt ")
          .append("tetap sama sesudah restart/update, plugin ChatGPT ")
          .append("cukup diganti SEKALI terakhir ke URL itu.\n");
        sb.append("Setup sekali saja di akun Tailscale-mu:\n");
        sb.append("a) login.tailscale.com/admin/dns -> Enable HTTPS.\n");
        sb.append("b) login.tailscale.com/admin/acls -> Access Controls, ")
          .append("tambah blok ini lalu Save:\n");
        sb.append("   \"nodeAttrs\": [{\"target\": ")
          .append("[\"autogroup:member\"], \"attr\": ")
          .append("[\"funnel\"]} ]\n");
        sb.append("c) Di Muse Manager tab Terminal tap Mulai Tunnel ")
          .append("ChatGPT. Bila tampil link login Tailscale, buka ")
          .append("link itu sekali dan setujui node muse-manager. ")
          .append("Tunggu status hidup terverifikasi (URL stabil), ")
          .append("lalu Salin URL MCP. Tunnel hidup lagi sendiri ")
          .append("sesudah update/restart selama tidak di-Stop.\n");
        sb.append("Selama login/setup Funnel belum selesai tunnel ")
          .append("TETAP menunggu di Funnel (tidak pindah URL ")
          .append("cadangan). Cadangan cloudflared/localhost.run ")
          .append("hanya bila Funnel gagal bukan karena setup, ")
          .append("URL-nya bisa berubah jangan jadikan plugin ")
          .append("permanen.\n");
        sb.append("Cadangan manual (pilih satu):\n");
        sb.append("A) localhost.run di Termux terintegrasi ")
          .append("Muse Manager:\n");
        sb.append("   pkg install openssh\n");
        sb.append("   ssh -R 80:127.0.0.1:")
          .append(AndroidControlBridge.CHATGPT_TUNNEL_PORT)
          .append(" nokey@localhost.run\n");
        sb.append("   Catat URL https://....app.lhr.life yang tampil. ")
          .append("Cara manual ini mati ikut sesi terminal; tombol ")
          .append("Mulai Tunnel ChatGPT menjalankannya dari aplikasi ")
          .append("dan memverifikasi discovery sebelum status hidup.\n");
        sb.append("B) Secure MCP Tunnel OpenAI (privat, tanpa URL publik): ")
          .append("buat tunnel di platform.openai.com, jalankan ")
          .append("tunnel-client di Termux terintegrasi mengarah ke ")
          .append("http://127.0.0.1:")
          .append(AndroidControlBridge.CHATGPT_TUNNEL_PORT)
          .append("/mcp-chatgpt, pakai tunnel_id + runtime API key ")
          .append("milikmu sendiri.\n");
        sb.append("Port ").append(AndroidControlBridge.CHATGPT_TUNNEL_PORT)
          .append(" hanya 127.0.0.1 di HP ini, tidak terbuka ke ")
          .append("Wi-Fi/Tailscale. Semua tool wajib token OAuth.\n\n");
        sb.append("LANGKAH 2 — Tambahkan di ChatGPT (web, bukan aplikasi ")
          .append("HP; custom MCP tergantung paket akun ChatGPT-mu):\n");
        sb.append("chatgpt.com/plugins -> + -> Add custom MCP server\n");
        sb.append("Nama: Muse Manager HP\n");
        String liveMcp = BridgeChatGptTunnel.mcpUrl();
        sb.append("URL: ").append(liveMcp.isEmpty()
                ? "<URL-tunnel-https>/mcp-chatgpt" : liveMcp).append("\n");
        sb.append("Authentication: OAuth\n");
        sb.append("PENTING: tunggu panel Muse Manager status ")
          .append("'hidup terverifikasi (URL stabil)' dulu. URL yang ")
          .append("belum hidup membuat ChatGPT gagal discovery dan ")
          .append("minta ID klien manual.\n");
        sb.append("Advanced OAuth settings: Registration method = ")
          .append("Dynamic Client Registration (DCR). OAuth client ")
          .append("ID dan secret KOSONGKAN, jangan pilih manual. ")
          .append("Registration URL terisi otomatis ")
          .append("<URL-stabil>/oauth/register. Token endpoint auth ")
          .append("method: none.\n\n");
        sb.append("LANGKAH 3 — Persetujuan:\n");
        sb.append("Di Muse Manager tap Kode Agent Baru, lalu masukkan ")
          .append("kode pairing sekali pakai itu di halaman ")
          .append("'Hubungkan ChatGPT' yang dibuka ChatGPT (5 menit). ")
          .append("Jangan kirim kode itu ke chat mana pun.\n\n");
        sb.append("Sesudah terhubung ChatGPT jadi agent 'ChatGPT' ")
          .append("sendiri: layar kedua sendiri, bisa cabut kapan saja ")
          .append("di tab Agent. Token refresh otomatis, tidak perlu ")
          .append("pairing ulang kecuali dicabut.\n");
        sb.append("Aturan buat ChatGPT: layar utama jangan diganggu, ")
          .append("lihat look/tree dulu jangan tap buta, teks dirangkai ")
          .append("lalu set_text, terminal hanya Termux terintegrasi ")
          .append("(jangan install Termux terpisah), perintah destruktif ")
          .append("ditolak.");
        return sb.toString();
    }

    /** Salin kode pairing ke clipboard; hanya atas tap pengguna, tidak auto-kirim. */
    private void copyPairingCode() {
        String code = bridge.pairingCode();
        if (code == null || code.isEmpty() || bridge.pairingRemainingMs() <= 0) {
            Toast.makeText(activity, "Kode kedaluwarsa, tap Kode Pairing Baru",
                    Toast.LENGTH_SHORT).show();
            refresh();
            return;
        }
        ClipboardManager clipboard =
                (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Kode pairing Muse", code));
        }
        Toast.makeText(activity, "Kode tersalin, tempel ke chat Muse",
                Toast.LENGTH_SHORT).show();
    }


    /**
     * Pairing ADB sekali ala Shizuku: notifikasi berkotak kode +
     * dialog manual (port+kode) + tombol buka Debugging nirkabel.
     * Sesudah pairing daemon auto-reconnect sendiri, tanpa root
     * dan tanpa aplikasi Shizuku.
     */
    private void showAdbPairing() {
        MuseDaemon daemon = MuseDaemon.get(activity, bridge.audit());
        daemon.startPairing();
        android.widget.EditText portInput = new android.widget.EditText(activity);
        portInput.setHint("Port pairing (kosongkan bila otomatis)");
        portInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        android.widget.EditText codeInput = new android.widget.EditText(activity);
        codeInput.setHint("Kode pairing 6 digit");
        codeInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(portInput);
        box.addView(codeInput);
        new android.app.AlertDialog.Builder(activity)
                .setTitle("Pairing ADB sekali")
                .setMessage("1. Nyalakan Debugging nirkabel (Opsi pengembang).\n"
                        + "2. Tap Pasangkan perangkat dengan kode pairing.\n"
                        + "3. Ketik kode 6 digit di notifikasi Muse Manager, "
                        + "atau isi di sini. Sesudah itu daemon hidup sendiri "
                        + "tiap Mulai Kerja, tanpa root/Shizuku.")
                .setView(box)
                .setPositiveButton("Pairing", (d, w) -> {
                    String code = codeInput.getText().toString().trim();
                    String portText = portInput.getText().toString().trim();
                    int port = portText.isEmpty() ? -1
                            : Integer.parseInt(portText);
                    if (code.length() < 6) {
                        Toast.makeText(activity, "Kode pairing 6 digit belum diisi",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    Toast.makeText(activity, "Pairing ADB berjalan…",
                            Toast.LENGTH_SHORT).show();
                    new Thread(() -> {
                        String error = daemon.pairWithCode(port, code);
                        handler.post(() -> {
                            Toast.makeText(activity, error == null
                                    ? "Pairing ADB berhasil, daemon dihidupkan"
                                    : "Pairing gagal: " + error,
                                    Toast.LENGTH_LONG).show();
                            refresh();
                        });
                    }, "muse-adb-pair-panel").start();
                })
                .setNeutralButton("Buka Debugging nirkabel", (d, w) -> {
                    try {
                        activity.startActivity(new android.content.Intent(
                                "android.settings.WIRELESS_DEBUGGING_SETTINGS"));
                    } catch (Exception e) {
                        try {
                            activity.startActivity(new android.content.Intent(
                                    android.provider.Settings
                                            .ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                        } catch (Exception ignored) {}
                    }
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private void mulaiKerja() {
        if (selectTab != null) selectTab.accept(1);
        if (startPreparing) {
            Toast.makeText(activity, "Sedang menyiapkan, tunggu sebentar",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        startError = "";
        startPreparing = true;
        startStartedAt = System.currentTimeMillis();
        setTextIfChanged(bigStatus, "Menyiapkan…");
        setTextIfChanged(detailStatus, "Menyiapkan bridge + daemon bawaan…");
        bridge.audit().log("panel: tap Mulai Kerja");
        ShizukuHelper shizuku = bridge.shizuku();
        shizuku.initListeners();
        // Daemon bawaan hidup sendiri lewat ADB nirkabel; hanya bila daemon
        // gagal DAN Shizuku jalan tapi belum izin, minta izin Shizuku.
        MuseDaemon.get(activity, bridge.audit()).ensureStarted();
        if (!shizuku.daemonBound()
                && MuseDaemon.get(activity, bridge.audit()).spawnFailed()
                && shizuku.binderAlive() && !shizuku.granted()) {
            // Minta izin Shizuku sekali; sesudah granted baru mulai kerja.
            boolean already = shizuku.ensurePermission(
                    () -> handler.post(this::startWorkAsync));
            if (!already) {
                // Jangan diam: tampilkan persis kenapa berhenti di sini.
                startPreparing = false;
                startError = shizuku.state();
                setTextIfChanged(bigStatus, "Menunggu izin Shizuku");
                setTextIfChanged(detailStatus, startError
                        + ". Sesudah izin diberikan tap Mulai Kerja lagi.");
                Toast.makeText(activity, startError, Toast.LENGTH_LONG).show();
                bridge.audit().log("panel: Mulai Kerja berhenti, " + startError);
                refresh();
                return;
            }
        }
        startWorkAsync();
    }

    /** startWork termasuk TLS retry/keygen: WAJIB background, bukan UI. */
    private void startWorkAsync() {
        startPreparing = true;
        if (startStartedAt == 0) startStartedAt = System.currentTimeMillis();
        setTextIfChanged(bigStatus, "Menyiapkan…");
        setTextIfChanged(detailStatus, "Menyiapkan bridge (TLS) + daemon bawaan…");
        new Thread(() -> {
            String error = "";
            try {
                JSONObject result = bridge.startWork();
                if (!bridge.isRunning()) {
                    error = result == null ? "" : result.optString("error", "");
                    if (error.isEmpty()) error = bridge.lastError();
                    if (error.isEmpty()) error = bridge.tlsError();
                    if (error.isEmpty()) error = "bridge tidak jalan, sebab tidak tercatat";
                }
            } catch (Throwable e) {
                error = e.getClass().getSimpleName() + ": "
                        + String.valueOf(e.getMessage());
            }
            final String finalError = error;
            handler.post(() -> {
                startPreparing = false;
                startStartedAt = 0;
                if (!finalError.isEmpty() && !bridge.isRunning()) {
                    // Gagal TIDAK boleh reset diam ke "Belum mulai".
                    startError = finalError;
                    setTextIfChanged(bigStatus, "Gagal mulai");
                    setTextIfChanged(detailStatus, "Sebab: " + finalError
                            + "\nTap Mulai Kerja lagi. Log lengkap di menu Log.");
                    Toast.makeText(activity, "Gagal mulai: " + finalError,
                            Toast.LENGTH_LONG).show();
                    bridge.audit().log("panel: Mulai Kerja GAGAL: " + finalError);
                } else {
                    startError = "";
                }
                refresh();
            });
        }, "muse-panel-start").start();
    }

    private void scheduleRefresh() {
        handler.postDelayed(() -> {
            if (!attached) return;
            refresh();
            scheduleRefresh();
        }, 3000);
    }

    public void detach() { attached = false; }

    /** setText hanya bila berubah: hindari relayout ScrollView tiap detik. */
    private static void setTextIfChanged(TextView view, String value) {
        if (view == null) return;
        CharSequence current = view.getText();
        if (current == null || !value.contentEquals(current)) {
            view.setText(value);
        }
    }

    private static void setVisIfChanged(View view, int visibility) {
        if (view != null && view.getVisibility() != visibility) {
            view.setVisibility(visibility);
        }
    }

    private void refreshTermuxUi() {
        if (termuxStatusView == null) return;
        try {
            JSONObject t = cachedTermux != null ? cachedTermux : BridgeTermux.statusJson(activity);
            boolean installed = t.optBoolean("installed");
            boolean installing = t.optBoolean("installing");
            StringBuilder sb = new StringBuilder();
            sb.append("Shell aktif: ")
                    .append("termux".equals(terminalShell) ? "Termux" : "Shizuku");
            if (installed) {
                sb.append(" · Termux siap, terpakai ")
                        .append(t.optLong("diskBytes") / 1048576).append(" MB");
            } else if (installing) {
                sb.append(" · Termux: ").append(t.optString("detail", "memasang…"));
                int pct = t.optInt("progressPct", -1);
                if (pct >= 0) sb.append(" (").append(pct).append("%)");
            } else if (!t.optBoolean("arm64", true)) {
                sb.append(" · Termux hanya arm64, perangkat ini bukan arm64");
            } else {
                sb.append(" · Termux belum aktif. Aktifkan mengunduh bootstrap "
                        + "resmi ±35 MB, terinstall ±100 MB, bisa dihapus lagi.");
                String detail = t.optString("detail", "");
                if ("gagal".equals(t.optString("state")) && !detail.isEmpty()) {
                    sb.append("\nGagal: ").append(detail);
                }
            }
            setTextIfChanged(termuxStatusView, sb.toString());
            if (termuxActivateButton != null) {
                setVisIfChanged(termuxActivateButton,
                        installed || installing ? View.GONE : View.VISIBLE);
            }
            if (termuxDeleteButton != null) {
                setVisIfChanged(termuxDeleteButton, installed ? View.VISIBLE : View.GONE);
            }
            if (mcpSshStatusView != null) {
                JSONObject ssh = cachedSsh != null ? cachedSsh : BridgeSsh.statusJson(activity);
                StringBuilder ms = new StringBuilder();
                ms.append("MCP: ").append(bridge.isRunning()
                        ? "aktif di /mcp (token agent pairing)"
                        : "mati, tap Mulai Kerja dulu");
                ms.append("\nSSH: ");
                if (!ssh.optBoolean("termuxInstalled")) {
                    ms.append("butuh Termux aktif dulu");
                } else if (ssh.optBoolean("running")) {
                    ms.append("● jalan port ").append(ssh.optInt("port"))
                      .append(" dengar ").append(ssh.optString("listenAddress"))
                      .append(" (Tailscale saja, kunci saja)");
                } else if (ssh.optBoolean("starting")) {
                    ms.append("menyiapkan…");
                } else {
                    ms.append("mati");
                    if (!ssh.optBoolean("opensshInstalled")) {
                        ms.append(" · openssh diinstall otomatis saat diaktifkan");
                    }
                }
                ms.append("\nKunci publik terdaftar: ")
                  .append(ssh.optInt("authorizedKeys"));
                String fp = ssh.optString("hostKeyFingerprint", "");
                if (!fp.isEmpty()) ms.append("\nHost key: ").append(fp);
                String err = ssh.optString("lastError", "");
                if (!err.isEmpty()) ms.append("\nTerakhir gagal: ").append(err);
                setTextIfChanged(mcpSshStatusView, ms.toString());
                if (chatgptTunnelStatusView != null) {
                    setTextIfChanged(chatgptTunnelStatusView,
                            BridgeChatGptTunnel.statusLine());
                }
                if (chatgptTunnelButton != null) {
                    String label = BridgeChatGptTunnel.statusJson()
                            .optBoolean("wantRunning")
                            ? "Stop Tunnel ChatGPT"
                            : "Mulai Tunnel ChatGPT";
                    if (!label.contentEquals(chatgptTunnelButton.getText())) {
                        chatgptTunnelButton.setText(label);
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    /**
     * Status ringan khusus panel: tanpa SSH/MCP/update/file dan tanpa
     * query PackageManager Shizuku (kecuali Lanjutan terbuka), supaya
     * refresh tidak mengganggu scroll. API agent tetap statusJson penuh.
     */
    private JSONObject dashboardStatus(boolean detail) {
        JSONObject out = new JSONObject();
        try {
            out.put("bridgeRunning", bridge.isRunning());
            out.put("port", AndroidControlBridge.PORT);
            out.put("paired", bridge.agentCount() > 0);
            out.put("agents", bridge.agentsJson());
            out.put("screenLock", bridge.displays().screenLockJson(null));
            out.put("displays", bridge.displays().displaysJson(null));
            out.put("activeDisplays", bridge.displays().activeCount());
            out.put("bootNote", bridge.bootNote());
            out.put("lastError", bridge.lastError());
            out.put("tlsError", bridge.tlsError());
            out.put("shizukuState", bridge.shizuku().state());
            out.put("pairingActive", bridge.pairingRemainingMs() > 0);
            if (detail) out.put("shizuku", bridge.displays().shizukuStatus());
            out.put("secondaryDisplay", bridge.displays().status());
            out.put("accessibility",
                    BridgeAccessibilityService.statusJson(activity));
        } catch (Exception ignored) {}
        return out;
    }

    private void refresh() {
        if (bigStatus == null) return;
        if (refreshRunning) { refreshPending = true; return; }
        refreshRunning = true;
        final boolean detail = advancedBox != null
                && advancedBox.getVisibility() == View.VISIBLE;
        final boolean wantTermux = currentTab == 2;
        new Thread(() -> {
            try {
                cachedStatus = dashboardStatus(detail);
                if (wantTermux) {
                    cachedTermux = BridgeTermux.statusJson(activity);
                    cachedSsh = BridgeSsh.statusJson(activity);
                }
                long now = System.currentTimeMillis();
                if (now - lastUpdateCheckAt >= 10000) {
                    lastUpdateCheckAt = now;
                    lastUpdateInfo = BridgeUpdateManager.pendingInfo(activity);
                }
            } catch (Throwable ignored) {}
            handler.post(() -> {
                refreshRunning = false;
                applyRefresh();
                if (refreshPending) { refreshPending = false; refresh(); }
            });
        }, "muse-panel-refresh").start();
    }

    private void applyRefresh() {
        if (bigStatus == null) return;
        // Berat (status Termux/SSH) hanya saat menu Terminal terbuka;
        // di menu lain scroll tidak diganggu kerja latar.
        if (currentTab == 2) refreshTermuxUi();
        try {
            boolean detailTerbuka = advancedBox != null
                    && advancedBox.getVisibility() == View.VISIBLE;
            JSONObject s = cachedStatus != null ? cachedStatus : dashboardStatus(detailTerbuka);
            JSONObject display = s.optJSONObject("secondaryDisplay");
            JSONObject shizuku = s.optJSONObject("shizuku");
            boolean running = s.optBoolean("bridgeRunning");
            boolean displayActive = display != null && display.optBoolean("active");
            String bootNote = s.optString("bootNote", "");
            int activeDisplays = s.optInt("activeDisplays");
            if (!running && startPreparing) {
                long sec = startStartedAt == 0 ? 0
                        : Math.max(0, (System.currentTimeMillis() - startStartedAt) / 1000);
                setTextIfChanged(bigStatus, "Menyiapkan…");
                setTextIfChanged(detailStatus, "Menyiapkan bridge (TLS) + Shizuku… "
                        + sec + " detik. Jangan tap berulang.");
            } else if (!running && !startError.isEmpty()) {
                setTextIfChanged(bigStatus, startError.contains("Shizuku")
                        ? "Menunggu izin Shizuku" : "Gagal mulai");
                setTextIfChanged(detailStatus, "Sebab: " + startError
                        + "\nTap Mulai Kerja lagi. Log lengkap di menu Log.");
            } else if (!running && !s.optString("lastError", "").isEmpty()) {
                setTextIfChanged(bigStatus, "Gagal mulai");
                setTextIfChanged(detailStatus, "Sebab: " + s.optString("lastError")
                        + "\nTap Mulai Kerja lagi. Log lengkap di menu Log.");
            } else if (running && activeDisplays > 0) {
                setTextIfChanged(bigStatus, "Sedang kerja");
                setTextIfChanged(detailStatus, bootNote.isEmpty()
                        ? activeDisplays + " layar agent aktif (maks 4). "
                                + "Tutup panel lewat tombol Tutup pojok kanan atas; "
                                + "layar utama bebas dipakai."
                        : bootNote);
            } else if (running) {
                setTextIfChanged(bigStatus, "Siap");
                setTextIfChanged(detailStatus, !bootNote.isEmpty() ? bootNote
                        : "Bridge jalan. Layar dibuat saat agent mulai "
                                + "kerja, maks 4 layar. Shizuku: "
                                + s.optString("shizukuState", "-"));
            } else {
                setTextIfChanged(bigStatus, "Belum mulai");
                setTextIfChanged(detailStatus, "Ketuk Mulai Kerja sekali saja. "
                        + "Kalau Shizuku minta izin, ketuk Izinkan.");
            }
            // Info update menyentuh file: cek paling sering 10 detik sekali.
            JSONObject update = lastUpdateInfo;
            if (updateBox != null) {
                boolean available = update != null && update.optBoolean("available");
                setVisIfChanged(updateBox, available ? View.VISIBLE : View.GONE);
                if (available) {
                    long sizeKb = Math.max(1, update.optLong("size") / 1024);
                    String sha = update.optString("sha256", "");
                    setTextIfChanged(updateDetail, "Versi " + update.optString("versionName", "?")
                            + " (" + update.optLong("versionCode") + ") · " + sizeKb + " KB"
                            + (sha.length() >= 12 ? " · SHA-256 " + sha.substring(0, 12) + "…" : "")
                            + "\nSudah terverifikasi paket + sertifikat sama. "
                            + "Tap Update sekali saja.");
                }
            }
            if (currentTab == 1) renderAgents(s.optJSONArray("agents"));
            if (accessibilityStatus != null) {
                JSONObject a11y = s.optJSONObject("accessibility");
                boolean ready = a11y != null && a11y.optBoolean("ready");
                boolean sys = a11y != null && a11y.optBoolean("systemEnabled");
                setTextIfChanged(accessibilityStatus, ready
                        ? "● Aksesibilitas siap — Muse membaca tombol dan tap "
                                + "berdasarkan teks di layar kedua."
                        : "Aksesibilitas: " + (a11y == null ? "belum diketahui"
                                : a11y.optString("note", "belum aktif")));
                if (accessibilityButton != null) {
                    setTextIfChanged(accessibilityButton, sys
                            ? "Buka Pengaturan Aksesibilitas"
                            : "Aktifkan Aksesibilitas");
                }
            }
            if (queueStatus != null) {
                renderDisplays(s.optJSONArray("displays"));
                JSONObject lock = s.optJSONObject("screenLock");
                org.json.JSONArray queue = lock == null ? null
                        : lock.optJSONArray("queue");
                StringBuilder queueText = new StringBuilder();
                if (queue != null && queue.length() > 0) {
                    queueText.append("Antre layar: ");
                    for (int i = 0; i < queue.length(); i++) {
                        JSONObject q = queue.optJSONObject(i);
                        if (i > 0) queueText.append(", ");
                        queueText.append(q == null ? "?"
                                : q.optString("agent", "?"));
                    }
                }
                setTextIfChanged(queueStatus, queueText.toString());
                setVisIfChanged(queueStatus, queueText.length() > 0
                        ? View.VISIBLE : View.GONE);
                if (forceReleaseButton != null) {
                    forceReleaseButton.setEnabled(activeDisplays > 0
                            || (queue != null && queue.length() > 0));
                }
            }
            String pairCode = bridge.pairingCode();
            boolean codeActive = running && s.optBoolean("pairingActive")
                    && pairCode != null && !pairCode.isEmpty();
            if (pairingBox != null) {
                setVisIfChanged(pairingBox, running ? View.VISIBLE : View.GONE);
                if (codeActive) {
                    setTextIfChanged(pairingCodeView, pairCode);
                    long remainSec = (bridge.pairingRemainingMs() + 999) / 1000;
                    setTextIfChanged(pairingCountdown, "Sisa waktu kode: "
                            + (remainSec / 60) + ":" + String.format("%02d", remainSec % 60)
                            + " — sekali pakai, jangan dibagikan ke orang lain");
                } else {
                    setTextIfChanged(pairingCodeView, "—");
                    setTextIfChanged(pairingCountdown, running
                            ? "Kode kedaluwarsa/sudah dipakai. Tap Kode Pairing Baru."
                            : "");
                }
            }
            StringBuilder sb = new StringBuilder();
            sb.append("Shizuku: ").append(shizuku == null ? "-"
                    : shizuku.optString("state", "-")).append('\n');
            sb.append("Bridge: ").append(running ? "aktif https port " + s.optInt("port") : "mati")
                    .append(" · pairing: ").append(s.optBoolean("paired") ? "otomatis terhubung" : "belum")
                    .append('\n');
            sb.append(bridge.displays().summary()).append('\n');
            if (display != null && displayActive) {
                sb.append("Layar utama agent: ID ")
                        .append(display.optInt("displayId"))
                        .append(display.optBoolean("viaShizuku")
                                ? " · via Shizuku (bisa buka aplikasi lain)"
                                : " · privat fallback (belum bisa buka aplikasi lain)")
                        .append('\n');
            }
            sb.append("Sumber TLS: ").append(bridge.tlsSource())
              .append(" · agent persisten: ").append(bridge.agentCount());
            if (!bridge.tlsError().isEmpty()) {
                sb.append("\nTLS error terakhir: ").append(bridge.tlsError());
            }
            // Detail teknis + log hanya dibangun saat Lanjutan terbuka.
            if (advancedBox != null
                    && advancedBox.getVisibility() == View.VISIBLE) {
                String advancedText = sb.toString();
                if (!advancedText.equals(lastAdvancedText)) {
                    lastAdvancedText = advancedText;
                    advancedView.setText(advancedText);
                }
                String logText = bridge.audit().text();
                if (logText.length() > 12000) {
                    logText = "…\n" + logText.substring(logText.length() - 12000);
                }
                if (!logText.equals(lastLogText)) {
                    lastLogText = logText;
                    logView.setText(logText);
                }
            }
        } catch (Exception ignored) {}
    }


    private LinearLayout card(int bg, int stroke) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(bg);
        drawable.setCornerRadius(dp(16));
        drawable.setStroke(dp(1), stroke);
        box.setBackground(drawable);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(6), 0, dp(6));
        box.setLayoutParams(lp);
        return box;
    }

    private void copyText(String label, String value, String toast) {
        ClipboardManager clipboard =
                (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText(label, value == null ? "" : value));
        }
        Toast.makeText(activity, toast, Toast.LENGTH_SHORT).show();
    }

    private void appendTerminal(String line) {
        if (terminalOutput == null) return;
        if (terminalOutput.length() > 60000) {
            String current = terminalOutput.getText().toString();
            terminalOutput.setText(current.substring(current.length() - 40000));
        }
        terminalOutput.append("\n" + line);
        if (terminalScroll != null) {
            terminalScroll.post(() -> terminalScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void terminalClear() {
        if (terminalOutput != null) terminalOutput.setText("$ ");
    }

    private void terminalInsert(String text) {
        if (terminalInput == null) return;
        int start = Math.max(0, terminalInput.getSelectionStart());
        terminalInput.getText().insert(start, text);
        terminalInput.requestFocus();
    }

    private void terminalHistoryStep(int delta) {
        if (terminalHistory.isEmpty() || terminalInput == null) return;
        terminalHistoryIndex += delta;
        if (terminalHistoryIndex < -1) terminalHistoryIndex = -1;
        if (terminalHistoryIndex >= terminalHistory.size()) {
            terminalHistoryIndex = terminalHistory.size() - 1;
        }
        terminalInput.setText(terminalHistoryIndex < 0 ? ""
                : terminalHistory.get(terminalHistoryIndex));
        terminalInput.setSelection(terminalInput.getText().length());
        terminalInput.requestFocus();
    }

    private void terminalSpecialKey(String label) {
        switch (label) {
            case "ESC":
                if (terminalInput != null) terminalInput.setText("");
                terminalCtrlArmed = false;
                break;
            case "TAB":
                terminalInsert("\t");
                break;
            case "CTRL":
                terminalCtrlArmed = !terminalCtrlArmed;
                Toast.makeText(activity, terminalCtrlArmed
                        ? "CTRL aktif: tap C berhenti, L bersih"
                        : "CTRL mati", Toast.LENGTH_SHORT).show();
                break;
            case "↑": terminalHistoryStep(1); break;
            case "↓": terminalHistoryStep(-1); break;
            case "←":
                if (terminalInput != null) {
                    int pos = Math.max(0, terminalInput.getSelectionStart() - 1);
                    terminalInput.setSelection(pos);
                    terminalInput.requestFocus();
                }
                break;
            case "→":
                if (terminalInput != null) {
                    int pos = Math.min(terminalInput.getText().length(),
                            terminalInput.getSelectionStart() + 1);
                    terminalInput.setSelection(pos);
                    terminalInput.requestFocus();
                }
                break;
            case "⏎": runTerminalFromPanel(false); break;
            default: break;
        }
    }

    private void runTerminalFromPanel(boolean confirmed) {
        if (terminalRunning) {
            Toast.makeText(activity, "Terminal masih jalan, tunggu atau STOP proses",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        String command = terminalInput.getText().toString().trim();
        if (terminalCtrlArmed) {
            terminalCtrlArmed = false;
            if (command.equalsIgnoreCase("c")) {
                new Thread(() -> BridgeTerminal.stop(activity, bridge.audit())).start();
                appendTerminal("^C");
                terminalInput.setText("");
                return;
            }
            if (command.equalsIgnoreCase("l")) {
                terminalClear();
                terminalInput.setText("");
                return;
            }
        }
        if (command.isEmpty()) {
            Toast.makeText(activity, "Ketik perintah dulu", Toast.LENGTH_SHORT).show();
            return;
        }
        String reason = BridgeTerminal.destructiveReason(command);
        if (reason != null && !confirmed) {
            new AlertDialog.Builder(activity)
                    .setTitle("Perintah berbahaya")
                    .setMessage("Perintah ini termasuk " + reason + ":\n\n" + command
                            + "\n\nYakin jalankan? Ini tidak bisa dibatalkan.")
                    .setNegativeButton("Batal", null)
                    .setPositiveButton("Ya, jalankan", (d, w) -> runTerminalFromPanel(true))
                    .show();
            return;
        }
        terminalRunning = true;
        terminalHistoryIndex = -1;
        appendTerminal(("termux".equals(terminalShell) ? "~ $ " : "$ ") + command);
        terminalInput.setText("");
        if (!terminalHistory.contains(command)) {
            terminalHistory.add(0, command);
            while (terminalHistory.size() > 8) terminalHistory.remove(terminalHistory.size() - 1);
            renderTerminalHistory();
        }
        new Thread(() -> {
            JSONObject result = BridgeTerminal.run(activity, bridge.audit(),
                    command, confirmed,
                    "termux".equals(terminalShell) ? 120
                            : BridgeTerminal.DEFAULT_TIMEOUT_SEC,
                    terminalShell);
            handler.post(() -> {
                terminalRunning = false;
                String output = result.optString("output", "");
                if (!output.isEmpty()) appendTerminal(output.trim());
                if (result.optBoolean("ok")) {
                    appendTerminal("[selesai exit=" + result.optInt("exitCode")
                            + " · " + result.optLong("durationMs") + "ms"
                            + (result.optBoolean("timedOut") ? " · TIMEOUT" : "") + "]");
                } else {
                    appendTerminal("[gagal] " + result.optString("error", "tidak diketahui"));
                }
                refresh();
            });
        }, "muse-terminal-panel").start();
    }

    private void renderTerminalHistory() {
        if (terminalHistoryBox == null) return;
        terminalHistoryBox.removeAllViews();
        if (terminalHistory.isEmpty()) return;
        terminalHistoryBox.addView(text("Riwayat — ketuk buat pakai lagi",
                12, Color.rgb(170, 170, 170), true));
        for (String item : terminalHistory) {
            TextView row = text("↺  " + item, 12, Color.rgb(242, 242, 242), false);
            row.setTypeface(Typeface.MONOSPACE);
            row.setPadding(dp(6), dp(8), dp(6), dp(8));
            row.setOnClickListener(v -> terminalInput.setText(item));
            terminalHistoryBox.addView(row);
        }
    }

    private Button designButton(String label, int bg, int fg) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(18);
        button.setTextColor(fg);
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(bg);
        drawable.setCornerRadius(dp(14));
        button.setBackground(drawable);
        return button;
    }

    private Button bigButton(String label, int bg, int fg, int iconKind) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(17);
        button.setTypeface(null, Typeface.BOLD);
        button.setTextColor(fg);
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(bg);
        drawable.setCornerRadius(dp(14));
        button.setBackground(drawable);
        button.setCompoundDrawables(
                MuseIcons.icon(iconKind, fg, dp(24)), null, null, null);
        button.setCompoundDrawablePadding(dp(10));
        button.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(64)));
        return button;
    }

    private Button button(String label, View.OnClickListener listener) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTextColor(Color.rgb(242, 242, 242));
        button.setMinHeight(dp(48));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(38, 38, 38));
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), Color.rgb(64, 64, 64));
        button.setBackground(bg);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(52), 1);
        lp.setMargins(dp(4), 0, dp(4), 0);
        button.setLayoutParams(lp);
        return button;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(null, android.graphics.Typeface.BOLD);
        return view;
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
