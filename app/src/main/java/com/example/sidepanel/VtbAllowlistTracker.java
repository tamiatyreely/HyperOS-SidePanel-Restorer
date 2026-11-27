package com.example.sidepanel;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;
import android.provider.Settings;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.XposedBridge;

/**
 * 追踪：
 * 1. 当前前台应用包名
 * 2. 原生 VideoToolBoxService 是否处于激活态
 * 3. 安全中心本地保存的「视频工具箱」白名单应用
 * 4. 游戏工具箱是否正在运行（用于避让游戏原生滑动条）
 */
public final class VtbAllowlistTracker {

    private static final VtbAllowlistTracker INSTANCE = new VtbAllowlistTracker();
    private static final ExecutorService IO_EXEC = Executors.newSingleThreadExecutor();
    private static final long REFRESH_INTERVAL_MS = 15_000L;

    private static final Pattern PKG_PATTERN =
            Pattern.compile("([a-zA-Z][a-zA-Z0-9_]*\\.[a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)");

    private static final Set<String> EXCLUDED_PACKAGES = new HashSet<>();

    static {
        EXCLUDED_PACKAGES.add("com.miui.home");
        EXCLUDED_PACKAGES.add("com.android.systemui");
        EXCLUDED_PACKAGES.add("com.miui.securitycenter");
        EXCLUDED_PACKAGES.add("com.android.settings");
        EXCLUDED_PACKAGES.add("com.android.launcher");
        EXCLUDED_PACKAGES.add("com.android.launcher3");
        EXCLUDED_PACKAGES.add("com.xiaomi.xmsf");
        EXCLUDED_PACKAGES.add("android");
    }

    private volatile Context appContext;
    private volatile String currentForegroundPkg = "";
    private volatile boolean nativeVtbActive = false;
    private volatile String nativeVtbPkg = "";
    private volatile boolean gameServiceActive = false;
    private volatile long lastRefreshElapsed = 0L;

    private final Set<String> vtbAllowlist = ConcurrentHashMap.newKeySet();

    private VtbAllowlistTracker() {
    }

    public static VtbAllowlistTracker get() {
        return INSTANCE;
    }

    public void init(Context ctx) {
        if (ctx == null) {
            return;
        }
        Context app = ctx.getApplicationContext();
        this.appContext = app != null ? app : ctx;
        refreshAllowlistAsync(true);
    }

    public void onForegroundPackageChanged(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        if (!pkg.equals(currentForegroundPkg)) {
            currentForegroundPkg = pkg;
            if (nativeVtbActive && !nativeVtbPkg.isEmpty() && !nativeVtbPkg.equals(pkg)) {
                nativeVtbActive = false;
                nativeVtbPkg = "";
            }
            refreshAllowlistAsync(false);
        }
    }

    public void onNativeVtbStateChanged(boolean active, String pkg) {
        this.nativeVtbActive = active;
        if (active && pkg != null && !pkg.isEmpty()) {
            this.nativeVtbPkg = pkg;
            this.currentForegroundPkg = pkg;
            this.vtbAllowlist.add(pkg);
        } else if (!active) {
            this.nativeVtbPkg = "";
        }
    }

    public void onGameServiceActive(boolean active) {
        this.gameServiceActive = active;
    }

    public String getCurrentForegroundPkg() {
        return currentForegroundPkg;
    }

    public boolean isGameBoosterActive() {
        if (gameServiceActive) {
            // 二次校验系统 Settings，避免 Service 常驻造成误判
            Context ctx = appContext;
            if (ctx != null) {
                try {
                    int boosting = Settings.Secure.getInt(ctx.getContentResolver(), "gb_boosting", 0);
                    return boosting == 1;
                } catch (Throwable ignored) {
                }
            }
        }
        Context ctx = appContext;
        if (ctx != null) {
            try {
                if (Settings.Secure.getInt(ctx.getContentResolver(), "gb_boosting", 0) == 1) {
                    return true;
                }
                if (Settings.Secure.getInt(ctx.getContentResolver(), "gb_game_boosting", 0) == 1) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    public boolean isCurrentAppVideoToolbox() {
        String pkg = currentForegroundPkg;
        if (pkg == null || pkg.isEmpty() || EXCLUDED_PACKAGES.contains(pkg)) {
            return false;
        }
        if (nativeVtbActive && (nativeVtbPkg.isEmpty() || nativeVtbPkg.equals(pkg))) {
            return true;
        }
        return vtbAllowlist.contains(pkg);
    }

    public Set<String> getAllowlistSnapshot() {
        return Collections.unmodifiableSet(new HashSet<>(vtbAllowlist));
    }

    public void refreshAllowlistAsync(final boolean force) {
        final Context ctx = appContext;
        if (ctx == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!force && (now - lastRefreshElapsed < REFRESH_INTERVAL_MS)) {
            return;
        }
        lastRefreshElapsed = now;

        IO_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                Set<String> found = new HashSet<>();
                scanSharedPrefs(ctx, found);
                scanDatabases(ctx, found);
                scanSettings(ctx, found);

                found.removeAll(EXCLUDED_PACKAGES);
                if (!found.isEmpty()) {
                    vtbAllowlist.clear();
                    vtbAllowlist.addAll(found);
                    XposedBridge.log(MainHook.TAG + "VTB allowlist synced, count=" + vtbAllowlist.size());
                    TopLeftHandleOverlay.get().refreshVisibilityAsync();
                }
            }
        });
    }

    private static void scanSharedPrefs(Context ctx, Set<String> out) {
        try {
            File dataDir = new File(ctx.getApplicationInfo().dataDir);
            File prefsDir = new File(dataDir, "shared_prefs");
            File[] files = prefsDir.listFiles();
            if (files == null) {
                return;
            }
            for (File f : files) {
                if (!f.isFile() || !f.getName().endsWith(".xml")) {
                    continue;
                }
                String nameLower = f.getName().toLowerCase();
                if (!(nameLower.contains("video")
                        || nameLower.contains("vtb")
                        || nameLower.contains("dock")
                        || nameLower.contains("sidebar")
                        || nameLower.contains("gamebooster")
                        || nameLower.contains("toolbox"))) {
                    continue;
                }
                parseXmlForVideoApps(f, out);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void parseXmlForVideoApps(File file, Set<String> out) {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader(file));
            String line;
            boolean inRelevantBlock = file.getName().toLowerCase().contains("video")
                    || file.getName().toLowerCase().contains("vtb");
            while ((line = br.readLine()) != null) {
                String lower = line.toLowerCase();
                if (lower.contains("name=\"")) {
                    boolean keyMatch = lower.contains("video")
                            || lower.contains("vtb")
                            || lower.contains("toolbox")
                            || lower.contains("dock_app");
                    boolean gameOnlyKey = lower.contains("game_list")
                            || lower.contains("game_booster")
                            || lower.contains("gb_game");
                    if (keyMatch && !gameOnlyKey) {
                        inRelevantBlock = true;
                    } else if (gameOnlyKey) {
                        inRelevantBlock = false;
                    }
                }
                if (inRelevantBlock) {
                    extractPackagesFromText(line, out);
                }
                if (lower.contains("</set>") || lower.contains("</string>")) {
                    inRelevantBlock = file.getName().toLowerCase().contains("video")
                            || file.getName().toLowerCase().contains("vtb");
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void scanDatabases(Context ctx, Set<String> out) {
        try {
            File dataDir = new File(ctx.getApplicationInfo().dataDir);
            File dbDir = new File(dataDir, "databases");
            File[] files = dbDir.listFiles();
            if (files == null) {
                return;
            }
            for (File f : files) {
                String n = f.getName().toLowerCase();
                if (!f.isFile() || n.endsWith("-journal") || n.endsWith("-wal") || n.endsWith("-shm")) {
                    continue;
                }
                if (!(n.contains("video") || n.contains("vtb") || n.contains("gamebooster") || n.contains("dock"))) {
                    continue;
                }
                readPackagesFromSqlite(f, out);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void readPackagesFromSqlite(File dbFile, Set<String> out) {
        SQLiteDatabase db = null;
        Cursor tables = null;
        try {
            db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
            while (tables.moveToNext()) {
                String table = tables.getString(0);
                if (table == null) {
                    continue;
                }
                String tLower = table.toLowerCase();
                if (!(tLower.contains("video") || tLower.contains("vtb") || tLower.contains("toolbox"))) {
                    continue;
                }
                Cursor c = null;
                try {
                    c = db.rawQuery("SELECT * FROM " + table, null);
                    int colCount = c.getColumnCount();
                    while (c.moveToNext()) {
                        for (int i = 0; i < colCount; i++) {
                            if (c.getType(i) == Cursor.FIELD_TYPE_STRING) {
                                String val = c.getString(i);
                                if (val != null && val.contains(".")) {
                                    extractPackagesFromText(val, out);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (c != null) {
                        c.close();
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (tables != null) {
                tables.close();
            }
            if (db != null) {
                db.close();
            }
        }
    }

    private static void scanSettings(Context ctx, Set<String> out) {
        String[] keys = {
                "gb_videobox_apps",
                "vtb_app_list",
                "video_toolbox_apps",
                "miui_video_toolbox_apps"
        };
        for (String key : keys) {
            try {
                String v = Settings.Secure.getString(ctx.getContentResolver(), key);
                if (v != null && !v.isEmpty()) {
                    extractPackagesFromText(v, out);
                }
            } catch (Throwable ignored) {
            }
            try {
                String v = Settings.System.getString(ctx.getContentResolver(), key);
                if (v != null && !v.isEmpty()) {
                    extractPackagesFromText(v, out);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void extractPackagesFromText(String text, Set<String> out) {
        if (text == null || text.isEmpty()) {
            return;
        }
        Matcher m = PKG_PATTERN.matcher(text);
        while (m.find()) {
            String candidate = m.group(1);
            if (candidate == null) {
                continue;
            }
            if (candidate.startsWith("com.miui.gamebooster")
                    || candidate.startsWith("com.miui.securitycenter")
                    || candidate.startsWith("android.")
                    || candidate.startsWith("java.")
                    || candidate.endsWith(".xml")
                    || candidate.endsWith(".db")) {
                continue;
            }
            out.add(candidate);
        }
    }
}
