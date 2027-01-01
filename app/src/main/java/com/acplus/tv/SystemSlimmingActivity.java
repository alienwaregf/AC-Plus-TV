package com.acplus.tv;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.widget.Toast;

import androidx.activity.ComponentActivity;

import com.acplus.tv.system.Sounds;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class SystemSlimmingActivity extends ComponentActivity {
    private static final String TAG = "TvHome.SystemSlimming";
    private static final String UPSTREAM_REPO = "Gathin23/cleanyourtv";

    private static final String EXAMPLES_API =
            "https://acplus-tv.pages.dev/api/slimming/index.json";
    private static final String EXAMPLES_API_FALLBACK =
            "https://api.github.com/repos/" + UPSTREAM_REPO + "/contents/examples";
    private static final String EXAMPLES_RAW =
            "https://acplus-tv.pages.dev/api/slimming/examples/";
    private static final String EXAMPLES_RAW_FALLBACK =
            "https://raw.githubusercontent.com/" + UPSTREAM_REPO + "/main/examples/";
    private static final long MAX_LIST_BYTES = 256 * 1024;

    // User-visible messages with no strings.xml entry yet (this change was
    // limited to the .java files); move them to strings.xml when resources
    // are next touched, instead of adding more literals here.
    private static final String MSG_RATE_LIMITED =
            "\u26a0\uFE0F GitHub is rate-limiting requests, please try again later";
    private static final String MSG_LIST_TOO_LARGE =
            "\u26a0\uFE0F The list file is too large, please try again later";
    private static final String MSG_LIST_UNREADABLE =
            "\u26a0\uFE0F Could not read the list from GitHub, please try again later";

    private static final String KEY_FOLDER = "slimming_folder";
    public static final String KEY_LIST = "slimming_list";
    public static final String KEY_DATE = "slimming_date";
    public static final String KEY_LABEL = "slimming_label";
    public static final String KEY_NOTES = "slimming_notes";
    public static final String KEY_SLIMMING_DAILY = "slimming_daily_check";
    private static final String KEY_SLIMMING_LAST_DAILY = "slimming_last_daily_check";
    private static final String KEY_FOLDERS_CACHE = "slimming_folders_cache";

    static final int STATE_INSTALLED = 0;
    static final int STATE_DISABLED = 1;
    static final int STATE_NOT_INSTALLED = 2;

    private final SlimmingUiState ui = new SlimmingUiState();

    private List<String> folders;
    private String currentLabel;
    private boolean loading;
    private int loadGen;
    private String pendingFolder;

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        Sounds.INSTANCE.onKey(event);
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void finish() {
        MainActivity.suppressNextResumeBack = true;
        super.finish();
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        SlimmingScreenKt.showSlimmingScreen(this, ui, new SlimmingCallbacks() {
            @Override public void onDailyToggle() { toggleDaily(); }
            @Override public void onPick() { showFolderPicker(); }
            @Override public void onRetry() {
                if (pendingFolder != null) loadList(pendingFolder, false);
                else loadAll();
            }
            @Override public void onRow(String pkg) { toggleRow(pkg); }
            @Override public void onDisable(boolean includeOptional) { disableRecommended(includeOptional); }
            @Override public void onRestore(boolean includeOptional) { enableRecommended(includeOptional); }
            @Override public void onPickerPick(String folder) {
                ui.setShowPicker(false);
                loadList(folder, false);
            }
            @Override public void onPickerDismiss() { ui.setShowPicker(false); }
        });
        ui.setDevice(getString(R.string.slimming_device, deviceName()));
        renderDaily();
        if (!showCached()) ui.setStatusText(getString(R.string.slimming_loading));
        loadAll();
        slimmingDailyCheckIfDue(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        adbAuthResumed = true;
        checkAdbAuth();
        if (!ui.getRecommended().isEmpty() || !ui.getOptional().isEmpty()) refreshStates();
    }

    @Override
    protected void onPause() {
        adbAuthResumed = false;
        super.onPause();
    }

    private void toggleDaily() {
        boolean next = !Config.prefs(this).getBoolean(KEY_SLIMMING_DAILY, true);
        Config.prefs(this).edit().putBoolean(KEY_SLIMMING_DAILY, next).apply();
        renderDaily();
    }

    private void renderDaily() {
        ui.setDailyText(getString(R.string.slimming_daily_state,
                getString(Config.prefs(this).getBoolean(KEY_SLIMMING_DAILY, true)
                        ? R.string.on : R.string.off)));
    }

    private static String deviceName() {
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        if (model.isEmpty()) model = Build.DEVICE == null ? "" : Build.DEVICE.trim();
        if (model.isEmpty()) model = Build.PRODUCT == null ? "" : Build.PRODUCT.trim();
        if (maker.isEmpty()) return model;
        if (model.isEmpty()) return maker;
        return maker + " " + model;
    }

    private boolean showCached() {
        String folder = Config.prefs(this).getString(KEY_FOLDER, null);
        String list = Config.prefs(this).getString(KEY_LIST, null);
        String date = Config.prefs(this).getString(KEY_DATE, null);
        if (folder == null || list == null) return false;
        Debloat debloat = parseDebloat(list);
        if (debloat.isEmpty()) return false;
        currentLabel = Config.prefs(this).getString(KEY_LABEL, folder);
        setRows(debloat);
        ui.setListText(getString(R.string.slimming_list, currentLabel,
                debloat.recommended.size(), debloat.optional.size()));
        ui.setSourceText(getString(R.string.slimming_cached, date == null ? "" : date));
        return true;
    }

    private void loadAll() {
        if (loading) return;
        loading = true;
        loadGen++;
        final int gen = loadGen;
        runOnUiThread(() -> {
            ui.setShowRetry(false);
            if (ui.getRecommended().isEmpty() && ui.getOptional().isEmpty()) ui.setStatusText(getString(R.string.slimming_loading));
        });
        new Thread(() -> {
            FoldersResult result = liveFolders();
            List<String> resolved = result.folders;
            if (resolved != null) {
                saveCachedFolders(this, resolved);
            } else {
                resolved = loadCachedFolders(this);
            }
            final List<String> found = resolved;
            final int foundFailure = result.failure;
            final int foundHttpCode = result.httpCode;
            runOnUiThread(() -> {
                if (gen != loadGen) { return; }
                folders = found;
                if (folders == null) {
                    ui.setStatusText(fetchFailureText(foundFailure, foundHttpCode));
                    ui.setShowRetry(true);
                    loading = false;
                    return;
                }
                ui.setShowPick(true);
                Match match = matchDevice(folders);
                if (match.level == Match.HIGH) {
                    loadList(match.folder, true);
                } else {
                    Set<String> brandSet = brandTokens(Build.MANUFACTURER, Build.BRAND);
                    boolean sameBrand = false;
                    for (String folder : folders) {
                        if (!brandSet.isEmpty() && !java.util.Collections.disjoint(tokens(folder), brandSet)) {
                            sameBrand = true;
                            break;
                        }
                    }
                    if (sameBrand) {
                        ui.setStatusText(getString(R.string.slimming_no_model_same_brand));
                    } else {
                        ui.setStatusText(getString(R.string.slimming_no_brand));
                    }
                    ui.setListText(getString(R.string.slimming_list_none));
                    ui.setSourceText("");
                    loading = false;
                }
            });
        }).start();
    }

    private void loadList(String folder, boolean autoHigh) {
        pendingFolder = folder;
        loading = true;
        loadGen++;
        final int gen = loadGen;
        new Thread(() -> {
            String today = LocalDate.now().toString();
            String label = folder;
            String tvJson = fetchText(EXAMPLES_RAW + folder + "/tv.json");
            if (tvJson == null) tvJson = fetchText(EXAMPLES_RAW_FALLBACK + folder + "/tv.json");
            if (tvJson != null) {
                try {
                    JSONObject o = new JSONObject(tvJson);
                    String tv = o.optString("tv");
                    if (!tv.isEmpty()) label = tv;
                } catch (Exception ignored) {
                }
            }
            if (label.equals(folder) && folder.equals(Config.prefs(this).getString(KEY_FOLDER, ""))) {
                String cachedLabel = Config.prefs(this).getString(KEY_LABEL, "");
                if (!cachedLabel.isEmpty()) label = cachedLabel;
            }
            FetchResult liveResult = fetchBytesResult(EXAMPLES_RAW + folder + "/debloat.txt", MAX_LIST_BYTES);
            if (liveResult.body == null) {
                liveResult = fetchBytesResult(EXAMPLES_RAW_FALLBACK + folder + "/debloat.txt", MAX_LIST_BYTES);
            }
            byte[] live = liveResult.body;
            final int liveFailure = liveResult.failure;
            final int liveHttpCode = liveResult.httpCode;
            String source;
            String date;
            Debloat debloat = null;
            String liveText = null;
            if (live != null) {
                liveText = new String(live, StandardCharsets.UTF_8);
                debloat = parseDebloat(liveText);
                source = getString(R.string.slimming_live, today);
                date = today;
            } else if (folder.equals(Config.prefs(this).getString(KEY_FOLDER, ""))) {
                String cached = Config.prefs(this).getString(KEY_LIST, null);
                if (cached != null) {
                    Debloat parsed = parseDebloat(cached);
                    if (!parsed.isEmpty()) debloat = parsed;
                }
                source = getString(R.string.slimming_cached,
                        Config.prefs(this).getString(KEY_DATE, ""));
                date = null;
            } else {
                // Live fetch failed and this is not the cached folder: nothing to show.
                // The caller reports the failure (slimming_failed) and offers a retry.
                source = null;
                date = null;
            }
            final String useLabel = label;
            final String useSource = source;
            final int useFetchFailure = liveFailure;
            final int useHttpCode = liveHttpCode;
            final Debloat useDebloat = debloat;
            final String useLiveText = liveText;
            final String useFolder = folder;
            final String useDate = date;
            final boolean useAutoHigh = autoHigh;
            runOnUiThread(() -> {
                if (gen != loadGen) { return; }
                loading = false;
                if (useDebloat == null) {
                    // No live list and no usable cache: report why the fetch
                    // failed. A network failure keeps the old message; rate
                    // limiting, an oversize file or another HTTP error each
                    // get their own text instead.
                    if (useFetchFailure == FETCH_NETWORK) {
                        ui.setStatusText(getString(R.string.slimming_failed, useFolder));
                    } else {
                        ui.setStatusText(fetchFailureText(useFetchFailure, useHttpCode));
                    }
                    ui.setShowRetry(true);
                    return;
                }
                currentLabel = useLabel;
                setRows(useDebloat);
                ui.setListText(getString(R.string.slimming_list, useLabel,
                        useDebloat.recommended.size(), useDebloat.optional.size()));
                ui.setSourceText(useSource == null ? "" : useSource);
                if (useDebloat.isEmpty()) {
                    ui.setStatusText(getString(R.string.slimming_empty));
                } else if (useAutoHigh) {
                    ui.setStatusText(getString(R.string.slimming_match_high));
                } else {
                    ui.setStatusText("");
                }
                if (useDate != null && !useDebloat.isEmpty() && useLiveText != null) {
                    Config.prefs(this).edit()
                            .putString(KEY_FOLDER, useFolder)
                            .putString(KEY_LIST, useLiveText)
                            .putString(KEY_DATE, useDate)
                            .putString(KEY_LABEL, useLabel)
                            .apply();
                }
                refreshStates();
            });
        }).start();
    }

    private void setRows(Debloat debloat) {
        refreshGen++;
        ui.getRecommended().clear();
        for (String pkg : debloat.recommended) ui.getRecommended().add(new Row(pkg));
        ui.getOptional().clear();
        for (String pkg : debloat.optional) ui.getOptional().add(new Row(pkg));
    }

    // Generation of the row lists: setRows() bumps it, so a refresh whose
    // snapshot predates the latest setRows() can tell its result is stale.
    private int refreshGen;

    private void refreshStates() {
        // Snapshot the package names on the calling (main) thread, query
        // PackageManager on a worker thread into plain lists, and only touch
        // the SnapshotStateLists back on the main thread. The old code called
        // list.set(i, row) on the worker thread while setRows() could
        // clear()/add() the same lists on the main thread, which could throw
        // IndexOutOfBoundsException and kill the refresh thread mid-list.
        final int gen = refreshGen;
        final List<String> recPkgs = pkgNames(ui.getRecommended());
        final List<String> optPkgs = pkgNames(ui.getOptional());
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            final List<Row> rec = buildStateList(pm, recPkgs);
            final List<Row> opt = buildStateList(pm, optPkgs);
            runOnUiThread(() -> {
                if (gen != refreshGen) return; // rows were replaced meanwhile
                replaceRows(ui.getRecommended(), rec);
                replaceRows(ui.getOptional(), opt);
            });
        }).start();
    }

    private static List<String> pkgNames(List<Row> rows) {
        List<String> out = new ArrayList<>(rows.size());
        for (Row row : rows) out.add(row.pkg);
        return out;
    }

    private static void replaceRows(List<Row> list, List<Row> rows) {
        if (list.size() == rows.size()) {
            for (int i = 0; i < rows.size(); i++) list.set(i, rows.get(i));
        } else {
            list.clear();
            list.addAll(rows);
        }
    }

    // Same per-row lookup the old refreshStateList() did, but it builds a
    // plain list instead of mutating the UI list, and a broken icon no
    // longer kills the whole refresh: the label/state are set first and the
    // icon load has its own guard.
    private static List<Row> buildStateList(PackageManager pm, List<String> pkgs) {
        List<Row> out = new ArrayList<>(pkgs.size());
        for (String pkg : pkgs) {
            Row row = new Row(pkg);
            try {
                ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                row.label = String.valueOf(pm.getApplicationLabel(ai));
                row.state = ai.enabled ? STATE_INSTALLED : STATE_DISABLED;
                try {
                    row.icon = drawableToBitmap(ai.loadIcon(pm));
                } catch (RuntimeException e) {
                    Log.w(TAG, "refreshStates icon " + pkg + ": " + e.getMessage());
                }
            } catch (PackageManager.NameNotFoundException e) {
                row.label = pkg;
                row.state = STATE_NOT_INSTALLED;
            }
            out.add(row);
        }
        return out;
    }

    private volatile boolean busy;
    private final java.util.concurrent.atomic.AtomicBoolean adbAuthWatching = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile boolean adbAuthResumed;

    private void setBusy(boolean value) {
        busy = value;
        runOnUiThread(() -> ui.setBusy(value));
    }

    private void checkAdbAuth() {
        if (!adbAuthWatching.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                while (!isFinishing() && !isDestroyed()) {
                    boolean ok = probeAdbAuth();
                    runOnUiThread(() -> ui.setAdbAuthorized(ok));
                    if (ok) break;
                    if (!adbAuthResumed) break;
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            } finally {
                adbAuthWatching.set(false);
            }
        }).start();
    }

    private boolean probeAdbAuth() {
        try (Adb adb = Adb.connect(getApplicationContext(), 8000, null)) {
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private Toast disableToast;

    private void toastDisable(String line, int duration) {
        runOnUiThread(() -> {
            if (disableToast != null) disableToast.cancel();
            disableToast = Toast.makeText(SystemSlimmingActivity.this, line, duration);
            disableToast.show();
        });
    }

    private static String appName(PackageManager pm, ApplicationInfo ai, String pkg) {
        if (ai == null) return pkg;
        CharSequence label = pm.getApplicationLabel(ai);
        if (label == null || label.length() == 0) return pkg;
        return label.toString();
    }

    private static int adbFailureRes(String msg) {
        if (msg.contains(Adb.MSG_PORT_CLOSED)) return R.string.slimming_disable_no_adb;
        if (msg.contains(Adb.MSG_NOT_ACCEPTED)) return R.string.slimming_disable_not_accepted;
        return R.string.slimming_disable_failed;
    }

    /**
     * What one slimming action does to a single package: whether the package
     * is already in the wanted state, which shell commands move it there,
     * and how to tell afterwards whether it worked. Disable and enable are
     * the two cases; the batch loop below is the same for both.
     */
    private enum PkgOp {
        DISABLE {
            @Override
            boolean alreadyDone(ApplicationInfo ai) {
                return !ai.enabled;
            }

            @Override
            void apply(Adb adb, String pkg) throws IOException {
                // Batch disable clears data on purpose, unlike the single-row
                // switch (toggleRow), which only disables: clearing is what
                // frees space, which is the point of slimming. It is
                // irreversible, so disableRecommended() confirms first.
                adb.shell("am force-stop " + pkg);
                adb.shell("pm clear " + pkg);
                adb.shell("pm disable-user " + pkg);
            }

            @Override
            boolean succeeded(PackageManager pm, String pkg) {
                try {
                    return !pm.getApplicationInfo(pkg, 0).enabled;
                } catch (PackageManager.NameNotFoundException e) {
                    return true;
                }
            }
        },
        ENABLE {
            @Override
            boolean alreadyDone(ApplicationInfo ai) {
                return ai.enabled;
            }

            @Override
            void apply(Adb adb, String pkg) throws IOException {
                adb.shell("pm enable " + pkg);
            }

            @Override
            boolean succeeded(PackageManager pm, String pkg) {
                try {
                    return pm.getApplicationInfo(pkg, 0).enabled;
                } catch (PackageManager.NameNotFoundException e) {
                    return false;
                }
            }
        };

        abstract boolean alreadyDone(ApplicationInfo ai);

        abstract void apply(Adb adb, String pkg) throws IOException;

        abstract boolean succeeded(PackageManager pm, String pkg);
    }

    private interface AdbTask {
        void run(Adb adb) throws IOException;
    }

    private interface AdbFailureHandler {
        void onFailure(int res, String msg);
    }

    /**
     * The shell every slimming action shares: mark busy, open one ADB
     * connection on a background thread (waiting status while connecting,
     * failure status if connecting fails), run the task, then clear busy
     * and re-check ADB authorization. The failure handler runs on the UI
     * thread right after the failure status, only if the caller wants
     * extra feedback (toggleRow shows a toast as well).
     */
    private void runWithAdb(AdbTask task, AdbFailureHandler onFailure) {
        setBusy(true);
        new Thread(() -> {
            try {
                try (Adb adb = Adb.connect(getApplicationContext(), 120_000, () ->
                        runOnUiThread(() -> ui.setStatusText(getString(R.string.slimming_disable_waiting))))) {
                    task.run(adb);
                } catch (IOException e) {
                    String msg = e.getMessage() == null ? "" : e.getMessage();
                    final int res = adbFailureRes(msg);
                    runOnUiThread(() -> {
                        ui.setStatusText(getString(res, msg));
                        if (onFailure != null) onFailure.onFailure(res, msg);
                    });
                    return;
                }
            } finally {
                setBusy(false);
                checkAdbAuth();
            }
        }).start();
    }

    /**
     * The batch loop disable and enable share: per package, look it up,
     * skip it when missing or already in the wanted state, run the
     * package's commands, then judge the result by its state afterwards
     * (a failed shell call alone does not count as a failure). The
     * connection, failure status and busy flag come from runWithAdb.
     */
    private void runPkgBatch(List<String> pkgs, int runningRes, int doneRes, PkgOp op) {
        final int total = pkgs.size();
        runWithAdb(adb -> {
            int done = 0;
            int skipped = 0;
            List<String> failed = new ArrayList<>();
            PackageManager pm = getPackageManager();
            for (int i = 0; i < pkgs.size(); i++) {
                String pkg = pkgs.get(i);
                final int index = i;
                ApplicationInfo ai;
                try {
                    ai = pm.getApplicationInfo(pkg, 0);
                } catch (PackageManager.NameNotFoundException e) {
                    ai = null;
                }
                final String name = appName(pm, ai, pkg);
                if (ai == null) {
                    skipped++;
                    continue;
                }
                if (op.alreadyDone(ai)) {
                    skipped++;
                    continue;
                }
                runOnUiThread(() -> ui.setStatusText(getString(runningRes, index + 1, total, name)));
                try {
                    op.apply(adb, pkg);
                } catch (IOException e) {
                    // Judged by the post-state check below, not here: one failure per package.
                }
                if (op.succeeded(pm, pkg)) {
                    done++;
                } else {
                    failed.add(pkg);
                }
            }
            final int useDone = done;
            final int useSkipped = skipped;
            final int useFailed = failed.size();
            runOnUiThread(() -> {
                ui.setStatusText(getString(doneRes, useDone, useSkipped, useFailed));
                refreshStates();
            });
        }, null);
    }

    private List<String> collectRecommended(boolean includeOptional) {
        List<String> pkgs = new ArrayList<>();
        for (Row row : ui.getRecommended()) pkgs.add(row.pkg);
        if (includeOptional) {
            for (Row row : ui.getOptional()) pkgs.add(row.pkg);
        }
        return pkgs;
    }

    private void disableRecommended(boolean includeOptional) {
        if (busy) return;
        List<String> pkgs = collectRecommended(includeOptional);
        if (pkgs.isEmpty()) {
            ui.setStatusText(getString(R.string.slimming_disable_nothing));
            return;
        }
        // Batch disable force-stops and clears each app's data (see
        // PkgOp.DISABLE), while the single-row switch only disables.
        // Cleared data cannot be recovered — restoring only re-enables the
        // app — so ask first instead of silently wiping data.
        final List<String> usePkgs = pkgs;
        new AlertDialog.Builder(this)
                .setMessage(getString(R.string.slimming_batch_confirm_msg, usePkgs.size()))
                .setPositiveButton(R.string.slimming_batch_confirm_btn, (dialog, which) ->
                        runPkgBatch(usePkgs, R.string.slimming_disable_running,
                                R.string.slimming_disable_done, PkgOp.DISABLE))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void enableRecommended(boolean includeOptional) {
        if (busy) return;
        List<String> pkgs = collectRecommended(includeOptional);
        if (pkgs.isEmpty()) {
            ui.setStatusText(getString(R.string.slimming_restore_nothing));
            return;
        }
        runPkgBatch(pkgs, R.string.slimming_restore_running, R.string.slimming_restore_done, PkgOp.ENABLE);
    }

    private void toggleRow(String pkg) {
        if (busy) return;
        PackageManager pm = getPackageManager();
        ApplicationInfo ai;
        try {
            ai = pm.getApplicationInfo(pkg, 0);
        } catch (PackageManager.NameNotFoundException e) {
            ai = null;
        }
        final String name = appName(pm, ai, pkg);
        if (ai == null) {
            toastDisable(getString(R.string.slimming_toast_not_installed, name), Toast.LENGTH_SHORT);
            return;
        }
        final boolean enable = !ai.enabled;
        runWithAdb(adb -> {
            adb.shell((enable ? "pm enable " : "pm disable-user ") + pkg);
            boolean nowEnabled = false;
            try {
                nowEnabled = getPackageManager().getApplicationInfo(pkg, 0).enabled;
            } catch (PackageManager.NameNotFoundException e) {
                nowEnabled = false;
            }
            if (enable == nowEnabled) {
                toastDisable(getString(enable ? R.string.slimming_toast_enabled : R.string.slimming_toast_row_disabled, name), Toast.LENGTH_SHORT);
            } else {
                toastDisable(getString(enable ? R.string.slimming_toast_enable_failed : R.string.slimming_toast_disable_failed, name), Toast.LENGTH_SHORT);
            }
            runOnUiThread(() -> refreshStates());
        }, (res, msg) -> Toast.makeText(SystemSlimmingActivity.this, getString(res, msg), Toast.LENGTH_LONG).show());
    }

    private static Bitmap drawableToBitmap(Drawable d) {
        if (d == null) return null;
        if (d instanceof BitmapDrawable) return ((BitmapDrawable) d).getBitmap();
        int w = Math.max(1, d.getIntrinsicWidth());
        int h = Math.max(1, d.getIntrinsicHeight());
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        d.setBounds(0, 0, w, h);
        d.draw(c);
        return b;
    }

    private void showFolderPicker() {
        if (folders == null || folders.isEmpty()) {
            Toast.makeText(this, R.string.slimming_loading, Toast.LENGTH_SHORT).show();
            return;
        }
        ui.setPickerFolders(sortFolders(folders));
        ui.setShowPicker(true);
    }

    private static List<String> sortFolders(List<String> folders) {
        Set<String> brands = brandTokens(Build.MANUFACTURER, Build.BRAND);
        List<String> same = new ArrayList<>();
        for (String f : folders) {
            List<String> ft = tokens(f);
            if (!brands.isEmpty() && !ft.isEmpty() && brands.contains(ft.get(0))) same.add(f);
        }
        java.util.Collections.sort(same);
        if (!same.isEmpty()) return same;
        List<String> all = new ArrayList<>(folders);
        java.util.Collections.sort(all);
        return all;
    }

    private static void saveCachedFolders(Context ctx, List<String> list) {
        try {
            JSONArray arr = new JSONArray();
            for (String f : list) arr.put(f);
            Config.prefs(ctx).edit().putString(KEY_FOLDERS_CACHE, arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    private static List<String> loadCachedFolders(Context ctx) {
        String raw = Config.prefs(ctx).getString(KEY_FOLDERS_CACHE, null);
        if (raw == null || raw.isEmpty()) return null;
        try {
            JSONArray arr = new JSONArray(raw);
            List<String> out = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i);
                if (s != null && !s.isEmpty()) out.add(s);
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    private static final class FoldersResult {
        final List<String> folders;
        final int failure;
        final int httpCode;

        FoldersResult(List<String> folders, int failure, int httpCode) {
            this.folders = folders;
            this.failure = failure;
            this.httpCode = httpCode;
        }
    }

    private static FoldersResult liveFolders() {
        FetchResult r = fetchBytesResult(EXAMPLES_API, 1024 * 1024);
        if (r.body == null) {
            r = fetchBytesResult(EXAMPLES_API_FALLBACK, 1024 * 1024);
        }
        if (r.body == null) return new FoldersResult(null, r.failure, r.httpCode);
        try {
            JSONArray arr = new JSONArray(new String(r.body, StandardCharsets.UTF_8));
            List<String> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && "dir".equals(o.optString("type"))) out.add(o.optString("name"));
            }
            // An empty listing is not a connection failure: the API answered
            // but there is nothing to pick from.
            if (out.isEmpty()) return new FoldersResult(null, FETCH_BAD_DATA, 200);
            return new FoldersResult(out, FETCH_OK, 200);
        } catch (Exception e) {
            return new FoldersResult(null, FETCH_BAD_DATA, 200);
        }
    }

    // Why a list fetch failed, so the status can say what actually happened
    // instead of blaming the connection for every cause.
    private static final int FETCH_OK = 0;
    private static final int FETCH_NETWORK = 1;      // could not connect / I/O error
    private static final int FETCH_HTTP = 2;         // non-200 response (not 429)
    private static final int FETCH_RATE_LIMITED = 3; // HTTP 429
    private static final int FETCH_TOO_LARGE = 4;    // body over maxBytes
    private static final int FETCH_BAD_DATA = 5;     // body unusable (bad JSON / empty)

    /** Result of a fetch: body on success, otherwise why it failed. */
    private static final class FetchResult {
        final byte[] body;
        final int failure;
        final int httpCode;

        FetchResult(byte[] body, int failure, int httpCode) {
            this.body = body;
            this.failure = failure;
            this.httpCode = httpCode;
        }
    }

    private static byte[] fetchBytes(String urlStr, long maxBytes) {
        return fetchBytesResult(urlStr, maxBytes).body;
    }

    private static FetchResult fetchBytesResult(String urlStr, long maxBytes) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("User-Agent", "cleanyourtv-fork-websettings");
            try {
                int code = conn.getResponseCode();
                if (code == 429 || (code == 403 && "0".equals(conn.getHeaderField("X-RateLimit-Remaining")))) {
                    return new FetchResult(null, FETCH_RATE_LIMITED, code);
                }
                if (code != 200) return new FetchResult(null, FETCH_HTTP, code);
                String contentType = conn.getContentType();
                if (contentType != null && contentType.toLowerCase(java.util.Locale.ROOT).contains("text/html")) {
                    return new FetchResult(null, FETCH_BAD_DATA, code);
                }
                try (InputStream in = conn.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    long total = 0;
                    while ((n = in.read(buf)) != -1) {
                        total += n;
                        if (total > maxBytes) return new FetchResult(null, FETCH_TOO_LARGE, code);
                        out.write(buf, 0, n);
                    }
                    byte[] data = out.toByteArray();
                    if (looksLikeHtml(data)) {
                        return new FetchResult(null, FETCH_BAD_DATA, code);
                    }
                    return new FetchResult(data, FETCH_OK, code);
                }
            } finally {
                conn.disconnect();
            }
        } catch (Exception e) {
            Log.w(TAG, "fetchBytes " + urlStr + ": " + e.getMessage());
            return new FetchResult(null, FETCH_NETWORK, 0);
        }
    }

    /** Status text for a failed list fetch, by cause. */
    private String fetchFailureText(int failure, int httpCode) {
        switch (failure) {
            case FETCH_RATE_LIMITED:
                return MSG_RATE_LIMITED;
            case FETCH_TOO_LARGE:
                return MSG_LIST_TOO_LARGE;
            case FETCH_HTTP:
                return "\u26a0\uFE0F GitHub returned an error (HTTP " + httpCode
                        + "), please try again later";
            case FETCH_BAD_DATA:
                return MSG_LIST_UNREADABLE;
            case FETCH_NETWORK:
            default:
                return getString(R.string.slimming_no_github);
        }
    }

    private static String fetchText(String urlStr) {
        byte[] b = fetchBytes(urlStr, 1024 * 1024);
        if (b == null) return null;
        try {
            return new String(b, "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    static final class Debloat {
        final List<String> recommended;
        final List<String> optional;

        Debloat(List<String> recommended, List<String> optional) {
            this.recommended = recommended;
            this.optional = optional;
        }

        boolean isEmpty() {
            return recommended.isEmpty() && optional.isEmpty();
        }
    }

    private static boolean looksLikeHtml(byte[] data) {
        if (data == null || data.length == 0) return false;
        int limit = Math.min(data.length, 256);
        String head = new String(data, 0, limit, StandardCharsets.UTF_8)
                .trim().toLowerCase(java.util.Locale.ROOT);
        return head.startsWith("<!doctype html") || head.startsWith("<html");
    }

    static Debloat parseDebloat(String text) {
        LinkedHashSet<String> rec = new LinkedHashSet<>();
        LinkedHashSet<String> opt = new LinkedHashSet<>();
        boolean inDoNotDisableBlock = false;
        for (String line : text.split("\n")) {
            String s = line.trim();
            if (s.isEmpty()) {
                inDoNotDisableBlock = false;
                continue;
            }
            if (s.startsWith("#")) {
                String body = s.substring(1).trim();
                String lower = body.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("do not disable")
                        || lower.contains("kept on purpose")
                        || lower.contains("must not be disabled")
                        || lower.contains("never disable")
                        || lower.contains("load-bearing")) {
                    inDoNotDisableBlock = true;
                    continue;
                }
                if (inDoNotDisableBlock) continue;

                // Only treat as a commented-out package if the line is "# pkg" or "# pkg # comment".
                // Skip English prose comments that happen to begin with a package name.
                String[] parts = splitFirstToken(body);
                String pkg = parts[0];
                String rest = parts[1];
                if (isPackageName(pkg) && (rest.isEmpty() || rest.startsWith("#"))) {
                    opt.add(pkg);
                }
                continue;
            }
            inDoNotDisableBlock = false;
            String pkg = splitFirstToken(s)[0];
            if (isPackageName(pkg)) rec.add(pkg);
        }
        opt.removeAll(rec);
        return new Debloat(new ArrayList<>(rec), new ArrayList<>(opt));
    }

    private static String[] splitFirstToken(String s) {
        int i = 0;
        while (i < s.length() && !Character.isWhitespace(s.charAt(i))) i++;
        String first = s.substring(0, i);
        String rest = i < s.length() ? s.substring(i).trim() : "";
        return new String[]{first, rest};
    }

    static boolean isPackageName(String s) {
        if (s == null || s.isEmpty() || s.indexOf('.') < 0) return false;
        if (s.charAt(0) == '.' || s.charAt(s.length() - 1) == '.' || s.contains("..")) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_')) return false;
        }
        return true;
    }

    static String normalise(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = Character.toLowerCase(s.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) out.append(c);
        }
        return out.toString();
    }

    static List<String> tokens(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (String t : s.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    static boolean containsInOrder(List<String> have, List<String> need) {
        int i = 0;
        for (String h : have) {
            if (i < need.size() && h.equals(need.get(i))) i++;
        }
        return i == need.size();
    }

    static final class Match {
        static final int HIGH = 2;
        static final int NONE = 0;
        final int level;
        final String folder;

        Match(int level, String folder) {
            this.level = level;
            this.folder = folder;
        }
    }

    private static final Set<String> BRAND_NOISE = new java.util.HashSet<>(java.util.Arrays.asList(
            "co", "ltd", "inc", "corp", "corporation", "company", "technology", "technologies",
            "electronics", "electronic", "group", "shenzhen", "beijing", "china", "tv", "smart"));

    static Set<String> brandTokens(String maker, String brand) {
        Set<String> out = new LinkedHashSet<>();
        for (String src : new String[]{maker, brand}) {
            for (String t : tokens(src)) {
                if (t.length() >= 2 && !BRAND_NOISE.contains(t)) out.add(t);
            }
        }
        // Bidirectional sub-brand aliases used in cleanyourtv/examples.
        String[][] aliases = {
                {"tcl", "ffalcon"},
                {"xiaomi", "redmi"},
                {"hisense", "vidda"},
                {"skyworth", "coocaa"},
        };
        for (String[] pair : aliases) {
            if (out.contains(pair[0]) || out.contains(pair[1])) {
                out.add(pair[0]);
                out.add(pair[1]);
            }
        }
        return out;
    }

    private static int androidMajorVersion() {
        String rel = Build.VERSION.RELEASE;
        if (rel != null) {
            String digits = rel.trim().split("[^0-9]+")[0];
            try {
                if (!digits.isEmpty()) return Integer.parseInt(digits);
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    private static Integer folderAndroidVersion(List<String> ft) {
        for (int i = 0; i < ft.size(); i++) {
            String t = ft.get(i);
            if (t.startsWith("android") && t.length() > 7) {
                try {
                    return Integer.parseInt(t.substring(7));
                } catch (NumberFormatException ignored) {
                }
            } else if ("android".equals(t) && i + 1 < ft.size()) {
                try {
                    return Integer.parseInt(ft.get(i + 1));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    private static final Set<String> ALL_REGIONS = new java.util.HashSet<>(java.util.Arrays.asList(
            "cn", "china", "us", "eu", "uk", "gb", "jp", "au", "br", "sa", "tw", "hk", "pl", "ca",
            "indonesia", "latin", "america"));

    private static final Set<String> EU_COUNTRIES = new java.util.HashSet<>(java.util.Arrays.asList(
            "DE", "FR", "IT", "ES", "NL", "BE", "AT", "SE", "DK", "FI", "PT", "IE", "CZ", "HU",
            "RO", "GR", "SK", "BG", "HR", "SI", "LT", "LV", "EE", "CY", "MT", "LU", "PL", "GB"));

    private static final Set<String> LATAM_COUNTRIES = new java.util.HashSet<>(java.util.Arrays.asList(
            "BR", "MX", "AR", "CL", "CO", "PE", "UY", "PY", "EC", "BO", "VE", "CR", "PA", "DO",
            "GT", "HN", "SV", "NI"));

    private static String tvCountryCode() {
        String c = java.util.Locale.getDefault().getCountry();
        if (c != null && !c.trim().isEmpty()) return c.trim().toUpperCase(java.util.Locale.ROOT);
        for (String prop : new String[]{"persist.sys.country", "ro.product.locale.region"}) {
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                String v = (String) sp.getMethod("get", String.class, String.class).invoke(null, prop, "");
                if (v != null && !v.trim().isEmpty()) return v.trim().toUpperCase(java.util.Locale.ROOT);
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    static Set<String> countryRegionTags(String country) {
        Set<String> tags = new LinkedHashSet<>();
        if (country == null || country.trim().isEmpty()) return tags;
        String cc = country.trim().toUpperCase(java.util.Locale.ROOT);
        tags.add(cc.toLowerCase(java.util.Locale.ROOT));
        if ("CN".equals(cc)) tags.add("china");
        if ("GB".equals(cc)) tags.add("uk");
        if ("ID".equals(cc)) tags.add("indonesia");
        if (EU_COUNTRIES.contains(cc)) tags.add("eu");
        if (LATAM_COUNTRIES.contains(cc)) {
            tags.add("latin");
            tags.add("america");
        }
        return tags;
    }

    private static boolean hasAnyTag(List<String> ft, Set<String> tags) {
        for (String t : ft) {
            if (tags.contains(t)) return true;
        }
        return false;
    }

    private static boolean hasOtherRegionTag(List<String> ft, Set<String> myRegions) {
        for (String t : ft) {
            if (ALL_REGIONS.contains(t) && !myRegions.contains(t)) return true;
        }
        return false;
    }

    static Match matchDevice(List<String> folders) {
        return matchDevice(Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.DEVICE, Build.PRODUCT,
                androidMajorVersion(), tvCountryCode(), folders);
    }

    static Match matchDevice(String maker, String model, String device, String product,
                             List<String> folders) {
        return matchDevice(maker, "", model, device, product, 0, "", folders);
    }

    static Match matchDevice(String maker, String brand, String model, String device, String product,
                             int androidVer, String country, List<String> folders) {
        Set<String> brandSet = brandTokens(maker, brand);
        Set<String> candidates = new LinkedHashSet<>();
        for (String base : new String[]{model, device, product}) {
            if (base == null || base.trim().isEmpty()) continue;
            candidates.add(normalise(base));
            if (maker != null && !maker.trim().isEmpty()) candidates.add(normalise(maker + base));
            if (brand != null && !brand.trim().isEmpty()) candidates.add(normalise(brand + base));
            for (String b : brandSet) candidates.add(normalise(b + base));
        }
        List<List<String>> codenameTokens = new ArrayList<>();
        for (String base : new String[]{device, product, model}) {
            if (base == null || normalise(base).length() < 4) continue;
            List<String> t = tokens(base);
            if (!t.isEmpty()) codenameTokens.add(t);
        }
        List<String> highs = new ArrayList<>();
        for (String folder : folders) {
            String f = normalise(folder);
            List<String> ft = tokens(folder);
            if (f.isEmpty()) continue;
            boolean high = false;
            for (String c : candidates) {
                if (!c.isEmpty() && c.equals(f)) {
                    high = true;
                    break;
                }
            }
            if (!high) {
                for (List<String> ct : codenameTokens) {
                    if (containsInOrder(ft, ct)
                            && (brandSet.isEmpty() || !java.util.Collections.disjoint(ft, brandSet))) {
                        high = true;
                        break;
                    }
                }
            }
            if (high && !highs.contains(folder)) {
                highs.add(folder);
            }
        }
        if (highs.size() == 1) return new Match(Match.HIGH, highs.get(0));
        if (highs.size() > 1) {
            // 1. Disambiguate by Android major version if specified in folder names.
            if (androidVer > 0) {
                List<String> exactVer = new ArrayList<>();
                List<String> nonConflictVer = new ArrayList<>();
                for (String h : highs) {
                    Integer fv = folderAndroidVersion(tokens(h));
                    if (fv != null && fv == androidVer) exactVer.add(h);
                    if (fv == null || fv == androidVer) nonConflictVer.add(h);
                }
                if (exactVer.size() == 1) return new Match(Match.HIGH, exactVer.get(0));
                if (!exactVer.isEmpty()) highs = exactVer;
                else if (nonConflictVer.size() == 1) return new Match(Match.HIGH, nonConflictVer.get(0));
                else if (!nonConflictVer.isEmpty()) highs = nonConflictVer;
            }
            // 2. Disambiguate by Android TV's configured country/region.
            Set<String> myRegions = countryRegionTags(country);
            if (highs.size() > 1 && !myRegions.isEmpty()) {
                List<String> regionMatch = new ArrayList<>();
                List<String> nonConflictRegion = new ArrayList<>();
                for (String h : highs) {
                    List<String> ft = tokens(h);
                    if (hasAnyTag(ft, myRegions)) regionMatch.add(h);
                    if (!hasOtherRegionTag(ft, myRegions)) nonConflictRegion.add(h);
                }
                if (regionMatch.size() == 1) return new Match(Match.HIGH, regionMatch.get(0));
                if (!regionMatch.isEmpty()) highs = regionMatch;
                else if (nonConflictRegion.size() == 1) return new Match(Match.HIGH, nonConflictRegion.get(0));
                else if (!nonConflictRegion.isEmpty()) highs = nonConflictRegion;
            }
            // 3. Fall back to the unique shortest common prefix base folder.
            if (highs.size() > 1) {
                String base = null;
                for (String h : highs) {
                    List<String> ht = tokens(h);
                    boolean prefixOfAll = true;
                    for (String o : highs) {
                        if (o.equals(h)) continue;
                        List<String> ot = tokens(o);
                        if (ot.size() <= ht.size()
                                || !ot.subList(0, ht.size()).equals(ht)) {
                            prefixOfAll = false;
                            break;
                        }
                    }
                    if (prefixOfAll) {
                        if (base != null) return new Match(Match.NONE, null);
                        base = h;
                    }
                }
                if (base != null) return new Match(Match.HIGH, base);
            }
        }
        return new Match(Match.NONE, null);
    }


    static void slimmingDailyCheckIfDue(Context ctx) {
        if (!Config.prefs(ctx).getBoolean(KEY_SLIMMING_DAILY, true)) return;
        long last = Config.prefs(ctx).getLong(KEY_SLIMMING_LAST_DAILY, 0);
        if (System.currentTimeMillis() - last < 24L * 60 * 60 * 1000) return;
        new Thread(() -> {
            if (refreshSlimmingCache(ctx.getApplicationContext())) {
                Config.prefs(ctx).edit()
                        .putLong(KEY_SLIMMING_LAST_DAILY, System.currentTimeMillis()).apply();
            }
        }).start();
    }

    public static boolean refreshSlimmingCache(Context ctx) {
        String folder = Config.prefs(ctx).getString(KEY_FOLDER, null);
        if (folder == null) return false;
        byte[] live = fetchBytes(EXAMPLES_RAW + folder + "/debloat.txt", MAX_LIST_BYTES);
        if (live == null) live = fetchBytes(EXAMPLES_RAW_FALLBACK + folder + "/debloat.txt", MAX_LIST_BYTES);
        if (live == null) return false;
        String liveText = new String(live, StandardCharsets.UTF_8);
        Debloat debloat = parseDebloat(liveText);
        if (debloat.isEmpty()) return false;
        String label = folder;
        String tvJson = fetchText(EXAMPLES_RAW + folder + "/tv.json");
        if (tvJson != null) {
            try {
                JSONObject o = new JSONObject(tvJson);
                String tv = o.optString("tv");
                if (!tv.isEmpty()) label = tv;
            } catch (Exception ignored) {
            }
        }
        if (label.equals(folder)) {
            String cachedLabel = Config.prefs(ctx).getString(KEY_LABEL, "");
            if (!cachedLabel.isEmpty()) label = cachedLabel;
        }
        String cached = Config.prefs(ctx).getString(KEY_LIST, null);
        if (cached != null) {
            Debloat cachedDebloat = parseDebloat(cached);
            if (debloat.recommended.equals(cachedDebloat.recommended)
                    && debloat.optional.equals(cachedDebloat.optional)
                    && label.equals(Config.prefs(ctx).getString(KEY_LABEL, ""))) return true;
        }
        Config.prefs(ctx).edit()
                .putString(KEY_LIST, liveText)
                .putString(KEY_DATE, LocalDate.now().toString())
                .putString(KEY_LABEL, label)
                .apply();
        return true;
    }

    public static final class Row {
        final String pkg;
        String label;
        int state = STATE_NOT_INSTALLED;
        Bitmap icon;

        Row(String pkg) {
            this.pkg = pkg;
            this.label = pkg;
        }
    }
}
