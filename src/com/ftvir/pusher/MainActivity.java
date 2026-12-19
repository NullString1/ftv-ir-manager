package com.ftvir.pusher;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String TAG = "FTVIR";
    private static final String PREFS = "ftvir_prefs";
    private static final String KEY_HISTORY = "history_json";
    private static final String KEY_REMOTE_ADDR = "remote_addr";
    private static final String KEY_MACROS = "power_macros_json";
    private static final int REQ_BT_CONNECT = 1001;
    private static final int MAX_HTTP_BYTES = 2 * 1024 * 1024;
    private static final int MAX_LOG_LINES = 200;
    private static final int[] MACRO_DELAYS_MS = {3000, 5000, 7000, 10000};
    private static final String[] MACRO_INPUTS = {"Input", "HDMI1", "HDMI2", "HDMI3", "HDMI4"};
    private static final String[] CORE_BUTTONS = {"Power", "VolumeUp", "VolumeDown", "Mute"};

    private static final UUID KEYMAP_SVC = UUID.fromString("fe151500-5e8d-11e6-8b77-86f30ca893d3");
    private static final UUID MAPPING    = UUID.fromString("fe151501-5e8d-11e6-8b77-86f30ca893d3");
    private static final UUID CONTROL    = UUID.fromString("fe151502-5e8d-11e6-8b77-86f30ca893d3");
    private static final UUID BLAST      = UUID.fromString("fe151503-5e8d-11e6-8b77-86f30ca893d3");
    private static final UUID OTA_SVC    = UUID.fromString("cfbfa000-762c-4912-a043-20e3ecde0a2d");
    private static final UUID VENDOR_CMD = UUID.fromString("cfbfa004-762c-4912-a043-20e3ecde0a2d");

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExec = Executors.newSingleThreadExecutor();
    private final Map<String, JSONObject> catalog = new LinkedHashMap<>();
    private final ArrayDeque<String> logLines = new ArrayDeque<>();

    private TextView statusText;
    private TextView profilesHeader;
    private TextView logText;
    private Button btnConnect;
    private LinearLayout historyContainer;
    private LinearLayout profilesContainer;

    // All GATT state and queues are strictly confined to the main thread.
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic cMapping, cControl, cBlast, cVendor;
    private boolean gattReady = false;
    private boolean connecting = false;
    private volatile boolean sawMtu = false;
    private boolean discoveryStarted = false;
    private int chunkSize = 20;
    private final Queue<Runnable> opQueue = new ArrayDeque<>();
    private boolean opInFlight = false;
    private final List<Runnable> onConnectedActions = new ArrayList<>();
    private Runnable pendingAfterPermission = null;

    private static final class GattJob {
        final String op; // "push" | "blast" | "inventory"
        final JSONObject profile;
        final String button;
        int blastPollCount = 0;

        GattJob(String op, JSONObject profile, String button) {
            this.op = op;
            this.profile = profile;
            this.button = button;
        }
    }

    private GattJob activeJob = null;
    private boolean httpBusy = false;
    private String[] cachedBrands = null;
    private String lastFocusedId = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        loadCatalog();
        renderHistory();
        renderProfiles();
        btnConnect.requestFocus();
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacksAndMessages(null);
        closeGatt();
        ioExec.shutdownNow();
    }

    private boolean hasBtConnect() {
        return Build.VERSION.SDK_INT < 31 ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void withBtPermission(Runnable action) {
        if (hasBtConnect()) {
            action.run();
            return;
        }
        pendingAfterPermission = action;
        requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_BT_CONNECT);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BT_CONNECT) {
            Runnable r = pendingAfterPermission;
            pendingAfterPermission = null;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (r != null) r.run();
            } else {
                setStatus("Bluetooth permission denied", "#FC8181");
                log("ERROR: BLUETOOTH_CONNECT denied");
            }
        }
    }

    private void loadCatalog() {
        catalog.clear();
        try {
            byte[] raw = readAsset("catalog.json");
            JSONArray arr = new JSONArray(new String(raw, StandardCharsets.UTF_8));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = arr.getJSONObject(i);
                if (validateProfile(p, false)) {
                    catalog.put(p.getString("id"), p);
                }
            }
            File savedDir = new File(getFilesDir(), "saved_profiles");
            if (savedDir.isDirectory()) {
                File[] files = savedDir.listFiles();
                if (files != null) {
                    Arrays.sort(files, Comparator.comparing(File::getName));
                    for (File f : files) {
                        if (!f.getName().endsWith(".json")) continue;
                        try {
                            JSONObject p = new JSONObject(new String(readFile(f), StandardCharsets.UTF_8));
                            if (validateProfile(p, true)) {
                                catalog.put(p.getString("id"), p);
                            } else {
                                log("Skipping invalid saved profile: " + f.getName());
                            }
                        } catch (Exception e) {
                            log("Skipping corrupt saved profile " + f.getName() + ": " + e.getMessage());
                        }
                    }
                }
            }
            log("Loaded " + catalog.size() + " IR profiles");
        } catch (Exception e) {
            log("ERROR loading catalog.json: " + e.getMessage());
        }
    }

    private boolean validateProfile(JSONObject p, boolean isLocal) {
        String id = p.optString("id", "");
        String uuidStr = p.optString("uuid", "");
        String bin = p.optString("bin", "");
        if (id.isEmpty() || uuidStr.isEmpty() || bin.isEmpty()) return false;
        try {
            UUID.fromString(uuidStr);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (isLocal) {
            File binFile = resolveLocalBin(bin);
            return binFile.isFile();
        }
        return true;
    }

    private File resolveLocalBin(String binRef) {
        File savedDir = new File(getFilesDir(), "saved_profiles");
        File f = new File(binRef);
        if (f.isAbsolute()) return f;
        return new File(savedDir, binRef);
    }

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.parseColor("#0F1115"));
        sv.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(42), dp(28), dp(42), dp(32));

        TextView title = new TextView(this);
        title.setText("Fire TV Remote IR Manager");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(null, Typeface.BOLD);
        root.addView(title);

        statusText = new TextView(this);
        statusText.setText("Remote: Not connected");
        statusText.setTextColor(Color.parseColor("#A0AEC0"));
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        statusText.setPadding(0, dp(4), 0, dp(12));
        root.addView(statusText);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setPadding(0, 0, 0, dp(14));

        btnConnect = makeButton("Reconnect", "#2D3748", "#3B82F6");
        btnConnect.setOnClickListener(v -> ensureConnected(() -> log("Ready.")));
        topRow.addView(btnConnect);

        topRow.addView(space(10));

        Button btnPick = makeButton("Select Remote", "#2D3748", "#3B82F6");
        btnPick.setOnClickListener(v -> openRemotePicker());
        topRow.addView(btnPick);

        topRow.addView(space(10));

        Button btnOnline = makeButton("Online IR DB", "#1E40AF", "#3B82F6");
        btnOnline.setOnClickListener(v -> openOnlineBrandPicker());
        topRow.addView(btnOnline);

        topRow.addView(space(10));

        Button btnInv = makeButton("Inventory", "#2D3748", "#3B82F6");
        btnInv.setOnClickListener(v -> runInventory());
        topRow.addView(btnInv);

        topRow.addView(space(10));

        Button btnClear = makeButton("Clear Log", "#2D3748", "#3B82F6");
        btnClear.setOnClickListener(v -> {
            logLines.clear();
            if (logText != null) logText.setText("");
        });
        topRow.addView(btnClear);

        root.addView(topRow);

        root.addView(makeSectionHeader("Recent / Quick Switch History"));
        historyContainer = new LinearLayout(this);
        historyContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(historyContainer);

        profilesHeader = makeSectionHeader("IR Profiles (0)");
        root.addView(profilesHeader);
        profilesContainer = new LinearLayout(this);
        profilesContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(profilesContainer);

        root.addView(makeSectionHeader("Log"));
        logText = new TextView(this);
        logText.setTextColor(Color.parseColor("#68D391"));
        logText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(Color.parseColor("#171A21"));
        logBg.setCornerRadius(dp(8));
        logText.setBackground(logBg);
        root.addView(logText);

        sv.addView(root);
        setContentView(sv);
    }

    private View space(int dpWidth) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(dpWidth), 1));
        return v;
    }

    private TextView makeSectionHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#63B3ED"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, dp(14), 0, dp(8));
        return tv;
    }

    private StateListDrawable makeSelector(String normalHex, String focusHex, String pressedHex, int radiusDp) {
        StateListDrawable sld = new StateListDrawable();
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(Color.parseColor(pressedHex));
        pressed.setCornerRadius(dp(radiusDp));
        pressed.setStroke(dp(3), Color.parseColor("#90CDF4"));
        sld.addState(new int[]{android.R.attr.state_pressed}, pressed);

        GradientDrawable focused = new GradientDrawable();
        focused.setColor(Color.parseColor(focusHex));
        focused.setCornerRadius(dp(radiusDp));
        focused.setStroke(dp(3), Color.parseColor("#63B3ED"));
        sld.addState(new int[]{android.R.attr.state_focused}, focused);

        GradientDrawable normal = new GradientDrawable();
        normal.setColor(Color.parseColor(normalHex));
        normal.setCornerRadius(dp(radiusDp));
        normal.setStroke(dp(1), Color.parseColor("#2D3748"));
        sld.addState(new int[]{}, normal);
        return sld;
    }

    private Button makeButton(String text, String normalHex, String focusHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        b.setBackground(makeSelector(normalHex, focusHex, "#2563EB", 8));
        b.setFocusable(true);
        return b;
    }

    private View makeProfileRow(final JSONObject p, String subtitle, boolean isHistory) {
        String id = p.optString("id");
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);
        row.setBackground(makeSelector(isHistory ? "#1E293B" : "#1A1E26", "#243447", "#1D4ED8", 10));
        row.setFocusable(true);
        row.setClickable(true);
        row.setTag(id);

        JSONObject macro = getMacro(id);
        String macroBadge = "";
        if (macro != null) {
            macroBadge = "  •  Power→" + macro.optString("input") + " (" + (macro.optInt("delayMs", 5000) / 1000) + "s)";
        }

        TextView t1 = new TextView(this);
        t1.setText(p.optString("name", id));
        t1.setTextColor(Color.WHITE);
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t1.setTypeface(null, Typeface.BOLD);
        row.addView(t1);

        TextView t2 = new TextView(this);
        t2.setText(subtitle + macroBadge);
        t2.setTextColor(Color.parseColor("#A0AEC0"));
        t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t2.setPadding(0, dp(2), 0, 0);
        row.addView(t2);

        row.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) lastFocusedId = id;
        });
        row.setOnClickListener(v -> showProfileDialog(p));
        return row;
    }

    private void showProfileDialog(final JSONObject p) {
        if (isFinishing() || isDestroyed()) return;
        String pid = p.optString("id");
        JSONObject btns = p.optJSONObject("buttons");
        JSONObject macro = getMacro(pid);
        String macroLabel = macro != null
                ? "Power → Input Macro: " + macro.optString("input") + " (" + (macro.optInt("delayMs", 5000) / 1000) + "s)"
                : "Power → Input Macro: Off";

        List<String> opts = new ArrayList<>();
        opts.add("Push Profile to Remote (activate & save)");
        if (btns != null && btns.has("Power") && hasAnyInputButton(btns)) {
            opts.add(macroLabel);
        }
        if (btns != null) {
            for (String b : new String[]{"Power", "VolumeUp", "VolumeDown", "Mute", "Input", "HDMI1", "HDMI2", "HDMI3", "HDMI4"}) {
                if (btns.has(b)) opts.add("Test Blast: " + b);
            }
        }
        if (p.optBoolean("local", false)) {
            opts.add("Delete Saved Profile");
        }
        String[] items = opts.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle(p.optString("name"))
                .setItems(items, (dialog, which) -> {
                    String choice = items[which];
                    if (which == 0) {
                        runPush(p);
                    } else if (choice.startsWith("Power → Input Macro:")) {
                        openMacroInputPicker(p);
                    } else if (choice.startsWith("Test Blast: ")) {
                        runBlast(p, choice.substring("Test Blast: ".length()));
                    } else if ("Delete Saved Profile".equals(choice)) {
                        deleteSavedProfile(p);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private boolean hasAnyInputButton(JSONObject btns) {
        for (String k : MACRO_INPUTS) {
            if (btns.has(k)) return true;
        }
        return false;
    }

    private void openMacroInputPicker(final JSONObject p) {
        JSONObject btns = p.optJSONObject("buttons");
        if (btns == null) return;
        List<String> choices = new ArrayList<>();
        choices.add("Off (Power only)");
        for (String k : MACRO_INPUTS) {
            if (btns.has(k)) choices.add(k);
        }
        String[] items = choices.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("Switch to input after Power")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        setMacro(p.optString("id"), null, 0);
                        renderHistory();
                        renderProfiles();
                        log("Macro cleared for " + p.optString("name"));
                    } else {
                        openMacroDelayPicker(p, items[which]);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void openMacroDelayPicker(final JSONObject p, final String inputName) {
        String[] labels = new String[MACRO_DELAYS_MS.length];
        for (int i = 0; i < MACRO_DELAYS_MS.length; i++) {
            labels[i] = (MACRO_DELAYS_MS[i] / 1000) + " seconds after Power";
        }
        new AlertDialog.Builder(this)
                .setTitle("Delay before sending " + inputName)
                .setItems(labels, (d, which) -> {
                    int delay = MACRO_DELAYS_MS[which];
                    setMacro(p.optString("id"), inputName, delay);
                    renderHistory();
                    renderProfiles();
                    log("Macro set: Power -> wait " + (delay / 1000) + "s -> " + inputName + " (re-push profile to apply)");
                    setStatus("Macro saved — push profile to apply", "#63B3ED");
                })
                .setNegativeButton("Back", (d, w) -> openMacroInputPicker(p))
                .show();
    }

    private JSONObject getMacro(String profileId) {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        try {
            JSONObject all = new JSONObject(sp.getString(KEY_MACROS, "{}"));
            return all.optJSONObject(profileId);
        } catch (Exception e) {
            return null;
        }
    }

    private void setMacro(String profileId, String inputName, int delayMs) {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        try {
            JSONObject all = new JSONObject(sp.getString(KEY_MACROS, "{}"));
            if (inputName == null) {
                all.remove(profileId);
            } else {
                JSONObject m = new JSONObject();
                m.put("input", inputName);
                m.put("delayMs", delayMs);
                all.put(profileId, m);
            }
            sp.edit().putString(KEY_MACROS, all.toString()).apply();
        } catch (Exception e) {
            log("ERROR saving macro: " + e.getMessage());
        }
    }

    private void deleteSavedProfile(JSONObject p) {
        String id = p.optString("id");
        File bin = resolveLocalBin(p.optString("bin"));
        File meta = new File(new File(getFilesDir(), "saved_profiles"), id + ".json");
        if (bin.exists()) bin.delete();
        if (meta.exists()) meta.delete();
        catalog.remove(id);
        setMacro(id, null, 0);
        removeFromHistory(id);
        renderHistory();
        renderProfiles();
        log("Deleted saved profile: " + p.optString("name"));
    }

    private void renderHistory() {
        historyContainer.removeAllViews();
        JSONArray hist = loadHistory();
        int shown = 0;
        for (int i = 0; i < hist.length(); i++) {
            JSONObject h = hist.optJSONObject(i);
            if (h == null) continue;
            JSONObject p = catalog.get(h.optString("id"));
            if (p == null) continue;
            String sub = "Last pushed: " + h.optString("pushed_at", "") + "  •  " + p.optString("source");
            historyContainer.addView(makeProfileRow(p, sub, true));
            shown++;
        }
        if (shown == 0) {
            TextView empty = new TextView(this);
            empty.setText("No profiles pushed yet.");
            empty.setTextColor(Color.parseColor("#718096"));
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setPadding(0, dp(4), 0, dp(4));
            historyContainer.addView(empty);
        }
    }

    private void renderProfiles() {
        profilesContainer.removeAllViews();
        if (profilesHeader != null) {
            profilesHeader.setText("IR Profiles (" + catalog.size() + ")");
        }
        View toFocus = null;
        for (JSONObject p : catalog.values()) {
            JSONObject btns = p.optJSONObject("buttons");
            int n = btns != null ? btns.length() : 0;
            String sub = p.optString("source") + "  •  " + n + " keys  •  " + p.optInt("size") + " B";
            View row = makeProfileRow(p, sub, false);
            profilesContainer.addView(row);
            if (lastFocusedId != null && lastFocusedId.equals(p.optString("id"))) {
                toFocus = row;
            }
        }
        if (toFocus != null) toFocus.requestFocus();
    }

    private JSONArray loadHistory() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        try {
            return new JSONArray(sp.getString(KEY_HISTORY, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private void recordHistory(JSONObject profile) {
        String id = profile.optString("id");
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date());
        try {
            JSONObject entry = new JSONObject();
            entry.put("id", id);
            entry.put("name", profile.optString("name"));
            entry.put("pushed_at", ts);
            JSONArray old = loadHistory();
            JSONArray next = new JSONArray();
            next.put(entry);
            for (int i = 0; i < old.length() && next.length() < 10; i++) {
                JSONObject o = old.optJSONObject(i);
                if (o == null) continue;
                String oid = o.optString("id");
                if (!id.equals(oid) && catalog.containsKey(oid)) {
                    next.put(o);
                }
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_HISTORY, next.toString()).apply();
            renderHistory();
        } catch (Exception e) {
            log("ERROR saving history: " + e.getMessage());
        }
    }

    private void removeFromHistory(String id) {
        JSONArray old = loadHistory();
        JSONArray next = new JSONArray();
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o != null && !id.equals(o.optString("id"))) {
                next.put(o);
            }
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_HISTORY, next.toString()).apply();
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getStringExtra("action");
        if (action == null || action.isEmpty()) return;
        String pid = intent.getStringExtra("profile");
        if ("inventory".equals(action)) {
            runInventory();
            return;
        }
        if (pid == null || pid.isEmpty()) {
            log("Intent missing 'profile' extra");
            return;
        }
        JSONObject p = catalog.get(pid);
        if (p == null) {
            log("Unknown profile in intent: " + pid);
            return;
        }
        if ("blast".equals(action)) {
            String btn = intent.getStringExtra("button");
            runBlast(p, (btn != null && !btn.isEmpty()) ? btn : "Power");
        } else if ("push".equals(action)) {
            runPush(p);
        }
    }

    private void openRemotePicker() {
        withBtPermission(() -> {
            BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) {
                setStatus("Remote: Bluetooth disabled", "#FC8181");
                return;
            }
            List<BluetoothDevice> list = new ArrayList<>();
            try {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null) list.addAll(bonded);
            } catch (SecurityException se) {
                log("ERROR getBondedDevices: " + se.getMessage());
                return;
            }
            if (list.isEmpty()) {
                setStatus("No bonded Bluetooth devices", "#FC8181");
                return;
            }
            String[] labels = new String[list.size()];
            for (int i = 0; i < list.size(); i++) {
                BluetoothDevice d = list.get(i);
                String name = "unknown";
                try { if (d.getName() != null) name = d.getName(); } catch (SecurityException ignored) {}
                labels[i] = name + " (" + d.getAddress() + ")";
            }
            new AlertDialog.Builder(this)
                    .setTitle("Select Fire TV Remote")
                    .setItems(labels, (d, which) -> {
                        String addr = list.get(which).getAddress();
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_REMOTE_ADDR, addr).apply();
                        log("Selected remote: " + labels[which]);
                        closeGatt();
                        ensureConnected(() -> log("Connected to " + addr));
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        });
    }

    private boolean isJobActive() {
        if (activeJob != null) {
            log("Busy with " + activeJob.op + " — wait for it to finish");
            return true;
        }
        return false;
    }

    private void runInventory() {
        if (isJobActive()) return;
        ensureConnected(() -> {
            if (isJobActive()) return;
            activeJob = new GattJob("inventory", null, null);
            enqueue(() -> readChar(cControl, "CONTROL(inventory)"));
        });
    }

    private void runPush(JSONObject p) {
        if (isJobActive()) return;
        ensureConnected(() -> {
            if (isJobActive()) return;
            byte[] payload;
            try {
                payload = compileProfilePayload(p);
            } catch (Exception e) {
                log("ERROR compiling " + p.optString("name") + ": " + e.getMessage());
                setStatus("Compile error: " + e.getMessage(), "#FC8181");
                return;
            }
            if (payload.length <= 0 || payload.length > 0xFFFF) {
                log("ERROR invalid payload length: " + payload.length);
                return;
            }
            UUID tid;
            try {
                tid = UUID.fromString(p.optString("uuid"));
            } catch (IllegalArgumentException e) {
                log("ERROR invalid UUID for " + p.optString("id"));
                return;
            }
            activeJob = new GattJob("push", p, null);
            JSONObject macro = getMacro(p.optString("id"));
            String mInfo = macro != null ? " [Power->" + macro.optString("input") + "]" : "";
            log("Pushing " + p.optString("name") + mInfo + " (" + payload.length + " B)...");
            setStatus("Pushing " + p.optString("name") + "...", "#F6E05E");

            byte[] start = new byte[22];
            start[0] = 0x02;
            start[1] = 0x01;
            System.arraycopy(uuidBytes(tid), 0, start, 2, 16);
            start[18] = 0x00;
            start[19] = 0x00;
            ByteBuffer.wrap(start, 20, 2).order(ByteOrder.LITTLE_ENDIAN).putShort((short) payload.length);

            enqueue(() -> writeChar(cControl, start, "CONTROL(new_table len=" + payload.length + ")"));
            for (int off = 0; off < payload.length; off += chunkSize) {
                int end = Math.min(off + chunkSize, payload.length);
                byte[] chunk = Arrays.copyOfRange(payload, off, end);
                final int fOff = off;
                enqueue(() -> writeChar(cMapping, chunk, "MAPPING(" + fOff + ".." + end + ")"));
            }
            enqueue(() -> readChar(cMapping, "MAPPING(verify)"));
        });
    }

    private byte[] compileProfilePayload(JSONObject p) throws Exception {
        JSONObject btns = p.optJSONObject("buttons");
        JSONObject macro = getMacro(p.optString("id"));
        if (btns != null && macro != null && btns.has("Power")) {
            String targetInput = macro.optString("input");
            int delayMs = macro.optInt("delayMs", 5000);
            if (btns.has(targetInput)) {
                return buildTableWithMacro(btns, targetInput, delayMs);
            }
        }
        if (p.optBoolean("local", false)) {
            return readFile(resolveLocalBin(p.getString("bin")));
        }
        return readAsset(p.getString("bin"));
    }

    private byte[] buildTableWithMacro(JSONObject btns, String inputName, int delayMs) throws Exception {
        List<byte[]> rows = new ArrayList<>();
        for (String bname : CORE_BUTTONS) {
            if (!btns.has(bname)) continue;
            JSONObject b = btns.getJSONObject(bname);
            if ("Power".equals(bname)) {
                byte[] aPower = buildIrAction(b, delayMs, true);
                byte[] aInput = buildIrAction(btns.getJSONObject(inputName), 0, false);
                int blkLen = aPower.length + aInput.length;
                if (blkLen > 0xFFFF) throw new IllegalArgumentException("Power macro too large: " + blkLen);
                ByteBuffer row = ByteBuffer.allocate(4 + blkLen).order(ByteOrder.LITTLE_ENDIAN);
                row.put((byte) 2); // Power scan_id for 0x0413
                row.put((byte) 2); // action_count = 2
                row.putShort((short) blkLen);
                row.put(aPower);
                row.put(aInput);
                rows.add(row.array());
            } else {
                rows.add(buildSingleRow(b));
            }
        }
        return finalizeTable(rows);
    }

    private byte[] finalizeTable(List<byte[]> rows) throws Exception {
        ByteArrayOutputStream tableOut = new ByteArrayOutputStream();
        tableOut.write(rows.size() & 0xFF);
        for (byte[] r : rows) tableOut.write(r);
        byte[] table = tableOut.toByteArray();
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(table);
        ByteArrayOutputStream full = new ByteArrayOutputStream(table.length + 32);
        full.write(table);
        full.write(digest);
        return full.toByteArray();
    }

    private void runBlast(JSONObject p, String button) {
        if (isJobActive()) return;
        ensureConnected(() -> {
            if (isJobActive()) return;
            JSONObject btns = p.optJSONObject("buttons");
            JSONObject b = btns != null ? btns.optJSONObject(button) : null;
            if (b == null) {
                log("ERROR: profile has no button " + button);
                return;
            }
            if (cBlast == null) {
                log("ERROR: BLAST characteristic not available");
                return;
            }
            byte[] row;
            try {
                row = buildSingleRow(b);
            } catch (Exception e) {
                log("ERROR encoding blast " + button + ": " + e.getMessage());
                return;
            }
            if (row.length <= 0 || row.length > 0xFFFF) {
                log("ERROR invalid blast length: " + row.length);
                return;
            }
            activeJob = new GattJob("blast", p, button);
            UUID tmp = UUID.randomUUID();
            byte[] start = new byte[22];
            start[0] = 0x02;
            start[1] = 0x01;
            System.arraycopy(uuidBytes(tmp), 0, start, 2, 16);
            start[18] = 0x00;
            start[19] = 0x00;
            ByteBuffer.wrap(start, 20, 2).order(ByteOrder.LITTLE_ENDIAN).putShort((short) row.length);

            log("Blasting " + p.optString("name") + " -> " + button + " (" + row.length + " B)");
            setStatus("Blasting " + button + "...", "#F6E05E");
            enqueue(() -> writeChar(cControl, start, "CONTROL(new_blast)"));
            for (int off = 0; off < row.length; off += chunkSize) {
                int end = Math.min(off + chunkSize, row.length);
                byte[] chunk = Arrays.copyOfRange(row, off, end);
                final int fOff = off;
                enqueue(() -> writeChar(cBlast, chunk, "BLAST(" + fOff + ".." + end + ")"));
            }
            enqueue(() -> writeChar(cControl, new byte[]{0x05}, "CONTROL(commit_blast)"));
            enqueue(() -> readChar(cBlast, "BLAST(poll)"));
        });
    }

    private byte[] buildIrAction(JSONObject b, int postDelayOverride, boolean forceOptional) {
        int freq = b.optInt("freq", 38000);
        int duty = b.optInt("duty", 33);
        int postDelay = postDelayOverride >= 0 ? postDelayOverride : b.optInt("post_delay", 0);
        boolean optional = forceOptional || b.optBoolean("optional", false);
        JSONArray arr = b.optJSONArray("vals");
        int n = arr != null ? arr.length() : 0;
        if (n < 2) throw new IllegalArgumentException("IR timing array too short");

        byte[] hdr = ("f[" + freq + "]c[" + duty + "]l[" + n + "][0]r[0]d[" + postDelay + "]t[0]")
                .getBytes(StandardCharsets.US_ASCII);
        int irPayloadLen = hdr.length + 1 + n * 2;
        if (irPayloadLen > 0xFFFF) throw new IllegalArgumentException("IR payload too large: " + irPayloadLen);

        ByteBuffer act = ByteBuffer.allocate(4 + irPayloadLen).order(ByteOrder.LITTLE_ENDIAN);
        act.put((byte) (optional ? 6 : 3));
        act.put((byte) 0);
        act.putShort((short) irPayloadLen);
        act.put(hdr);
        act.put((byte) 0);
        for (int i = 0; i < n; i++) {
            int v = arr.optInt(i, 1);
            if (v < 1 || v > 32767) v = Math.max(1, Math.min(32767, v));
            act.putShort((short) v);
        }
        return act.array();
    }

    private byte[] buildSingleRow(JSONObject b) {
        int scanId = b.optInt("scan", 2);
        byte[] actBytes = buildIrAction(b, -1, false);
        if (actBytes.length > 0xFFFF) throw new IllegalArgumentException("Action block too large");
        ByteBuffer row = ByteBuffer.allocate(4 + actBytes.length).order(ByteOrder.LITTLE_ENDIAN);
        row.put((byte) scanId);
        row.put((byte) 1);
        row.putShort((short) actBytes.length);
        row.put(actBytes);
        return row.array();
    }

    private void ensureConnected(Runnable after) {
        withBtPermission(() -> {
            if (gattReady && gatt != null && cControl != null) {
                after.run();
                return;
            }
            BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) {
                setStatus("Remote: Bluetooth disabled", "#FC8181");
                log("ERROR: Bluetooth adapter unavailable/disabled");
                return;
            }
            String savedAddr = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_REMOTE_ADDR, null);
            BluetoothDevice target = null;
            try {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null) {
                    for (BluetoothDevice d : bonded) {
                        if (savedAddr != null && d.getAddress().equalsIgnoreCase(savedAddr)) {
                            target = d;
                            break;
                        }
                        if (target == null && "AR".equals(d.getName())) {
                            target = d;
                        }
                    }
                    if (target == null && !bonded.isEmpty()) {
                        target = bonded.iterator().next();
                    }
                }
            } catch (SecurityException se) {
                setStatus("Bluetooth permission error", "#FC8181");
                log("ERROR getBondedDevices: " + se.getMessage());
                return;
            }
            if (target == null) {
                setStatus("Remote: No bonded Bluetooth device found", "#FC8181");
                log("ERROR: No bonded Bluetooth device");
                return;
            }

            onConnectedActions.add(after);
            if (connecting) return;

            closeGatt();
            connecting = true;
            setStatus("Remote: Connecting to " + target.getAddress() + "...", "#F6E05E");
            log("Connecting GATT to " + target.getAddress() + "...");
            try {
                BluetoothGatt created = target.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE);
                if (created == null) {
                    connecting = false;
                    onConnectedActions.clear();
                    setStatus("Remote: connectGatt returned null", "#FC8181");
                    return;
                }
                gatt = created;
            } catch (SecurityException se) {
                connecting = false;
                onConnectedActions.clear();
                setStatus("Bluetooth permission error", "#FC8181");
                log("ERROR connectGatt: " + se.getMessage());
            }
        });
    }

    private void closeGatt() {
        mainHandler.removeCallbacksAndMessages(null);
        BluetoothGatt old = gatt;
        gatt = null;
        cMapping = null;
        cControl = null;
        cBlast = null;
        cVendor = null;
        gattReady = false;
        connecting = false;
        sawMtu = false;
        discoveryStarted = false;
        chunkSize = 20;
        opQueue.clear();
        opInFlight = false;
        activeJob = null;
        if (old != null) {
            try { old.disconnect(); } catch (Throwable ignored) {}
            try { old.close(); } catch (Throwable ignored) {}
        }
    }

    private void failActiveJob(String reason) {
        log("JOB FAILED: " + reason);
        setStatus(reason, "#FC8181");
        opQueue.clear();
        opInFlight = false;
        activeJob = null;
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            mainHandler.post(() -> {
                if (g != gatt) return;
                log("GATT state status=" + status + " newState=" + newState);
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (discoveryStarted) return;
                    if (sawMtu) {
                        log("MTU already negotiated; discovering services...");
                        discoveryStarted = true;
                        try {
                            g.discoverServices();
                        } catch (SecurityException se) {
                            closeGatt();
                            log("ERROR discoverServices: " + se.getMessage());
                        }
                        return;
                    }
                    setStatus("Remote: Connected, requesting MTU...", "#F6E05E");
                    try {
                        if (!g.requestMtu(247)) {
                            discoveryStarted = true;
                            g.discoverServices();
                        }
                    } catch (SecurityException se) {
                        closeGatt();
                        log("ERROR requestMtu: " + se.getMessage());
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    closeGatt();
                    onConnectedActions.clear();
                    setStatus("Remote: Disconnected (press a button to wake)", "#FC8181");
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            sawMtu = true;
            mainHandler.post(() -> {
                if (g != gatt) return;
                if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                    chunkSize = Math.min(200, mtu - 3);
                }
                log("MTU=" + mtu + " status=" + status + " chunk=" + chunkSize);
                if (discoveryStarted) {
                    log("(ignoring duplicate onMtuChanged)");
                    return;
                }
                discoveryStarted = true;
                try {
                    g.discoverServices();
                } catch (SecurityException se) {
                    closeGatt();
                    log("ERROR discoverServices: " + se.getMessage());
                }
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            mainHandler.post(() -> {
                if (g != gatt) return;
                connecting = false;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    onConnectedActions.clear();
                    closeGatt();
                    setStatus("Remote: Service discovery failed (" + status + ")", "#FC8181");
                    return;
                }
                BluetoothGattService km = g.getService(KEYMAP_SVC);
                if (km == null) {
                    onConnectedActions.clear();
                    closeGatt();
                    setStatus("Remote: KEYMAP service not found", "#FC8181");
                    log("ERROR: KEYMAP service " + KEYMAP_SVC + " missing");
                    return;
                }
                cMapping = km.getCharacteristic(MAPPING);
                cControl = km.getCharacteristic(CONTROL);
                cBlast   = km.getCharacteristic(BLAST);
                BluetoothGattService ota = g.getService(OTA_SVC);
                cVendor = (ota != null) ? ota.getCharacteristic(VENDOR_CMD) : null;
                gattReady = (cMapping != null && cControl != null);
                if (!gattReady) {
                    onConnectedActions.clear();
                    closeGatt();
                    setStatus("Remote: Missing KEYMAP chars", "#FC8181");
                    return;
                }
                setStatus("Remote: Connected & ready (chunk=" + chunkSize + ")", "#68D391");
                log("KEYMAP ready (blast=" + (cBlast != null) + " vendor=" + (cVendor != null) + ")");

                List<Runnable> todo = new ArrayList<>(onConnectedActions);
                onConnectedActions.clear();
                for (Runnable r : todo) r.run();
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            final UUID uuid = c.getUuid();
            mainHandler.post(() -> {
                if (g != gatt) return;
                log("onWrite " + shortUuid(uuid) + " status=" + status);
                // VENDOR_CMD (0D 01) is optional/best-effort; status=3 is expected on 0x0413.
                if (status != BluetoothGatt.GATT_SUCCESS && !VENDOR_CMD.equals(uuid)) {
                    failActiveJob("GATT write failed (" + shortUuid(uuid) + " status=" + status + ")");
                    return;
                }
                nextOp();
            });
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value, int status) {
            final UUID uuid = c.getUuid();
            final byte[] copy = value != null ? value.clone() : null;
            mainHandler.post(() -> {
                if (g != gatt) return;
                handleRead(uuid, copy, status);
            });
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            final UUID uuid = c.getUuid();
            final byte[] v = c.getValue();
            final byte[] copy = v != null ? v.clone() : null;
            mainHandler.post(() -> {
                if (g != gatt) return;
                handleRead(uuid, copy, status);
            });
        }
    };

    private void handleRead(UUID uuid, byte[] value, int status) {
        String hex = value != null ? toHex(value) : "<null>";
        log("onRead " + shortUuid(uuid) + " status=" + status + " val=" + hex);
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failActiveJob("GATT read failed (" + shortUuid(uuid) + " status=" + status + ")");
            return;
        }
        GattJob job = activeJob;
        if (job == null) {
            nextOp();
            return;
        }
        if ("inventory".equals(job.op) && CONTROL.equals(uuid)) {
            setStatus("Inventory: " + hex, "#68D391");
            activeJob = null;
        } else if ("blast".equals(job.op) && BLAST.equals(uuid)) {
            if (value != null && value.length > 0 && value[0] == 0x02) {
                log("RESULT: BLAST OK (" + job.button + ")");
                setStatus("Blast OK: " + job.profile.optString("name") + " / " + job.button, "#68D391");
                activeJob = null;
            } else if (++job.blastPollCount < 25) {
                mainHandler.postDelayed(() -> enqueue(() -> readChar(cBlast, "BLAST(poll)")), 120);
            } else {
                failActiveJob("Blast timed out");
                return;
            }
        } else if ("push".equals(job.op) && MAPPING.equals(uuid)) {
            if (value != null && value.length > 0 && value[0] == 0x02 && job.profile != null) {
                UUID tid = UUID.fromString(job.profile.optString("uuid"));
                byte[] sw = new byte[18];
                sw[0] = 0x01;
                System.arraycopy(uuidBytes(tid), 0, sw, 1, 16);
                sw[17] = 0x00;
                enqueue(() -> writeChar(cControl, sw, "CONTROL(switch)"));
                if (cVendor != null) {
                    enqueue(() -> writeChar(cVendor, new byte[]{0x0D, 0x01}, "VENDOR(IR_ON)"));
                }
                final JSONObject done = job.profile;
                enqueue(() -> {
                    recordHistory(done);
                    setStatus("Active: " + done.optString("name"), "#68D391");
                    log("RESULT: PUSH COMPLETE -> " + done.optString("name"));
                    activeJob = null;
                    nextOp();
                });
            } else {
                failActiveJob("MAPPING verify failed: " + hex);
                return;
            }
        }
        nextOp();
    }

    private void enqueue(Runnable r) {
        opQueue.add(r);
        if (!opInFlight) nextOp();
    }

    private void nextOp() {
        Runnable r = opQueue.poll();
        if (r == null) {
            opInFlight = false;
            return;
        }
        opInFlight = true;
        mainHandler.post(r);
    }

    @SuppressWarnings("deprecation")
    private void writeChar(BluetoothGattCharacteristic c, byte[] data, String label) {
        if (gatt == null || c == null) {
            failActiveJob("writeChar null: " + label);
            return;
        }
        log("-> write " + label + " (" + data.length + " B)");
        try {
            boolean ok;
            if (Build.VERSION.SDK_INT >= 33) {
                int rc = gatt.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                ok = (rc == BluetoothStatusCodes.SUCCESS);
            } else {
                c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                c.setValue(data);
                ok = gatt.writeCharacteristic(c);
            }
            if (!ok) failActiveJob("writeCharacteristic rejected: " + label);
        } catch (SecurityException se) {
            failActiveJob("writeCharacteristic security error: " + se.getMessage());
        }
    }

    private void readChar(BluetoothGattCharacteristic c, String label) {
        if (gatt == null || c == null) {
            failActiveJob("readChar null: " + label);
            return;
        }
        log("-> read " + label);
        try {
            if (!gatt.readCharacteristic(c)) failActiveJob("readCharacteristic rejected: " + label);
        } catch (SecurityException se) {
            failActiveJob("readCharacteristic security error: " + se.getMessage());
        }
    }

    private void setStatus(String msg, String colorHex) {
        mainHandler.post(() -> {
            if (statusText != null) {
                statusText.setText(msg);
                statusText.setTextColor(Color.parseColor(colorHex));
            }
        });
    }

    private void log(String msg) {
        Log.i(TAG, msg);
        mainHandler.post(() -> {
            logLines.addLast(msg);
            while (logLines.size() > MAX_LOG_LINES) logLines.removeFirst();
            if (logText != null) {
                StringBuilder sb = new StringBuilder();
                for (String l : logLines) sb.append(l).append('\n');
                logText.setText(sb.toString());
            }
        });
    }

    private byte[] readAsset(String name) throws Exception {
        try (InputStream is = getAssets().open(name);
             ByteArrayOutputStream os = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            return os.toByteArray();
        }
    }

    private byte[] readFile(File f) throws Exception {
        try (InputStream is = new FileInputStream(f);
             ByteArrayOutputStream os = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            return os.toByteArray();
        }
    }

    private void writeFileAtomic(File dest, byte[] data) throws Exception {
        File tmp = new File(dest.getParentFile(), dest.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.getFD().sync();
        }
        if (!tmp.renameTo(dest)) {
            tmp.delete();
            throw new RuntimeException("Failed to rename " + tmp.getName());
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static byte[] uuidBytes(UUID u) {
        ByteBuffer bb = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
        bb.putLong(u.getMostSignificantBits());
        bb.putLong(u.getLeastSignificantBits());
        return bb.array();
    }

    private static String shortUuid(UUID u) {
        return u.toString().substring(0, 8);
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    private byte[] httpGet(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("User-Agent", "FTV-IR-Manager/1.1");
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            int code = conn.getResponseCode();
            if (code != 200) {
                String errBody = "";
                InputStream es = conn.getErrorStream();
                if (es != null) {
                    byte[] eb = readCapped(es, 512);
                    errBody = new String(eb, StandardCharsets.UTF_8);
                }
                throw new RuntimeException("HTTP " + code + " " + errBody);
            }
            return readCapped(conn.getInputStream(), MAX_HTTP_BYTES);
        } finally {
            conn.disconnect();
        }
    }

    private byte[] readCapped(InputStream is, int maxBytes) throws Exception {
        try (InputStream in = is; ByteArrayOutputStream os = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) throw new RuntimeException("Response exceeded " + maxBytes + " B");
                os.write(buf, 0, n);
            }
            return os.toByteArray();
        }
    }

    private void openOnlineBrandPicker() {
        if (cachedBrands != null && cachedBrands.length > 0) {
            showBrandDialog(cachedBrands);
            return;
        }
        if (httpBusy) return;
        httpBusy = true;
        log("Fetching TV brands from Flipper-IRDB...");
        setStatus("Fetching online TV brands...", "#F6E05E");
        ioExec.execute(() -> {
            try {
                byte[] raw = httpGet("https://api.github.com/repos/Lucaslhm/Flipper-IRDB/contents/TVs");
                JSONArray arr = new JSONArray(new String(raw, StandardCharsets.UTF_8));
                List<String> brands = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    if ("dir".equals(o.optString("type"))) brands.add(o.getString("name"));
                }
                cachedBrands = brands.toArray(new String[0]);
                mainHandler.post(() -> {
                    httpBusy = false;
                    showBrandDialog(cachedBrands);
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    httpBusy = false;
                    log("ERROR fetching brands: " + e.getMessage());
                    setStatus("Online DB error: " + e.getMessage(), "#FC8181");
                });
            }
        });
    }

    private void showBrandDialog(String[] items) {
        if (isFinishing() || isDestroyed()) return;
        setStatus("Select a TV brand (" + items.length + ")", "#63B3ED");
        new AlertDialog.Builder(this)
                .setTitle("Online IR DB — Brands (" + items.length + ")")
                .setItems(items, (d, which) -> openOnlineModelPicker(items[which]))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void openOnlineModelPicker(final String brand) {
        if (httpBusy) return;
        httpBusy = true;
        log("Fetching " + brand + " models...");
        setStatus("Fetching " + brand + " models...", "#F6E05E");
        ioExec.execute(() -> {
            try {
                String url = new Uri.Builder()
                        .scheme("https").authority("api.github.com")
                        .appendPath("repos").appendPath("Lucaslhm").appendPath("Flipper-IRDB")
                        .appendPath("contents").appendPath("TVs").appendPath(brand)
                        .build().toString();
                byte[] raw = httpGet(url);
                JSONArray arr = new JSONArray(new String(raw, StandardCharsets.UTF_8));
                List<String> names = new ArrayList<>();
                List<String> urls = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String name = o.optString("name");
                    String dl = o.optString("download_url");
                    if ("file".equals(o.optString("type")) && name.endsWith(".ir") && !dl.isEmpty()) {
                        names.add(name);
                        urls.add(dl);
                    }
                }
                String[] itemNames = names.toArray(new String[0]);
                String[] itemUrls = urls.toArray(new String[0]);
                mainHandler.post(() -> {
                    httpBusy = false;
                    if (isFinishing() || isDestroyed()) return;
                    setStatus(brand + ": " + itemNames.length + " profiles", "#63B3ED");
                    new AlertDialog.Builder(this)
                            .setTitle(brand + " (" + itemNames.length + " profiles)")
                            .setItems(itemNames, (d, which) -> fetchAndCompileIrProfile(brand, itemNames[which], itemUrls[which]))
                            .setNegativeButton("Back", (d, w) -> openOnlineBrandPicker())
                            .show();
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    httpBusy = false;
                    log("ERROR fetching " + brand + ": " + e.getMessage());
                    setStatus("Online DB error: " + e.getMessage(), "#FC8181");
                });
            }
        });
    }

    private void fetchAndCompileIrProfile(final String brand, final String fileName, final String downloadUrl) {
        if (httpBusy) return;
        httpBusy = true;
        log("Downloading " + brand + "/" + fileName + "...");
        setStatus("Downloading " + fileName + "...", "#F6E05E");
        ioExec.execute(() -> {
            try {
                String text = new String(httpGet(downloadUrl), StandardCharsets.UTF_8);
                JSONObject profile = parseAndSaveFlipperIr(brand, fileName, text);
                mainHandler.post(() -> {
                    httpBusy = false;
                    catalog.put(profile.optString("id"), profile);
                    renderProfiles();
                    setStatus("Saved: " + profile.optString("name"), "#68D391");
                    log("Compiled online profile " + profile.optString("name") + " (" + profile.optInt("size") + " B)");
                    showProfileDialog(profile);
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    httpBusy = false;
                    log("ERROR downloading/parsing " + fileName + ": " + e.getMessage());
                    setStatus("Error: " + e.getMessage(), "#FC8181");
                });
            }
        });
    }

    private JSONObject parseAndSaveFlipperIr(String brand, String fileName, String text) throws Exception {
        String[] blocks = text.split("(?m)^#.*$");
        Map<String, JSONObject> found = new LinkedHashMap<>();
        for (String blk : blocks) {
            String name = null, type = null, proto = null, addr = null, cmd = null, data = null;
            int freq = 38000, duty = 33;
            for (String line : blk.split("\\r?\\n")) {
                int idx = line.indexOf(':');
                if (idx <= 0) continue;
                String k = line.substring(0, idx).trim().toLowerCase(Locale.US);
                String v = line.substring(idx + 1).trim();
                switch (k) {
                    case "name": name = v; break;
                    case "type": type = v.toLowerCase(Locale.US); break;
                    case "protocol": proto = v; break;
                    case "address": addr = v; break;
                    case "command": cmd = v; break;
                    case "frequency":
                        try {
                            int f = Integer.parseInt(v);
                            if (f >= 20000 && f <= 60000) freq = f;
                        } catch (NumberFormatException ignored) {}
                        break;
                    case "duty_cycle":
                        try {
                            int dc = Math.round(Float.parseFloat(v) * 100f);
                            if (dc >= 1 && dc <= 90) duty = dc;
                        } catch (NumberFormatException ignored) {}
                        break;
                    case "data": data = v; break;
                }
            }
            if (name == null || type == null) continue;
            String mapped = mapFlipperButton(name);
            if (mapped == null || found.containsKey(mapped)) continue;
            int[] vals = null;
            try {
                if ("raw".equals(type) && data != null && !data.trim().isEmpty()) {
                    String[] parts = data.trim().split("\\s+");
                    vals = new int[parts.length];
                    boolean ok = true;
                    for (int i = 0; i < parts.length; i++) {
                        int us = Integer.parseInt(parts[i]);
                        if (us <= 0) { ok = false; break; }
                        vals[i] = Math.min(32767, Math.max(1, (us + 5) / 10));
                    }
                    if (!ok) vals = null;
                } else if ("parsed".equals(type) && proto != null && addr != null && cmd != null) {
                    vals = encodeParsedIr(proto, addr, cmd);
                }
            } catch (NumberFormatException ignored) {
                vals = null;
            }
            if (vals == null || vals.length < 4) continue;

            JSONObject btn = new JSONObject();
            btn.put("scan", scanIdFor(mapped));
            btn.put("freq", freq);
            btn.put("duty", duty);
            btn.put("post_delay", "Power".equals(mapped) ? 1000 : ("Mute".equals(mapped) ? 120 : 0));
            btn.put("optional", "Power".equals(mapped));
            JSONArray va = new JSONArray();
            for (int v : vals) va.put(v);
            btn.put("vals", va);
            found.put(mapped, btn);
        }

        List<byte[]> coreRows = new ArrayList<>();
        for (String b : CORE_BUTTONS) {
            if (found.containsKey(b)) coreRows.add(buildSingleRow(found.get(b)));
        }
        if (coreRows.isEmpty()) {
            throw new RuntimeException("No supported Power/Vol/Mute codes (NEC/NECext/Samsung32/raw) found");
        }
        byte[] payload = finalizeTable(coreRows);

        String baseName = fileName.replaceFirst("(?i)\\.ir$", "");
        String hash8 = toHex(MessageDigest.getInstance("SHA-256")
                .digest((brand + "/" + fileName).getBytes(StandardCharsets.UTF_8))).substring(0, 8);
        String safeId = ("online-" + brand + "-" + baseName + "-" + hash8)
                .toLowerCase(Locale.US).replaceAll("[^a-z0-9_-]+", "-");
        File dir = new File(getFilesDir(), "saved_profiles");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new RuntimeException("Could not create saved_profiles dir");
        }
        String binName = safeId + ".bin";
        File binFile = new File(dir, binName);
        writeFileAtomic(binFile, payload);

        String tid = UUID.nameUUIDFromBytes(("ftvir-" + safeId).getBytes(StandardCharsets.UTF_8)).toString();
        JSONObject p = new JSONObject();
        p.put("id", safeId);
        p.put("name", brand + " — " + baseName.replace("_", " "));
        p.put("brand", brand);
        p.put("source", "Flipper-IRDB online");
        p.put("uuid", tid);
        p.put("bin", binName);
        p.put("local", true);
        p.put("size", payload.length);
        JSONObject btnsObj = new JSONObject();
        for (Map.Entry<String, JSONObject> e : found.entrySet()) btnsObj.put(e.getKey(), e.getValue());
        p.put("buttons", btnsObj);

        File metaFile = new File(dir, safeId + ".json");
        try {
            writeFileAtomic(metaFile, p.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            binFile.delete();
            throw e;
        }
        return p;
    }

    private static String mapFlipperButton(String raw) {
        String s = raw.toLowerCase(Locale.US)
                .replace("+", "plus")
                .replace("-", "minus")
                .replaceAll("[^a-z0-9]", "");
        if (s.equals("power") || s.equals("powertoggle") || s.equals("pwr")) return "Power";
        if (s.equals("volup") || s.equals("volumeup") || s.equals("volplus") || s.equals("volumeplus") || s.equals("vup")) return "VolumeUp";
        if (s.equals("voldn") || s.equals("voldown") || s.equals("volminus") || s.equals("volumeminus") || s.equals("vdn")) return "VolumeDown";
        if (s.equals("mute") || s.equals("mutetoggle")) return "Mute";
        if (s.equals("input") || s.equals("source") || s.equals("av")) return "Input";
        if (s.equals("hdmi1") || s.equals("inputhdmi1")) return "HDMI1";
        if (s.equals("hdmi2") || s.equals("inputhdmi2")) return "HDMI2";
        if (s.equals("hdmi3") || s.equals("inputhdmi3")) return "HDMI3";
        if (s.equals("hdmi4") || s.equals("inputhdmi4")) return "HDMI4";
        return null;
    }

    private static int scanIdFor(String b) {
        switch (b) {
            case "Power": return 2;
            case "VolumeUp": return 6;
            case "VolumeDown": return 9;
            case "Mute": return 18;
            default: return 0;
        }
    }

    private static int[] parseHexBytes(String s) {
        String[] p = s.trim().split("\\s+");
        int[] out = new int[p.length];
        for (int i = 0; i < p.length; i++) out[i] = Integer.parseInt(p[i], 16) & 0xFF;
        return out;
    }

    private static int[] encodeParsedIr(String proto, String addrHex, String cmdHex) {
        int[] a = parseHexBytes(addrHex);
        int[] c = parseHexBytes(cmdHex);
        if (a.length < 1 || c.length < 1) return null;
        int b0, b1, b2, b3;
        int hdrMark = 900, hdrSpace = 450, oneSpace = 169, zeroSpace = 56, mark = 56;
        if ("NEC".equalsIgnoreCase(proto)) {
            b0 = a[0]; b1 = (~a[0]) & 0xFF; b2 = c[0]; b3 = (~c[0]) & 0xFF;
        } else if ("NECext".equalsIgnoreCase(proto)) {
            if (a.length < 2 || c.length < 2) return null;
            b0 = a[0]; b1 = a[1]; b2 = c[0]; b3 = c[1];
        } else if ("Samsung32".equalsIgnoreCase(proto)) {
            b0 = a[0]; b1 = a[0]; b2 = c[0]; b3 = (~c[0]) & 0xFF;
            hdrMark = 450; hdrSpace = 450;
        } else {
            return null;
        }
        int[] bytes = {b0, b1, b2, b3};
        int[] vals = new int[68];
        int k = 0;
        vals[k++] = hdrMark;
        vals[k++] = hdrSpace;
        for (int byt : bytes) {
            for (int bit = 0; bit < 8; bit++) { // LSB-first for NEC / Samsung32
                vals[k++] = mark;
                vals[k++] = ((byt >> bit) & 1) == 1 ? oneSpace : zeroSpace;
            }
        }
        vals[k++] = mark;
        vals[k++] = 4000;
        return vals;
    }
}
