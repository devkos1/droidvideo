package hu.droidvideo;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.util.*;
import java.util.concurrent.*;

public final class MainActivity extends Activity {
    private static final int BG = 0xff121316;
    private static final int PANEL = 0xff1b1d22;
    private static final int CARD = 0xff22252c;
    private static final int BORDER = 0xff2f333d;
    private static final int TEXT = 0xfff1f3f5;
    private static final int MUTED = 0xff9aa1ad;
    private static final int ACCENT = 0xff22c55e;
    private static final int ACCENT_DARK = 0xff092112;
    private static final int WARN = 0xfff59e0b;
    private static final int DANGER = 0xffef4444;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService peakingWorker = Executors.newSingleThreadExecutor();
    private CameraService service;
    private boolean bound, visible, busy, syncing, draggingZoom, draggingExposure, draggingFocus, draggingIso, loaded, pollPending, peakingBusy;
    private boolean proOpen = false;
    private boolean focusPeakingEnabled = true;
    private long lastLiveControlMs = 0;
    private boolean setupVisible = false;
    private boolean setupWifiTab = false;
    private boolean askedPermissionsOnce = false;

    private FrameLayout root;
    private LinearLayout cameraContainer;
    private ScrollView setupContainer;
    private LinearLayout bodyLayout;
    private FrameLayout previewFrame;
    private ScrollView controlsScroll;

    // Camera UI views
    private TextureView preview;
    private ImageView peakingOverlay;
    private View focusRing;
    private TextView state, batteryText, zoomValue, exposureValue, focusDistValue, isoValue, proReadout, previewNote, audioState;
    private ProgressBar audioMeter;
    private Spinner cameras, modes, bitratePreset, whiteBalance, rotationSpinner, shutterSpinner, microphones, audioModeSpinner, channels;
    private SeekBar zoom, exposure, focusSeek, isoSeek;
    private Switch torch, mirrorSwitch, stabSwitch, phonePreviewSwitch, focusPeakingSwitch, aeLockSwitch, awbLockSwitch, manualExpSwitch;
    private Button start, autofocus, wifiBtn, rotateBtn, proHeaderBtn, lockAllBtn, resetAutoBtn;
    private LinearLayout proContainer;

    // Interactive setup checklist views
    private Button setupAutoBtn, setupContinueBtn, setupTabUsb, setupTabWifi;
    private TextView permStatus, usbDevStatus, usbAdbStatus, usbCableStatus, wifiConnStatus, wifiCodeView, wifiIpView, battStatus;
    private Button permBtn, usbDevBtn, usbAdbBtn, wifiSettingsBtn, wifiShareBtn, wifiCopyBtn, battBtn;
    private LinearLayout setupUsbSection, setupWifiSection, wifiCodeBox;

    private JSONArray catalog = new JSONArray(), inputs = new JSONArray();
    private JSONObject status = new JSONObject();
    private String displayedCamera = "", displayedMode = "";
    private String lastWifiLink = "";
    private final Runnable hideFocusRing = () -> { if (focusRing != null) focusRing.setVisibility(View.GONE); };
    private final Runnable peakingLoop = new Runnable() {
        public void run() {
            boolean want = visible && focusPeakingEnabled && status.optString("phase").equals("streaming")
                && (draggingFocus || status.optBoolean("manualFocus")) && preview != null && preview.isAvailable();
            if (!want) {
                if (peakingOverlay != null && peakingOverlay.getVisibility() != View.GONE) {
                    peakingOverlay.setVisibility(View.GONE);
                    peakingOverlay.setImageBitmap(null);
                }
                return;
            }
            if (!peakingBusy && preview.getWidth() > 0 && preview.getHeight() > 0) {
                int pw = Math.min(240, preview.getWidth());
                int ph = Math.max(90, Math.round(pw * preview.getHeight() / (float) preview.getWidth()));
                Bitmap sample = null;
                try { sample = preview.getBitmap(pw, ph); } catch (Exception ignored) {}
                if (sample != null) {
                    peakingBusy = true;
                    final Bitmap frame = sample;
                    peakingWorker.execute(() -> {
                        try {
                            int w = frame.getWidth(), h = frame.getHeight();
                            int[] px = new int[w * h];
                            frame.getPixels(px, 0, w, 0, 0, w, h);
                            frame.recycle();
                            int[] luma = new int[w * h];
                            for (int i = 0; i < px.length; i++) {
                                int c = px[i];
                                luma[i] = (((c >> 16) & 255) * 77 + ((c >> 8) & 255) * 150 + (c & 255) * 29) >> 8;
                            }
                            int[] out = new int[w * h];
                            for (int y = 1; y < h - 1; y++) {
                                int row = y * w;
                                for (int x = 1; x < w - 1; x++) {
                                    int idx = row + x;
                                    int lap = Math.abs((luma[idx] << 2) - luma[idx - 1] - luma[idx + 1] - luma[idx - w] - luma[idx + w]);
                                    if (lap > 36) out[idx] = 0xeb22ff66;
                                }
                            }
                            Bitmap mask = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888);
                            ui.post(() -> {
                                peakingBusy = false;
                                if (visible && focusPeakingEnabled && (draggingFocus || status.optBoolean("manualFocus")) && peakingOverlay != null) {
                                    peakingOverlay.setImageBitmap(mask);
                                    peakingOverlay.setVisibility(View.VISIBLE);
                                } else {
                                    mask.recycle();
                                }
                            });
                        } catch (Exception e) {
                            try { if (!frame.isRecycled()) frame.recycle(); } catch (Exception ignored) {}
                            ui.post(() -> peakingBusy = false);
                        }
                    });
                }
            }
            ui.postDelayed(this, 130);
        }
    };

    private static final String[] QUALITY_IDS = {"eco", "balanced", "studio"};
    private static final int[] ROTATION_VALUES = {-1, 0, 90, 180, 270};
    private static final String[] WB_IDS = {"auto", "daylight", "cloudy", "incandescent", "fluorescent"};
    private static final String[] AUDIO_MODE_IDS = {"voice", "studio"};
    private static final long[] SHUTTER_STOPS_NS = {
        1_000_000L, 2_000_000L, 4_000_000L, 8_000_000L, 10_000_000L,
        16_666_667L, 20_000_000L, 33_333_333L, 40_000_000L, 66_666_667L, 100_000_000L
    };
    private static final String[] SHUTTER_LABELS = {
        "1/1000 s", "1/500 s", "1/250 s", "1/125 s", "1/100 s (50Hz)",
        "1/60 s (60Hz)", "1/50 s (50Hz)", "1/30 s", "1/25 s", "1/15 s", "1/10 s"
    };

    private final ServiceConnection connection = new ServiceConnection() {
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((CameraService.LocalBinder) binder).service();
            service.setQuitListener(() -> ui.post(() -> {
                if (bound) { try { unbindService(connection); } catch (Exception ignored) {} bound = false; }
                service = null;
                loaded = false;
                if (!isFinishing()) finishAndRemoveTask();
            }));
            service.promoteMicrophone();
            if (service.engine == null) { toast(service.startupError); return; }
            if (preview.isAvailable() && visible) service.engine.attachPreview(preview);
            refresh();
            refreshSetupUi();
            ui.removeCallbacks(poll);
            ui.post(poll);
        }
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            loaded = false;
            state.setText(t("Service stopped. Reopen the app.", "A szolgáltatás leállt. Nyisd újra az appot."));
        }
    };

    private final Runnable poll = new Runnable() {
        public void run() {
            if (!visible) return;
            if (service != null && !busy && !pollPending) {
                pollPending = true;
                worker.execute(() -> {
                    try {
                        JSONObject next = service.call("/status", new JSONObject());
                        ui.post(() -> {
                            pollPending = false;
                            applyStatus(next);
                        });
                    } catch (Exception e) {
                        ui.post(() -> {
                            pollPending = false;
                            state.setText(e.getMessage());
                        });
                    }
                });
            }
            ui.postDelayed(this, 350);
        }
    };

    private String t(String en, String hu) { return UiText.choose(this, en, hu); }
    private int dp(float n) { return (int) (n * getResources().getDisplayMetrics().density + .5f); }

    private GradientDrawable box(int color, int radiusDp, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) d.setStroke(dp(1), strokeColor);
        return d;
    }

    private TextView text(String value, int size, int color) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(color);
        v.setTextSize(size);
        return v;
    }

    private Button button(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(primary ? ACCENT_DARK : TEXT);
        b.setBackground(box(primary ? ACCENT : CARD, 8, primary ? 0 : BORDER));
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setMinHeight(dp(40));
        b.setMinimumHeight(dp(40));
        return b;
    }

    private Button chipButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setTextSize(12);
        b.setTextColor(TEXT);
        b.setBackground(box(CARD, 8, BORDER));
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(34));
        b.setMinimumHeight(dp(34));
        return b;
    }

    private LinearLayout.LayoutParams chipParams(int leftMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(34));
        lp.leftMargin = dp(leftMarginDp);
        return lp;
    }

    private void gap(LinearLayout panel, int n) {
        panel.addView(new Space(this), new LinearLayout.LayoutParams(1, dp(n)));
    }

    private void label(LinearLayout panel, String en, String hu) {
        TextView l = text(t(en, hu), 11, MUTED);
        panel.addView(l);
        gap(panel, 4);
    }

    private void items(Spinner view, String[] labels) {
        ArrayAdapter<String> a = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            public View getView(int pos, View conv, ViewGroup parent) {
                View v = super.getView(pos, conv, parent);
                if (v instanceof TextView) { ((TextView) v).setTextColor(TEXT); ((TextView) v).setTextSize(13); }
                return v;
            }
        };
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        view.setAdapter(a);
        view.setBackground(box(BG, 8, BORDER));
        view.setPadding(dp(8), 0, dp(8), 0);
    }

    private void selectListener(Spinner s, Runnable action) {
        s.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onNothingSelected(AdapterView<?> p) {}
            public void onItemSelected(AdapterView<?> p, View v, int i, long id) {
                if (!syncing && !busy && loaded) action.run();
            }
        });
    }

    private boolean hasCameraPerm() { return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED; }
    private boolean hasMicPerm() { return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED; }
    private boolean hasNotifPerm() { return Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED; }
    private boolean hasAllPerms() { return hasCameraPerm() && hasMicPerm() && hasNotifPerm(); }

    private boolean isDevOptionsEnabled() {
        try { return Settings.Global.getInt(getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0; }
        catch (Exception e) { return false; }
    }

    private boolean isAdbEnabled() {
        try { return Settings.Global.getInt(getContentResolver(), Settings.Global.ADB_ENABLED, 0) != 0; }
        catch (Exception e) { return false; }
    }

    private boolean isUsbPlugged() {
        try {
            Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return false;
            return i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) == BatteryManager.BATTERY_PLUGGED_USB;
        } catch (Exception e) { return false; }
    }

    private boolean isBatteryOptimizedIgnored() {
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) { return true; }
    }

    private void requestAllMissingPermissions() {
        List<String> needed = new ArrayList<>();
        if (!hasCameraPerm()) needed.add(Manifest.permission.CAMERA);
        if (!hasMicPerm()) needed.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && !hasNotifPerm()) needed.add(Manifest.permission.POST_NOTIFICATIONS);
        if (needed.isEmpty()) return;
        boolean shouldOpenSettings = askedPermissionsOnce;
        if (shouldOpenSettings) {
            boolean canPrompt = false;
            for (String p : needed) if (shouldShowRequestPermissionRationale(p)) canPrompt = true;
            if (!canPrompt) {
                openAppSettings();
                return;
            }
        }
        askedPermissionsOnce = true;
        requestPermissions(needed.toArray(new String[0]), 1);
    }

    private void openAppSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            toast(t("Open Android Settings → Apps → DroidVideo → Permissions.", "Nyisd meg: Beállítások → Alkalmazások → DroidVideo → Engedélyek."));
        }
    }

    private void openDeviceInfoSettings() {
        toast(t("Tap 'Build number' 7 times, then press Back to return.", "Koppints 7-szer a Buildszámra (MIUI/HyperOS: MIUI verzió), majd lépj vissza!"));
        try {
            startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (Exception ignored) {}
        }
    }

    private void openDeveloperSettings() {
        if (!isDevOptionsEnabled()) {
            openDeviceInfoSettings();
            return;
        }
        toast(t("Turn on 'USB debugging', then press Back to return.", "Kapcsold be az „USB-hibakeresés” kapcsolót, majd lépj vissza!"));
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (Exception e) {
            openDeviceInfoSettings();
        }
    }

    private void openWifiSettings() {
        try { startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)); }
        catch (Exception e) { try { startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (Exception ignored) {} }
    }

    @SuppressLint("BatteryLife")
    private void openBatteryOptimization() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (Exception ignored) {}
        }
    }

    private void runAutoSetup() {
        if (!hasAllPerms()) {
            requestAllMissingPermissions();
            return;
        }
        if (!setupWifiTab) {
            if (!isDevOptionsEnabled()) { openDeviceInfoSettings(); return; }
            if (!isAdbEnabled()) { openDeveloperSettings(); return; }
        } else {
            String ip = service != null ? service.wifiAddress() : "";
            if (ip.isEmpty()) { openWifiSettings(); return; }
            if (!status.optBoolean("wifiEnabled")) { toggleWifiInSetup(true); return; }
        }
        if (!isBatteryOptimizedIgnored()) {
            openBatteryOptimization();
            return;
        }
        finishSetup();
    }

    private void finishSetup() {
        if (!hasCameraPerm()) {
            requestAllMissingPermissions();
            return;
        }
        getSharedPreferences("ui", 0).edit().putBoolean("setupDone", true).apply();
        showSetup(false);
        ensureService();
    }

    private void showSetup(boolean show) {
        setupVisible = show;
        setupContainer.setVisibility(show ? View.VISIBLE : View.GONE);
        cameraContainer.setVisibility(show ? View.GONE : View.VISIBLE);
        if (show) refreshSetupUi();
    }

    private LinearLayout makeSetupCard(LinearLayout parent, String titleText) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(box(PANEL, 12, BORDER));
        TextView h = text(titleText, 15, TEXT);
        h.setTypeface(null, Typeface.BOLD);
        card.addView(h);
        gap(card, 6);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(12);
        parent.addView(card, lp);
        return card;
    }

    private LinearLayout makeSetupRow(LinearLayout parent, TextView statusOut, Button actionBtn) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(statusOut, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-2, -2);
        bp.leftMargin = dp(10);
        row.addView(actionBtn, bp);
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private void buildSetupUi() {
        setupContainer = new ScrollView(this);
        setupContainer.setBackgroundColor(BG);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(14), dp(18), dp(24));
        setupContainer.addView(col, new ScrollView.LayoutParams(-1, -2));

        // Top bar
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView brand = text("DroidVideo", 21, TEXT);
        brand.setTypeface(null, Typeface.BOLD);
        top.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        Button lang = button(UiText.english(this) ? "EN / HU" : "HU / EN", false);
        lang.setOnClickListener(v -> {
            getSharedPreferences("ui", 0).edit().putString("language", UiText.english(this) ? "hu" : "en").apply();
            recreate();
        });
        top.addView(lang);
        col.addView(top, new LinearLayout.LayoutParams(-1, -2));
        gap(col, 14);

        TextView heading = text(t("Quick phone setup", "Gyors telefon-beállítás"), 22, TEXT);
        heading.setTypeface(null, Typeface.BOLD);
        col.addView(heading);
        gap(col, 4);
        col.addView(text(t(
            "Tap the buttons below — DroidVideo checks each step automatically and opens the exact setting you need.",
            "Koppints az alábbi gombokra — a DroidVideo magától ellenőrzi az állapotot, és pontosan a szükséges beállítást nyitja meg."
        ), 13, MUTED));
        gap(col, 14);

        setupAutoBtn = button(t("Auto-configure next step", "Következő lépés automatikus beállítása"), true);
        setupAutoBtn.setTypeface(null, Typeface.BOLD);
        setupAutoBtn.setOnClickListener(v -> runAutoSetup());
        col.addView(setupAutoBtn, new LinearLayout.LayoutParams(-1, dp(48)));
        gap(col, 16);

        // Card 1: Permissions
        LinearLayout c1 = makeSetupCard(col, t("1. Camera & microphone permissions", "1. Kamera és mikrofon engedélye"));
        permStatus = text("", 13, MUTED);
        permBtn = button(t("Allow", "Engedélyezés"), false);
        permBtn.setOnClickListener(v -> requestAllMissingPermissions());
        makeSetupRow(c1, permStatus, permBtn);

        // Card 2: Connection (USB or Wi-Fi)
        LinearLayout c2 = makeSetupCard(col, t("2. Connect to your PC", "2. Kapcsolat a számítógéppel"));
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        setupTabUsb = button(t("USB cable (best)", "USB kábel (legjobb)"), true);
        setupTabWifi = button(t("Wi-Fi (wireless)", "Wi-Fi (kábel nélkül)"), false);
        LinearLayout.LayoutParams t1 = new LinearLayout.LayoutParams(0, dp(40), 1);
        t1.rightMargin = dp(6);
        LinearLayout.LayoutParams t2 = new LinearLayout.LayoutParams(0, dp(40), 1);
        t2.leftMargin = dp(6);
        tabs.addView(setupTabUsb, t1);
        tabs.addView(setupTabWifi, t2);
        c2.addView(tabs, new LinearLayout.LayoutParams(-1, -2));
        gap(c2, 12);

        setupTabUsb.setOnClickListener(v -> { setupWifiTab = false; refreshSetupUi(); });
        setupTabWifi.setOnClickListener(v -> { setupWifiTab = true; refreshSetupUi(); });

        // USB sub-section
        setupUsbSection = new LinearLayout(this);
        setupUsbSection.setOrientation(LinearLayout.VERTICAL);
        usbDevStatus = text("", 13, MUTED);
        usbDevBtn = button(t("Open About phone", "Telefon adatai"), false);
        usbDevBtn.setOnClickListener(v -> openDeviceInfoSettings());
        makeSetupRow(setupUsbSection, usbDevStatus, usbDevBtn);
        gap(setupUsbSection, 10);

        usbAdbStatus = text("", 13, MUTED);
        usbAdbBtn = button(t("Open USB debugging", "USB hibakeresés"), false);
        usbAdbBtn.setOnClickListener(v -> openDeveloperSettings());
        makeSetupRow(setupUsbSection, usbAdbStatus, usbAdbBtn);
        gap(setupUsbSection, 10);

        usbCableStatus = text("", 13, MUTED);
        setupUsbSection.addView(usbCableStatus);
        c2.addView(setupUsbSection);

        // Wi-Fi sub-section
        setupWifiSection = new LinearLayout(this);
        setupWifiSection.setOrientation(LinearLayout.VERTICAL);
        wifiConnStatus = text("", 13, MUTED);
        wifiSettingsBtn = button(t("Wi-Fi settings", "Wi-Fi"), false);
        wifiSettingsBtn.setOnClickListener(v -> openWifiSettings());
        makeSetupRow(setupWifiSection, wifiConnStatus, wifiSettingsBtn);
        gap(setupWifiSection, 10);

        wifiShareBtn = button(t("Turn on Wi-Fi camera", "Wi-Fi kamera bekapcsolása"), true);
        wifiShareBtn.setOnClickListener(v -> toggleWifiInSetup(!status.optBoolean("wifiEnabled")));
        setupWifiSection.addView(wifiShareBtn, new LinearLayout.LayoutParams(-1, dp(42)));
        gap(setupWifiSection, 10);

        wifiCodeBox = new LinearLayout(this);
        wifiCodeBox.setOrientation(LinearLayout.VERTICAL);
        wifiCodeBox.setPadding(dp(14), dp(12), dp(14), dp(12));
        wifiCodeBox.setBackground(box(BG, 10, ACCENT));
        wifiCodeBox.addView(text(t("Type this 6-digit code in DroidVideo on your PC:", "Írd be ezt a 6 jegyű kódot a PC-s DroidVideo appba:"), 12, MUTED));
        wifiCodeView = text("--- ---", 32, ACCENT);
        wifiCodeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        wifiCodeView.setGravity(Gravity.CENTER);
        wifiCodeView.setPadding(0, dp(6), 0, dp(4));
        wifiCodeBox.addView(wifiCodeView);
        wifiIpView = text("", 12, MUTED);
        wifiIpView.setGravity(Gravity.CENTER);
        wifiCodeBox.addView(wifiIpView);
        gap(wifiCodeBox, 8);
        wifiCopyBtn = button(t("Copy full pairing link", "Teljes link másolása"), false);
        wifiCopyBtn.setOnClickListener(v -> {
            if (!lastWifiLink.isEmpty()) {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("DroidVideo", lastWifiLink));
                toast(t("Pairing link copied.", "Párosítási link másolva."));
            }
        });
        wifiCodeBox.addView(wifiCopyBtn, new LinearLayout.LayoutParams(-1, dp(38)));
        wifiCodeBox.setVisibility(View.GONE);
        setupWifiSection.addView(wifiCodeBox);
        setupWifiSection.setVisibility(View.GONE);
        c2.addView(setupWifiSection);

        // Card 3: Background / Battery optimization
        LinearLayout c3 = makeSetupCard(col, t("3. Keep streaming with screen off (optional)", "3. Stabil működés lezárt képernyővel (ajánlott)"));
        battStatus = text("", 13, MUTED);
        battBtn = button(t("Allow", "Beállítás"), false);
        battBtn.setOnClickListener(v -> openBatteryOptimization());
        makeSetupRow(c3, battStatus, battBtn);

        gap(col, 6);
        setupContinueBtn = button(t("Open camera screen", "Tovább a kamerához"), false);
        setupContinueBtn.setOnClickListener(v -> finishSetup());
        col.addView(setupContinueBtn, new LinearLayout.LayoutParams(-1, dp(46)));
    }

    private void toggleWifiInSetup(boolean enable) {
        if (service == null) {
            if (!hasCameraPerm()) { requestAllMissingPermissions(); return; }
            ensureService();
            toast(t("Starting camera service, tap again in a second.", "Szolgáltatás indítása, koppints újra egy pillanat múlva."));
            return;
        }
        wifiShareBtn.setEnabled(false);
        worker.execute(() -> {
            try {
                JSONObject info = service.setWifi(enable);
                ui.post(() -> {
                    wifiShareBtn.setEnabled(true);
                    applyWifiSetupInfo(info);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    wifiShareBtn.setEnabled(true);
                    toast(e.getMessage());
                });
            }
        });
    }

    private void applyWifiSetupInfo(JSONObject info) {
        if (info == null) return;
        boolean enabled = info.optBoolean("enabled");
        String ip = info.optString("address");
        String code = info.optString("formattedPin");
        lastWifiLink = info.optString("pairingUrl");
        wifiConnStatus.setText(ip.isEmpty()
            ? t("● Connect to Wi-Fi or turn on your phone's Mobile Hotspot.", "● Csatlakozz Wi-Fi-re, vagy kapcsold be a telefonos Mobil hotspotot.")
            : t("✓ Wi-Fi / Hotspot ready (" + ip + ")", "✓ Wi-Fi / Hotspot kész (" + ip + ")"));
        wifiConnStatus.setTextColor(ip.isEmpty() ? WARN : ACCENT);
        wifiSettingsBtn.setVisibility(ip.isEmpty() ? View.VISIBLE : View.GONE);
        wifiShareBtn.setText(enabled ? t("Turn off Wi-Fi sharing", "Wi-Fi megosztás kikapcsolása") : t("Turn on Wi-Fi camera", "Wi-Fi kamera bekapcsolása"));
        wifiCodeBox.setVisibility(enabled && !code.isEmpty() ? View.VISIBLE : View.GONE);
        if (enabled && !code.isEmpty()) {
            wifiCodeView.setText(code);
            wifiIpView.setText(t("PC finds this phone automatically · IP: ", "A PC magától megtalálja a telefont · IP: ") + ip);
        }
    }

    private void refreshSetupUi() {
        if (setupContainer == null) return;
        boolean cam = hasCameraPerm(), mic = hasMicPerm(), notif = hasNotifPerm();
        if (cam && mic && notif) {
            permStatus.setText(t("✓ Camera, microphone and notifications allowed", "✓ Kamera, mikrofon és értesítés engedélyezve"));
            permStatus.setTextColor(ACCENT);
            permBtn.setVisibility(View.GONE);
        } else {
            List<String> miss = new ArrayList<>();
            if (!cam) miss.add(t("Camera", "Kamera"));
            if (!mic) miss.add(t("Microphone", "Mikrofon"));
            if (!notif) miss.add(t("Notifications", "Értesítés"));
            permStatus.setText(t("● Needed: ", "● Hiányzik: ") + String.join(", ", miss));
            permStatus.setTextColor(WARN);
            permBtn.setVisibility(View.VISIBLE);
        }

        // Connection tabs visual state
        setupTabUsb.setBackground(box(!setupWifiTab ? ACCENT : CARD, 8, !setupWifiTab ? 0 : BORDER));
        setupTabUsb.setTextColor(!setupWifiTab ? ACCENT_DARK : TEXT);
        setupTabWifi.setBackground(box(setupWifiTab ? ACCENT : CARD, 8, setupWifiTab ? 0 : BORDER));
        setupTabWifi.setTextColor(setupWifiTab ? ACCENT_DARK : TEXT);
        setupUsbSection.setVisibility(setupWifiTab ? View.GONE : View.VISIBLE);
        setupWifiSection.setVisibility(setupWifiTab ? View.VISIBLE : View.GONE);

        // USB checks
        boolean dev = isDevOptionsEnabled();
        boolean adb = isAdbEnabled();
        boolean plugged = isUsbPlugged();

        if (dev) {
            usbDevStatus.setText(t("✓ Developer options enabled", "✓ Fejlesztői mód bekapcsolva"));
            usbDevStatus.setTextColor(ACCENT);
            usbDevBtn.setVisibility(View.GONE);
        } else {
            usbDevStatus.setText(t(
                "● Step A: Open About phone → tap Build number 7 times, then go back.",
                "● A) Nyisd meg a Telefon adatait → koppints 7× a Buildszámra (MIUI/HyperOS: MIUI verzióra), majd lépj vissza."
            ));
            usbDevStatus.setTextColor(WARN);
            usbDevBtn.setVisibility(View.VISIBLE);
        }

        if (adb) {
            usbAdbStatus.setText(t("✓ USB debugging enabled", "✓ USB hibakeresés bekapcsolva"));
            usbAdbStatus.setTextColor(ACCENT);
            usbAdbBtn.setVisibility(View.GONE);
        } else {
            usbAdbStatus.setText(t(
                "● Step B: Turn on 'USB debugging' in Developer options.",
                "● B) Kapcsold be az „USB-hibakeresést” a Fejlesztői beállításokban."
            ));
            usbAdbStatus.setTextColor(dev ? WARN : MUTED);
            usbAdbBtn.setVisibility(View.VISIBLE);
        }

        if (plugged) {
            usbCableStatus.setText(t(
                "✓ USB cable detected. If 'Allow USB debugging?' pops up, tick Always allow and tap Allow.",
                "✓ USB kábel észlelve. Ha felugrik az „USB-hibakeresés engedélyezése?” ablak, pipáld ki a Mindig mezőt és koppints az Engedélyezésre."
            ));
            usbCableStatus.setTextColor(ACCENT);
        } else {
            usbCableStatus.setText(t(
                "Plug in a USB data cable between your phone and PC (or switch to the Wi-Fi tab above).",
                "Dugd össze a telefont a PC-vel USB-adatkábellel (vagy válts felül a Wi-Fi fülre)."
            ));
            usbCableStatus.setTextColor(MUTED);
        }

        // Wi-Fi checks
        if (setupWifiTab && service != null) {
            worker.execute(() -> {
                try {
                    JSONObject info = service.networkInfo();
                    ui.post(() -> applyWifiSetupInfo(info));
                } catch (Exception ignored) {}
            });
        } else if (setupWifiTab) {
            wifiConnStatus.setText(t("Allow camera permission first to start Wi-Fi sharing.", "Előbb engedélyezd a kamerát a Wi-Fi megosztás indításához."));
            wifiConnStatus.setTextColor(MUTED);
        }

        // Battery optimization check
        boolean battOk = isBatteryOptimizedIgnored();
        if (battOk) {
            battStatus.setText(t("✓ Unrestricted background streaming", "✓ Háttérben futás engedélyezve"));
            battStatus.setTextColor(ACCENT);
            battBtn.setVisibility(View.GONE);
        } else {
            battStatus.setText(t("Prevents Android from stopping your camera when the screen locks.", "Megakadályozza, hogy az Android leállítsa a kamerát lezárt kijelzőnél."));
            battStatus.setTextColor(MUTED);
            battBtn.setVisibility(View.VISIBLE);
        }

        boolean coreReady = cam && (setupWifiTab ? status.optBoolean("wifiEnabled") : adb);
        setupAutoBtn.setText(
            !hasAllPerms() ? t("Allow camera & microphone", "Kamera és mikrofon engedélyezése")
            : (!setupWifiTab && !dev) ? t("Open About phone (Developer mode)", "Telefon adatai megnyitása (Fejlesztői mód)")
            : (!setupWifiTab && !adb) ? t("Open USB debugging setting", "USB hibakeresés megnyitása")
            : (setupWifiTab && !status.optBoolean("wifiEnabled")) ? t("Turn on Wi-Fi camera & show code", "Wi-Fi kamera bekapcsolása és kód megjelenítése")
            : !battOk ? t("Allow background streaming", "Háttérben futás engedélyezése")
            : t("All set — open camera", "Minden kész — kamera megnyitása")
        );
        setupContinueBtn.setEnabled(cam);
        setupContinueBtn.setAlpha(cam ? 1f : 0.45f);
        if (coreReady) {
            setupContinueBtn.setBackground(box(ACCENT, 8, 0));
            setupContinueBtn.setTextColor(ACCENT_DARK);
            setupContinueBtn.setText(t("Ready — open camera", "Kész — kamera megnyitása"));
        } else {
            setupContinueBtn.setBackground(box(CARD, 8, BORDER));
            setupContinueBtn.setTextColor(TEXT);
            setupContinueBtn.setText(t("Skip to camera screen", "Ugrás a kamerához"));
        }
    }

    private void buildCameraUi() {
        cameraContainer = new LinearLayout(this);
        cameraContainer.setOrientation(LinearLayout.VERTICAL);
        cameraContainer.setPadding(dp(12), dp(8), dp(12), dp(10));

        // Top toolbar (compact chips + horizontal scroll fallback so nothing ever clips on narrow/scaled screens)
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        TextView title = text("DroidVideo", 16, TEXT);
        title.setTypeface(null, Typeface.BOLD);
        title.setSingleLine(true);
        left.addView(title);
        batteryText = text("", 11, MUTED);
        batteryText.setSingleLine(true);
        left.addView(batteryText);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(-2, -2);
        leftLp.rightMargin = dp(8);
        top.addView(left, leftLp);

        HorizontalScrollView actionsScroll = new HorizontalScrollView(this);
        actionsScroll.setHorizontalScrollBarEnabled(false);
        actionsScroll.setFillViewport(true);
        LinearLayout actionsRow = new LinearLayout(this);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);

        Button setupBtn = chipButton(t("Setup", "Beállítás"));
        setupBtn.setOnClickListener(v -> showSetup(true));
        actionsRow.addView(setupBtn, chipParams(0));

        wifiBtn = chipButton("Wi-Fi");
        wifiBtn.setOnClickListener(v -> wifiDialog());
        actionsRow.addView(wifiBtn, chipParams(6));

        Button sleep = chipButton(t("Dim", "Sötét"));
        sleep.setOnClickListener(v -> darken());
        actionsRow.addView(sleep, chipParams(6));

        Button lang = chipButton(UiText.english(this) ? "EN" : "HU");
        lang.setOnClickListener(v -> {
            getSharedPreferences("ui", 0).edit().putString("language", UiText.english(this) ? "hu" : "en").apply();
            recreate();
        });
        actionsRow.addView(lang, chipParams(6));

        actionsScroll.addView(actionsRow, new HorizontalScrollView.LayoutParams(-2, -1));
        top.addView(actionsScroll, new LinearLayout.LayoutParams(0, -1, 1));

        cameraContainer.addView(top, new LinearLayout.LayoutParams(-1, dp(46)));

        // Responsive body (portrait: vertical, landscape: horizontal)
        bodyLayout = new LinearLayout(this);
        cameraContainer.addView(bodyLayout, new LinearLayout.LayoutParams(-1, 0, 1));

        previewFrame = new FrameLayout(this);
        previewFrame.setBackground(box(Color.BLACK, 12, BORDER));
        previewFrame.setClipToOutline(true);

        preview = new TextureView(this) {
            public boolean performClick() { super.performClick(); return true; }
        };
        previewFrame.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        preview.setContentDescription(t("Live camera. Tap to focus.", "Élőkép. Érintsd meg a fókuszáláshoz."));

        peakingOverlay = new ImageView(this);
        peakingOverlay.setScaleType(ImageView.ScaleType.FIT_XY);
        peakingOverlay.setVisibility(View.GONE);
        previewFrame.addView(peakingOverlay, new FrameLayout.LayoutParams(-1, -1));

        // Visual tap-to-focus ring
        focusRing = new View(this);
        GradientDrawable ring = new GradientDrawable();
        ring.setColor(0x00000000);
        ring.setCornerRadius(dp(6));
        ring.setStroke(dp(2), ACCENT);
        focusRing.setBackground(ring);
        focusRing.setVisibility(View.GONE);
        previewFrame.addView(focusRing, new FrameLayout.LayoutParams(dp(56), dp(56)));

        previewNote = text("", 14, MUTED);
        previewNote.setGravity(Gravity.CENTER);
        previewNote.setPadding(dp(20), dp(20), dp(20), dp(20));
        previewFrame.addView(previewNote, new FrameLayout.LayoutParams(-1, -1));

        state = text(t("Ready for PC (USB / Wi-Fi)", "PC-kapcsolatra kész (USB / Wi-Fi)"), 11, ACCENT);
        state.setPadding(dp(12), dp(7), dp(12), dp(7));
        state.setBackground(box(0xd914181e, 8, BORDER));
        FrameLayout.LayoutParams st = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
        st.setMargins(dp(10), 0, dp(10), dp(10));
        previewFrame.addView(state, st);

        rotateBtn = chipButton("↻ Auto");
        rotateBtn.setBackground(box(0xd914181e, 8, BORDER));
        rotateBtn.setOnClickListener(v -> {
            int curOverride = status.optInt("rotationOverride", -1);
            int curAngle = status.optInt("rotation", 0);
            int next = curOverride < 0 ? ((curAngle + 90) % 360) : ((curOverride + 90) % 360);
            command("/control", obj("rotationOverride", next));
        });
        rotateBtn.setOnLongClickListener(v -> {
            command("/control", obj("rotationOverride", -1));
            toast(t("Rotation: Auto (sensor)", "Forgatás: Automatikus (szenzor)"));
            return true;
        });
        FrameLayout.LayoutParams rotLp = new FrameLayout.LayoutParams(-2, dp(32), Gravity.BOTTOM | Gravity.END);
        rotLp.setMargins(dp(10), 0, dp(10), dp(10));
        previewFrame.addView(rotateBtn, rotLp);

        bodyLayout.addView(previewFrame);

        // Controls panel
        controlsScroll = new ScrollView(this);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(14), dp(14), dp(14), dp(18));
        panel.setBackground(box(PANEL, 12, BORDER));
        controlsScroll.addView(panel);

        start = button(t("Start video", "Élőkép indítása"), true);
        start.setTypeface(null, Typeface.BOLD);
        start.setOnClickListener(v -> {
            if (status.optString("phase").equals("streaming")) command("/stop", new JSONObject());
            else startSelected();
        });
        panel.addView(start, new LinearLayout.LayoutParams(-1, dp(46)));
        gap(panel, 12);

        label(panel, "Lens", "Objektív");
        cameras = new Spinner(this);
        panel.addView(cameras, new LinearLayout.LayoutParams(-1, dp(40)));
        gap(panel, 8);

        label(panel, "Resolution & FPS", "Felbontás és FPS");
        modes = new Spinner(this);
        panel.addView(modes, new LinearLayout.LayoutParams(-1, dp(40)));
        gap(panel, 8);

        label(panel, "Video bitrate", "Videó minőség (bitráta)");
        bitratePreset = new Spinner(this);
        items(bitratePreset, new String[]{
            t("Eco (old phone / weak Wi-Fi)", "Takarékos (régi telefon / gyenge Wi-Fi)"),
            t("Balanced (recommended)", "Normál (ajánlott)"),
            t("Studio (maximum sharpness)", "Stúdió (maximális élesség)")
        });
        bitratePreset.setSelection(1);
        panel.addView(bitratePreset, new LinearLayout.LayoutParams(-1, dp(38)));
        gap(panel, 10);

        zoomValue = text("Zoom · 1.00×", 12, TEXT);
        panel.addView(zoomValue);
        zoom = new SeekBar(this);
        zoom.setMax(1000);
        zoom.setProgressTintList(ColorStateList.valueOf(ACCENT));
        panel.addView(zoom);
        zoom.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar b) { draggingZoom = true; }
            public void onProgressChanged(SeekBar b, int p, boolean user) {
                if (user) zoomValue.setText(String.format(Locale.ROOT, "Zoom · %.2f×", zoomRatio(p)));
            }
            public void onStopTrackingTouch(SeekBar b) {
                draggingZoom = false;
                command("/control", obj("zoom", zoomRatio(b.getProgress())));
            }
        });

        exposureValue = text(t("Exposure · 0", "Expozíció · 0"), 12, TEXT);
        panel.addView(exposureValue);
        exposure = new SeekBar(this);
        exposure.setProgressTintList(ColorStateList.valueOf(ACCENT));
        panel.addView(exposure);
        exposure.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar b) { draggingExposure = true; }
            public void onProgressChanged(SeekBar b, int p, boolean user) {
                if (user) exposureValue.setText(t("Exposure · ", "Expozíció · ") + (p + cameraInfo().optInt("exposureMin")));
            }
            public void onStopTrackingTouch(SeekBar b) {
                draggingExposure = false;
                command("/control", obj("exposure", b.getProgress() + cameraInfo().optInt("exposureMin")));
            }
        });
        gap(panel, 6);

        autofocus = button(t("Autofocus · Auto", "Autofókusz · Auto"), false);
        autofocus.setOnClickListener(v -> command("/control", obj("autofocus", true)));
        panel.addView(autofocus, new LinearLayout.LayoutParams(-1, dp(38)));
        gap(panel, 8);

        // Collapsible Pro manual camera panel
        proHeaderBtn = button(t("▸ Pro mode · Focus & Exposure", "▸ Pro mód · Fókusz és expozíció"), false);
        proHeaderBtn.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        proHeaderBtn.setOnClickListener(v -> {
            proOpen = !proOpen;
            proContainer.setVisibility(proOpen ? View.VISIBLE : View.GONE);
            proHeaderBtn.setText(proOpen
                ? t("▾ Pro mode · Focus & Exposure", "▾ Pro mód · Fókusz és expozíció")
                : t("▸ Pro mode · Focus & Exposure", "▸ Pro mód · Fókusz és expozíció"));
        });
        panel.addView(proHeaderBtn, new LinearLayout.LayoutParams(-1, dp(38)));
        gap(panel, 6);

        proContainer = new LinearLayout(this);
        proContainer.setOrientation(LinearLayout.VERTICAL);
        proContainer.setPadding(dp(10), dp(10), dp(10), dp(10));
        proContainer.setBackground(box(BG, 8, BORDER));
        proContainer.setVisibility(View.GONE);

        LinearLayout proActions = new LinearLayout(this);
        proActions.setOrientation(LinearLayout.HORIZONTAL);
        lockAllBtn = button(t("Lock all", "Mindet rögzít"), true);
        lockAllBtn.setOnClickListener(v -> command("/control", obj("lockAll", true)));
        resetAutoBtn = button(t("Reset Auto", "Vissza Auto"), false);
        resetAutoBtn.setOnClickListener(v -> command("/control", obj("lockAll", false)));
        LinearLayout.LayoutParams pa1 = new LinearLayout.LayoutParams(0, dp(36), 1);
        pa1.rightMargin = dp(4);
        LinearLayout.LayoutParams pa2 = new LinearLayout.LayoutParams(0, dp(36), 1);
        pa2.leftMargin = dp(4);
        proActions.addView(lockAllBtn, pa1);
        proActions.addView(resetAutoBtn, pa2);
        proContainer.addView(proActions, new LinearLayout.LayoutParams(-1, -2));
        gap(proContainer, 6);

        proReadout = text("", 11, MUTED);
        proContainer.addView(proReadout);
        gap(proContainer, 8);

        focusDistValue = text(t("Manual focus · Auto", "Manuális fókusz · Auto"), 12, TEXT);
        proContainer.addView(focusDistValue);
        focusSeek = new SeekBar(this);
        focusSeek.setMax(1000);
        focusSeek.setProgressTintList(ColorStateList.valueOf(ACCENT));
        proContainer.addView(focusSeek);
        focusSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar b) {
                draggingFocus = true;
                ui.removeCallbacks(peakingLoop);
                ui.post(peakingLoop);
            }
            public void onProgressChanged(SeekBar b, int p, boolean user) {
                if (!user) return;
                double d = focusDiopters(p);
                focusDistValue.setText(t("Manual focus · ", "Manuális fókusz · ") + formatFocusDistance(d));
                long now = SystemClock.uptimeMillis();
                if (now - lastLiveControlMs >= 60) {
                    lastLiveControlMs = now;
                    liveControl(obj("focusDistance", d));
                }
            }
            public void onStopTrackingTouch(SeekBar b) {
                draggingFocus = false;
                command("/control", obj("focusDistance", focusDiopters(b.getProgress())));
            }
        });
        gap(proContainer, 4);

        focusPeakingSwitch = makeSwitch(proContainer, t("Focus peaking (green dots)", "Fókusz-kiemelés (zöld pontok)"), on -> {
            focusPeakingEnabled = on;
            ui.removeCallbacks(peakingLoop);
            if (on) ui.post(peakingLoop);
            else if (peakingOverlay != null) { peakingOverlay.setVisibility(View.GONE); peakingOverlay.setImageBitmap(null); }
        });
        focusPeakingSwitch.setChecked(true);
        gap(proContainer, 4);

        aeLockSwitch = makeSwitch(proContainer, t("Lock exposure (AE Lock)", "Expozíció rögzítése (AE-zár)"), on -> command("/control", obj("aeLock", on)));
        awbLockSwitch = makeSwitch(proContainer, t("Lock white balance (AWB Lock)", "Fehéregyensúly rögzítése (WB-zár)"), on -> command("/control", obj("awbLock", on)));
        manualExpSwitch = makeSwitch(proContainer, t("Manual ISO & Shutter", "Manuális ISO és zársebesség"), on -> command("/control", obj("manualExposure", on)));
        gap(proContainer, 4);

        isoValue = text("ISO · Auto", 12, TEXT);
        proContainer.addView(isoValue);
        isoSeek = new SeekBar(this);
        isoSeek.setMax(1000);
        isoSeek.setProgressTintList(ColorStateList.valueOf(ACCENT));
        proContainer.addView(isoSeek);
        isoSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar b) { draggingIso = true; }
            public void onProgressChanged(SeekBar b, int p, boolean user) {
                if (!user) return;
                int iso = isoFromProgress(p);
                isoValue.setText("ISO · " + iso);
                long now = SystemClock.uptimeMillis();
                if (now - lastLiveControlMs >= 60) {
                    lastLiveControlMs = now;
                    liveControl(obj("iso", iso));
                }
            }
            public void onStopTrackingTouch(SeekBar b) {
                draggingIso = false;
                command("/control", obj("iso", isoFromProgress(b.getProgress())));
            }
        });
        gap(proContainer, 6);

        label(proContainer, "Shutter speed", "Zársebesség");
        shutterSpinner = new Spinner(this);
        items(shutterSpinner, SHUTTER_LABELS);
        proContainer.addView(shutterSpinner, new LinearLayout.LayoutParams(-1, dp(36)));
        panel.addView(proContainer, new LinearLayout.LayoutParams(-1, -2));
        gap(panel, 10);

        label(panel, "White balance", "Fehéregyensúly");
        whiteBalance = new Spinner(this);
        items(whiteBalance, new String[]{
            t("Auto", "Automatikus"),
            t("Daylight", "Nappali fény"),
            t("Cloudy", "Felhős"),
            t("Warm / Incandescent", "Izzólámpa"),
            t("Fluorescent", "Fénycső")
        });
        panel.addView(whiteBalance, new LinearLayout.LayoutParams(-1, dp(38)));
        gap(panel, 8);

        label(panel, "Rotation", "Elforgatás");
        rotationSpinner = new Spinner(this);
        items(rotationSpinner, new String[]{t("Auto", "Automatikus"), "0°", "90°", "180°", "270°"});
        panel.addView(rotationSpinner, new LinearLayout.LayoutParams(-1, dp(38)));
        gap(panel, 8);

        torch = makeSwitch(panel, t("Torch light", "Vaku / lámpa"), on -> command("/control", obj("torch", on)));
        stabSwitch = makeSwitch(panel, t("Stabilization", "Képstabilizálás"), on -> command("/control", obj("stabilization", on)));
        mirrorSwitch = makeSwitch(panel, t("Mirror image", "Kép tükrözése"), on -> command("/control", obj("mirror", on)));
        phonePreviewSwitch = makeSwitch(panel, t("Phone preview (off = cooler)", "Telefonos előnézet (ki = hűvösebb)"), on -> command("/control", obj("phonePreview", on)));
        gap(panel, 10);

        label(panel, "Microphone", "Mikrofon");
        microphones = new Spinner(this);
        panel.addView(microphones, new LinearLayout.LayoutParams(-1, dp(38)));
        gap(panel, 6);

        audioModeSpinner = new Spinner(this);
        items(audioModeSpinner, new String[]{
            t("Voice (noise reduction)", "Beszéd (zajszűrés)"),
            t("Studio (raw audio)", "Stúdió (nyers hang)")
        });
        panel.addView(audioModeSpinner, new LinearLayout.LayoutParams(-1, dp(36)));
        gap(panel, 6);

        channels = new Spinner(this);
        items(channels, new String[]{t("Mono · 48 kHz (128k)", "Monó · 48 kHz (128k)"), t("Stereo · 48 kHz (192k)", "Sztereó · 48 kHz (192k)")});
        panel.addView(channels, new LinearLayout.LayoutParams(-1, dp(36)));
        gap(panel, 6);

        audioMeter = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        audioMeter.setMax(100);
        audioMeter.setProgressTintList(ColorStateList.valueOf(ACCENT));
        panel.addView(audioMeter, new LinearLayout.LayoutParams(-1, dp(10)));

        audioState = text("", 11, MUTED);
        panel.addView(audioState);
        gap(panel, 10);

        Button refreshBtn = button(t("Refresh cameras & mics", "Kamerák és mikrofonok frissítése"), false);
        refreshBtn.setOnClickListener(v -> refresh());
        panel.addView(refreshBtn, new LinearLayout.LayoutParams(-1, dp(36)));

        bodyLayout.addView(controlsScroll);
        applyOrientationLayout(getResources().getConfiguration().orientation);

        selectListener(cameras, () -> {
            String id = cameraInfo().optString("id");
            if (id.equals(displayedCamera)) return;
            updateModes("");
            if (status.optString("phase").equals("streaming")) startSelected();
        });
        selectListener(modes, () -> {
            if (!modeId().equals(displayedMode) && status.optString("phase").equals("streaming")) startSelected();
        });
        selectListener(bitratePreset, () -> {
            String q = QUALITY_IDS[Math.max(0, Math.min(QUALITY_IDS.length - 1, bitratePreset.getSelectedItemPosition()))];
            if (!q.equals(status.optString("quality", "balanced"))) command("/control", obj("quality", q));
        });
        selectListener(whiteBalance, () -> {
            String wb = WB_IDS[Math.max(0, Math.min(WB_IDS.length - 1, whiteBalance.getSelectedItemPosition()))];
            if (!wb.equals(status.optString("whiteBalance", "auto"))) command("/control", obj("whiteBalance", wb));
        });
        selectListener(rotationSpinner, () -> {
            int r = ROTATION_VALUES[Math.max(0, Math.min(ROTATION_VALUES.length - 1, rotationSpinner.getSelectedItemPosition()))];
            if (r != status.optInt("rotationOverride", -1)) command("/control", obj("rotationOverride", r));
        });
        selectListener(shutterSpinner, () -> {
            if (!status.optString("phase").equals("streaming")) return;
            long ns = SHUTTER_STOPS_NS[Math.max(0, Math.min(SHUTTER_STOPS_NS.length - 1, shutterSpinner.getSelectedItemPosition()))];
            if (ns != status.optLong("shutterNs", 0L) || !status.optBoolean("manualExposure")) {
                command("/control", obj("shutterNs", ns));
            }
        });
        selectListener(microphones, this::changeAudio);
        selectListener(audioModeSpinner, this::changeAudio);
        selectListener(channels, this::changeAudio);

        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) { if (service != null && visible) service.engine.attachPreview(preview); }
            public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) { if (service != null && visible) service.engine.refreshPreviewTransform(); }
            public void onSurfaceTextureUpdated(SurfaceTexture t) {}
            public boolean onSurfaceTextureDestroyed(SurfaceTexture t) { if (service != null) { service.engine.detachPreview(t); return false; } return true; }
        });

        preview.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_UP) {
                v.performClick();
                showFocusRingAt(e.getX(), e.getY());
                Matrix inv = new Matrix();
                float[] p = {e.getX(), e.getY()};
                if (preview.getTransform(null).invert(inv)) inv.mapPoints(p);
                if (p[0] >= 0 && p[1] >= 0 && p[0] <= v.getWidth() && p[1] <= v.getHeight()) {
                    double u = p[0] / v.getWidth(), vv = p[1] / v.getHeight();
                    int sensor = status.optInt("sensorOrientation", 0);
                    double fx = u, fy = vv;
                    if (sensor == 90) { fx = vv; fy = 1.0 - u; }
                    else if (sensor == 180) { fx = 1.0 - u; fy = 1.0 - vv; }
                    else if (sensor == 270) { fx = 1.0 - vv; fy = u; }
                    command("/control", obj("focusX", fx, "focusY", fy));
                }
            }
            return true;
        });
    }

    private Switch makeSwitch(LinearLayout parent, String labelText, java.util.function.Consumer<Boolean> onToggle) {
        Switch sw = new Switch(this);
        sw.setText(labelText);
        sw.setTextColor(TEXT);
        sw.setTextSize(13);
        sw.setPadding(0, dp(4), 0, dp(4));
        sw.setOnCheckedChangeListener((v, on) -> { if (!syncing) onToggle.accept(on); });
        parent.addView(sw, new LinearLayout.LayoutParams(-1, -2));
        return sw;
    }

    private void showFocusRingAt(float x, float y) {
        if (focusRing == null) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) focusRing.getLayoutParams();
        lp.leftMargin = (int) (x - lp.width / 2f);
        lp.topMargin = (int) (y - lp.height / 2f);
        focusRing.setLayoutParams(lp);
        focusRing.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideFocusRing);
        ui.postDelayed(hideFocusRing, 900);
    }

    private void applyOrientationLayout(int orientation) {
        if (bodyLayout == null) return;
        boolean portrait = orientation == Configuration.ORIENTATION_PORTRAIT;
        bodyLayout.setOrientation(portrait ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams pp = portrait
            ? new LinearLayout.LayoutParams(-1, 0, 1f)
            : new LinearLayout.LayoutParams(0, -1, 1f);
        pp.setMargins(0, dp(6), portrait ? 0 : dp(10), portrait ? dp(10) : 0);
        previewFrame.setLayoutParams(pp);

        LinearLayout.LayoutParams sp = portrait
            ? new LinearLayout.LayoutParams(-1, 0, 1.05f)
            : new LinearLayout.LayoutParams(dp(276), -1);
        if (!portrait) sp.topMargin = dp(6);
        controlsScroll.setLayoutParams(sp);
    }

    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyOrientationLayout(newConfig.orientation);
        if (service != null && service.engine != null) service.engine.refreshPreviewTransform();
    }

    public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        buildCameraUi();
        buildSetupUi();
        root.addView(cameraContainer, new FrameLayout.LayoutParams(-1, -1));
        root.addView(setupContainer, new FrameLayout.LayoutParams(-1, -1));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            @SuppressWarnings("deprecation")
            int l = insets.getSystemWindowInsetLeft(), top = insets.getSystemWindowInsetTop(),
                r = insets.getSystemWindowInsetRight(), b = insets.getSystemWindowInsetBottom();
            v.setPadding(l, top, r, b);
            return insets;
        });
        setContentView(root);

        boolean setupDone = getSharedPreferences("ui", 0).getBoolean("setupDone", false);
        boolean needsSetup = !setupDone || !hasCameraPerm();
        showSetup(needsSetup);
    }

    private JSONObject obj(Object... pairs) {
        JSONObject o = new JSONObject();
        try { for (int i = 0; i < pairs.length; i += 2) o.put((String) pairs[i], pairs[i + 1]); } catch (Exception ignored) {}
        return o;
    }

    private JSONObject cameraInfo() {
        JSONObject c = catalog.optJSONObject(cameras.getSelectedItemPosition());
        return c == null ? new JSONObject() : c;
    }

    private String modeId() {
        JSONArray list = cameraInfo().optJSONArray("modes");
        JSONObject m = list == null ? null : list.optJSONObject(modes.getSelectedItemPosition());
        return m == null ? "" : m.optString("id");
    }

    private double zoomRatio(int p) {
        JSONObject c = cameraInfo();
        return c.optDouble("minZoom", 1) + (c.optDouble("maxZoom", 1) - c.optDouble("minZoom", 1)) * p / 1000;
    }

    private double focusDiopters(int p) {
        double maxD = cameraInfo().optDouble("minFocusDistance", 0);
        return maxD * p / 1000.0;
    }

    private int isoFromProgress(int p) {
        JSONObject c = cameraInfo();
        int lo = Math.max(25, c.optInt("isoMin", 50));
        int hi = Math.max(lo, Math.min(6400, c.optInt("isoMax", 3200)));
        return lo + Math.round((hi - lo) * p / 1000f);
    }

    private String formatFocusDistance(double diopters) {
        if (diopters <= 0.05) return "∞";
        JSONObject c = cameraInfo();
        boolean calibrated = c.optBoolean("focusCalibrated", true);
        if (!calibrated) {
            double maxD = c.optDouble("minFocusDistance", 10.0);
            int pct = maxD > 0 ? (int) Math.round(Math.max(0, Math.min(1, diopters / maxD)) * 100) : 0;
            return String.format(Locale.ROOT, "%d%% (%.1f)", pct, diopters);
        }
        double cm = 100.0 / diopters;
        if (cm >= 100) return String.format(Locale.ROOT, "%.2f D · ~%.1f m", diopters, cm / 100.0);
        return String.format(Locale.ROOT, "%.2f D · ~%.0f cm", diopters, cm);
    }

    private String formatShutter(long ns) {
        if (ns <= 0) return "Auto";
        long denom = Math.round(1_000_000_000.0 / ns);
        return denom >= 1 ? ("1/" + denom + " s") : String.format(Locale.ROOT, "%.2f s", ns / 1e9);
    }

    private void liveControl(JSONObject body) {
        if (service == null) return;
        worker.execute(() -> {
            try { service.call("/control", body); } catch (Exception ignored) {}
        });
    }

    private void updateModes(String wanted) {
        JSONArray list = cameraInfo().optJSONArray("modes");
        if (list == null) list = new JSONArray();
        String[] labels = new String[list.length()];
        int selected = 0;
        for (int i = 0; i < labels.length; i++) {
            labels[i] = list.optJSONObject(i).optString("label");
            if (list.optJSONObject(i).optString("id").equals(wanted)) selected = i;
        }
        boolean was = syncing;
        syncing = true;
        items(modes, labels);
        modes.setSelection(selected);
        syncing = was;
    }

    private void startSelected() {
        if (modeId().isEmpty()) { toast(t("No supported mode.", "Nincs támogatott mód.")); return; }
        command("/start", obj("cameraId", cameraInfo().optString("id"), "mode", modeId()));
    }

    private void changeAudio() {
        JSONObject d = inputs.optJSONObject(microphones.getSelectedItemPosition());
        if (d == null) return;
        String id = d.optString("id");
        int count = channels.getSelectedItemPosition() + 1;
        String mode = AUDIO_MODE_IDS[Math.max(0, Math.min(AUDIO_MODE_IDS.length - 1, audioModeSpinner.getSelectedItemPosition()))];
        if (id.equals(status.optString("audioDevice", "off"))
            && count == status.optInt("audioChannels", 1)
            && mode.equals(status.optString("audioMode", "voice"))) return;
        command("/audio", obj("device", id, "channels", count, "mode", mode));
    }

    private void command(String path, JSONObject body) {
        if (service == null || busy) return;
        busy = true;
        worker.execute(() -> {
            try {
                service.call(path, body);
                JSONObject next = service.call("/status", new JSONObject());
                ui.post(() -> { busy = false; applyStatus(next); });
            } catch (Exception e) {
                ui.post(() -> { busy = false; toast(e.getMessage()); });
            }
        });
    }

    private void refresh() {
        if (service == null || busy) return;
        busy = true;
        worker.execute(() -> {
            try {
                JSONArray c = service.call("/cameras", new JSONObject()).getJSONArray("cameras");
                JSONArray a = service.call("/audio-inputs", new JSONObject()).getJSONArray("devices");
                JSONObject s = service.call("/status", new JSONObject());
                ui.post(() -> {
                    syncing = true;
                    catalog = c;
                    inputs = a;
                    String[] labels = new String[c.length()];
                    for (int i = 0; i < labels.length; i++) labels[i] = c.optJSONObject(i).optString("label");
                    items(cameras, labels);
                    labels = new String[a.length()];
                    for (int i = 0; i < labels.length; i++) {
                        labels[i] = a.optJSONObject(i).optString("label")
                            .replace("Off", t("Off", "Kikapcsolva"))
                            .replace("System default microphone", t("System default microphone", "Alapértelmezett mikrofon"));
                    }
                    items(microphones, labels);
                    updateModes(s.optString("mode"));
                    syncing = false;
                    loaded = true;
                    busy = false;
                    displayedCamera = "";
                    displayedMode = "";
                    applyStatus(s);
                });
            } catch (Exception e) {
                ui.post(() -> { busy = false; toast(e.getMessage()); });
            }
        });
    }

    private void applyStatus(JSONObject s) {
        if (!visible || busy) return;
        status = s;

        // If PC connects while user is finishing setup, jump cleanly into camera view!
        if (setupVisible && s.optBoolean("pcConnected") && hasCameraPerm()) {
            toast(t("PC connected!", "PC csatlakozva!"));
            finishSetup();
        }

        syncing = true;
        boolean live = s.optString("phase").equals("streaming");
        boolean starting = s.optString("phase").equals("starting");
        String id = s.optString("cameraId"), mode = s.optString("mode");
        if ((live || starting) && (!id.equals(displayedCamera) || !mode.equals(displayedMode))) {
            for (int i = 0; i < catalog.length(); i++) {
                if (catalog.optJSONObject(i).optString("id").equals(id)) cameras.setSelection(i);
            }
            updateModes(mode);
            displayedCamera = id;
            displayedMode = mode;
        }
        JSONObject c = cameraInfo();
        double min = c.optDouble("minZoom", 1), max = c.optDouble("maxZoom", 1), ratio = s.optDouble("zoom", 1);
        if (!draggingZoom) {
            zoom.setProgress(max > min ? (int) ((ratio - min) / (max - min) * 1000) : 0);
            zoomValue.setText(String.format(Locale.ROOT, "Zoom · %.2f×", ratio));
        }
        int emin = c.optInt("exposureMin"), emax = c.optInt("exposureMax");
        exposure.setMax(emax - emin);
        if (!draggingExposure) {
            exposure.setProgress(s.optInt("exposure") - emin);
            exposureValue.setText(t("Exposure · ", "Expozíció · ") + s.optInt("exposure"));
        }

        // Sync new controls
        String q = s.optString("quality", "balanced");
        for (int i = 0; i < QUALITY_IDS.length; i++) if (QUALITY_IDS[i].equals(q)) bitratePreset.setSelection(i);
        String wb = s.optString("whiteBalance", "auto");
        for (int i = 0; i < WB_IDS.length; i++) if (WB_IDS[i].equals(wb)) whiteBalance.setSelection(i);
        int rot = s.optInt("rotationOverride", -1);
        for (int i = 0; i < ROTATION_VALUES.length; i++) if (ROTATION_VALUES[i] == rot) rotationSpinner.setSelection(i);
        if (rotateBtn != null) rotateBtn.setText(rot < 0 ? "↻ Auto" : ("↻ " + rot + "°"));

        torch.setChecked(s.optBoolean("torch"));
        torch.setEnabled(live && c.optBoolean("torch"));
        stabSwitch.setChecked(s.optBoolean("stabilization", true));
        stabSwitch.setEnabled(c.optBoolean("stabilization", false));
        mirrorSwitch.setChecked(s.optBoolean("mirror", false));
        phonePreviewSwitch.setChecked(s.optBoolean("phonePreviewEnabled", true));

        zoom.setEnabled(live && max > min);
        exposure.setEnabled(live && emax > emin);
        autofocus.setEnabled(live && c.optBoolean("focus"));
        autofocus.setText(s.optBoolean("manualFocus")
            ? t("Manual focus · tap for Auto", "Manuális fókusz · vissza Auto")
            : s.optBoolean("autofocus", true)
                ? t("Autofocus · Auto", "Autofókusz · Auto")
                : t("Focus locked · tap for Auto", "Fókusz rögzítve · vissza Auto"));

        // Sync Pro camera controls
        boolean hasMf = c.optBoolean("manualFocus");
        double maxFocusD = c.optDouble("minFocusDistance", 0);
        boolean mfOn = s.optBoolean("manualFocus");
        double curFocusD = s.optDouble("focusDistance", 0);
        focusSeek.setEnabled(live && hasMf && maxFocusD > 0);
        focusPeakingSwitch.setEnabled(live);
        focusPeakingSwitch.setChecked(focusPeakingEnabled);
        if (live && focusPeakingEnabled && (draggingFocus || mfOn)) {
            ui.removeCallbacks(peakingLoop);
            ui.post(peakingLoop);
        } else if (peakingOverlay != null && peakingOverlay.getVisibility() != View.GONE) {
            ui.removeCallbacks(peakingLoop);
            peakingOverlay.setVisibility(View.GONE);
            peakingOverlay.setImageBitmap(null);
        }
        if (!draggingFocus) {
            focusSeek.setProgress(maxFocusD > 0 ? (int) Math.round(Math.max(0, Math.min(1, curFocusD / maxFocusD)) * 1000) : 0);
            focusDistValue.setText((mfOn ? t("Manual focus · ", "Manuális fókusz · ") : t("Focus (Auto) · ", "Fókusz (Auto) · ")) + formatFocusDistance(curFocusD));
        }

        boolean hasMe = c.optBoolean("manualExposure");
        boolean meOn = s.optBoolean("manualExposure");
        int curIso = s.optInt("iso", 0);
        long curShutter = s.optLong("shutterNs", 0L);
        aeLockSwitch.setEnabled(live && c.optBoolean("aeLockSupported") && !meOn);
        aeLockSwitch.setChecked(s.optBoolean("aeLock"));
        awbLockSwitch.setEnabled(live && c.optBoolean("awbLockSupported"));
        awbLockSwitch.setChecked(s.optBoolean("awbLock"));
        manualExpSwitch.setEnabled(live && hasMe);
        manualExpSwitch.setChecked(meOn);
        isoSeek.setEnabled(live && hasMe);
        shutterSpinner.setEnabled(live && hasMe);
        lockAllBtn.setEnabled(live);
        resetAutoBtn.setEnabled(live);
        if (!draggingIso) {
            int lo = Math.max(25, c.optInt("isoMin", 50));
            int hi = Math.max(lo + 1, Math.min(6400, c.optInt("isoMax", 3200)));
            int prog = curIso > 0 ? (int) Math.round(Math.max(0, Math.min(1, (curIso - lo) / (double) (hi - lo))) * 1000) : 0;
            isoSeek.setProgress(prog);
            isoValue.setText("ISO · " + (curIso > 0 ? curIso : "Auto") + (meOn ? "" : " (Auto)"));
        }
        if (curShutter > 0) {
            int bestIdx = 0;
            long bestDiff = Long.MAX_VALUE;
            for (int i = 0; i < SHUTTER_STOPS_NS.length; i++) {
                long d = Math.abs(SHUTTER_STOPS_NS[i] - curShutter);
                if (d < bestDiff) { bestDiff = d; bestIdx = i; }
            }
            shutterSpinner.setSelection(bestIdx);
        }
        proReadout.setText(live
            ? String.format(Locale.ROOT, "%s · ISO %s · %s", mfOn ? "MF" : "AF", curIso > 0 ? String.valueOf(curIso) : "—", formatShutter(curShutter))
            : t("Start video to adjust focus, ISO and shutter.", "Indítsd el a videót a fókusz, ISO és zársebesség állításához."));

        String aid = s.optString("audioDevice", "off");
        for (int i = 0; i < inputs.length(); i++) if (inputs.optJSONObject(i).optString("id").equals(aid)) microphones.setSelection(i);
        channels.setSelection(Math.max(0, Math.min(1, s.optInt("audioChannels", 1) - 1)));
        String amode = s.optString("audioMode", "voice");
        audioModeSpinner.setSelection("studio".equals(amode) ? 1 : 0);

        JSONObject audio = s.optJSONObject("audio");
        int levelPct = audio == null ? 0 : (int) Math.round(audio.optDouble("level", 0) * 100);
        audioMeter.setProgress(levelPct);
        audioMeter.setProgressTintList(ColorStateList.valueOf(levelPct > 88 ? DANGER : levelPct > 65 ? WARN : ACCENT));
        audioState.setText(audio == null ? "" : audio.optString("error").isEmpty() ? audio.optString("routed") : audio.optString("error"));

        int battPct = s.optInt("batteryPct", -1);
        double tempC = s.optDouble("batteryTempC", 0);
        if (battPct >= 0) {
            batteryText.setText(String.format(Locale.ROOT, "%s%d%% · %.0f°C", s.optBoolean("charging") ? "⚡" : "", battPct, tempC));
            batteryText.setTextColor(tempC >= 43 ? DANGER : battPct <= 15 ? WARN : MUTED);
        }

        start.setEnabled(loaded && !starting);
        start.setText(starting ? t("Starting…", "Indítás…") : live ? t("Stop video", "Adás leállítása") : t("Start video", "Élőkép indítása"));
        start.setBackground(box(live ? 0xff3b2323 : ACCENT, 8, live ? DANGER : 0));
        start.setTextColor(live ? 0xfffecaca : ACCENT_DARK);

        cameras.setEnabled(!starting);
        modes.setEnabled(!starting);
        previewNote.setVisibility(live && s.optBoolean("phonePreview") ? View.GONE : View.VISIBLE);
        previewNote.setText(live
            ? t("Streaming · phone preview off (cooler & lower battery use)", "Élő adás · telefonos előnézet kikapcsolva (hűvösebb, kevesebb akku)")
            : s.optBoolean("pcConnected")
                ? t("PC connected · start video from your PC or tap Start video", "PC csatlakozva · indítsd a videót a PC-ről vagy itt")
                : t("Ready. Connect from DroidVideo on your PC, or tap Start video.", "Kész. Csatlakozz a PC-s DroidVideo appból, vagy indítsd itt a videót."));
        state.setText(!s.optString("error").isEmpty() ? s.optString("error")
            : live ? String.format(Locale.ROOT, "● LIVE · %s · %.1f fps", mode, s.optDouble("measuredFps"))
            : s.optBoolean("pcConnected") ? t("● PC connected", "● PC csatlakozva")
            : t("Ready (USB / Wi-Fi)", "Kész (USB / Wi-Fi)"));
        wifiBtn.setText(s.optBoolean("wifiEnabled") ? "Wi-Fi ●" : "Wi-Fi");
        syncing = false;
    }

    private void wifiDialog() {
        if (service == null) return;
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(20), dp(14), dp(20), dp(14));

        Switch toggle = new Switch(this);
        toggle.setText(t("Enable Wi-Fi camera", "Wi-Fi kamera bekapcsolása"));
        p.addView(toggle);
        gap(p, 6);

        TextView hint = text(t("Connect both devices to the same Wi-Fi (or connect your PC to this phone's Mobile Hotspot), then enter this 6-digit code on your PC:", "Csatlakozz ugyanarra a Wi-Fi-re (vagy a PC-vel a telefon Mobil hotspotjára), majd írd be ezt a 6 jegyű kódot a PC-n:"), 12, MUTED);
        p.addView(hint);
        gap(p, 8);

        TextView bigPin = text("", 34, ACCENT);
        bigPin.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        bigPin.setGravity(Gravity.CENTER);
        bigPin.setPadding(dp(8), dp(10), dp(8), dp(6));
        bigPin.setBackground(box(BG, 10, BORDER));
        p.addView(bigPin, new LinearLayout.LayoutParams(-1, -2));
        gap(p, 6);

        TextView ipInfo = text("", 12, MUTED);
        ipInfo.setGravity(Gravity.CENTER);
        p.addView(ipInfo);
        gap(p, 10);

        Button copy = button(t("Copy full pairing link (optional)", "Teljes link másolása (opcionális)"), false);
        p.addView(copy);

        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle(t("Wi-Fi connection", "Wi-Fi kapcsolat"))
            .setView(p)
            .setPositiveButton(t("Done", "Kész"), null)
            .create();
        dialog.show();

        final String[] currentLink = {""};
        copy.setOnClickListener(v -> {
            if (!currentLink[0].isEmpty()) {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("DroidVideo", currentLink[0]));
                toast(t("Pairing link copied.", "Párosítási link másolva."));
            }
        });

        worker.execute(() -> {
            try {
                JSONObject n = service.networkInfo();
                ui.post(() -> {
                    boolean on = n.optBoolean("enabled");
                    toggle.setChecked(on);
                    bigPin.setText(on ? n.optString("formattedPin") : "— — —");
                    ipInfo.setText(n.optString("address").isEmpty() ? t("Connect to Wi-Fi or turn on Hotspot", "Csatlakozz Wi-Fi-re vagy kapcsold be a Hotspotot") : "IP: " + n.optString("address"));
                    currentLink[0] = n.optString("pairingUrl");
                    copy.setEnabled(on && !currentLink[0].isEmpty());
                    toggle.setOnCheckedChangeListener((v, checked) -> {
                        toggle.setEnabled(false);
                        worker.execute(() -> {
                            try {
                                JSONObject res = service.setWifi(checked);
                                ui.post(() -> {
                                    boolean active = res.optBoolean("enabled");
                                    bigPin.setText(active ? res.optString("formattedPin") : "— — —");
                                    ipInfo.setText("IP: " + res.optString("address"));
                                    currentLink[0] = res.optString("pairingUrl");
                                    copy.setEnabled(active && !currentLink[0].isEmpty());
                                    toggle.setEnabled(true);
                                });
                            } catch (Exception e) {
                                ui.post(() -> { toast(e.getMessage()); dialog.dismiss(); });
                            }
                        });
                    });
                });
            } catch (Exception e) {
                ui.post(() -> toast(e.getMessage()));
            }
        });
    }

    private void darken() {
        if (!status.optString("phase").equals("streaming")) {
            toast(t("Start the video first.", "Először indítsd el a videót."));
            return;
        }
        TextView cover = text(t("Hold screen to wake\n(Power button turns display off)", "Tartsd nyomva a visszatéréshez\n(Bekapcsológomb: kijelző kikapcsolása)"), 13, 0xff555555);
        cover.setGravity(Gravity.CENTER);
        cover.setBackgroundColor(Color.BLACK);
        root.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        WindowManager.LayoutParams params = getWindow().getAttributes();
        params.screenBrightness = 0;
        getWindow().setAttributes(params);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cover.setOnLongClickListener(v -> {
            root.removeView(cover);
            WindowManager.LayoutParams restore = getWindow().getAttributes();
            restore.screenBrightness = -1;
            getWindow().setAttributes(restore);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            return true;
        });
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private void ensureService() {
        if (bound || !hasCameraPerm()) return;
        Intent i = new Intent(this, CameraService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
        bound = bindService(i, connection, Context.BIND_AUTO_CREATE);
    }

    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (visible) {
            ensureService();
            if (service != null) service.promoteMicrophone();
            refreshSetupUi();
        }
    }

    protected void onResume() {
        super.onResume();
        refreshSetupUi();
    }

    protected void onStart() {
        super.onStart();
        visible = true;
        ensureService();
        if (service != null && preview.isAvailable()) service.engine.attachPreview(preview);
        ui.removeCallbacks(poll);
        ui.post(poll);
    }

    protected void onStop() {
        visible = false;
        ui.removeCallbacks(poll);
        ui.removeCallbacks(peakingLoop);
        if (peakingOverlay != null) { peakingOverlay.setVisibility(View.GONE); peakingOverlay.setImageBitmap(null); }
        CameraService current = service;
        if (current != null) {
            if (current.engine != null) current.engine.detachPreview(null);
            boolean shouldExit = !current.isStreaming() && (isFinishing() || !current.isWifiEnabled());
            if (shouldExit) {
                current.setQuitListener(null);
                if (bound) { try { unbindService(connection); } catch (Exception ignored) {} bound = false; }
                service = null;
                loaded = false;
                current.shutdownNow();
            }
        }
        super.onStop();
    }

    protected void onDestroy() {
        if (service != null) service.setQuitListener(null);
        if (bound) { try { unbindService(connection); } catch (Exception ignored) {} bound = false; }
        worker.shutdownNow();
        peakingWorker.shutdownNow();
        super.onDestroy();
    }
}
