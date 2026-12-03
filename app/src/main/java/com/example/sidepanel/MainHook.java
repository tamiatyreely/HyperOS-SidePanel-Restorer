package com.example.sidepanel;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * HyperOS 4 视频工具箱横屏原生左上角透明滑动条恢复模块。
 * 修复 <clinit> 静态初始化 Handler 崩溃 + 触摸控制器/布局参数 Bug + 绕过 logd 文件日志。
 */
public final class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "[SP-RESTORE] ";
    private static final String TARGET_PKG = "com.miui.securitycenter";
    private static final String LOG_FILE_NAME = "sp_restore.log";
    private static final String FALLBACK_LOG_PATH =
            "/data/user/0/com.miui.securitycenter/cache/" + LOG_FILE_NAME;
    private static final String FALLBACK_DE_LOG_PATH =
            "/data/user_de/0/com.miui.securitycenter/cache/" + LOG_FILE_NAME;
    private static final long MAX_LOG_BYTES = 512L * 1024L;

    private static final String DOCK_SERVICE_CLASS =
            "com.miui.gamebooster.service.DockWindowManagerService";
    private static final String SIDEBAR_CTRL_CLASS = "com.miui.dock.sidebar.p";
    private static final String SIDEBAR_TOUCH_CLASS = "com.miui.dock.sidebar.k";
    private static final String HANDLE_ROOT_CLASS = "com.miui.dock.sidebar.e";
    private static final String HANDLE_VIEW_CLASS =
            "com.miui.dock.sidebar.RegionSamplingImageView";
    private static final String ANIM_LISTENER_CLASS = "com.miui.dock.sidebar.d$d";

    private static final int MODE_VIDEO_TOOLBOX = 3;

    // 绝不能在 static 初始化阶段调用 new Handler(Looper.getMainLooper())，否则早于 Looper 准备时会直接崩溃
    private static volatile Handler mainHandler;
    private static final Object LOG_LOCK = new Object();

    private static final ThreadLocal<Boolean> IN_HOOK = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final ThreadLocal<Boolean> IN_RESTORE = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final AtomicInteger J2_LOG_COUNT = new AtomicInteger(0);
    private static final AtomicInteger Z0_LOG_COUNT = new AtomicInteger(0);
    private static final AtomicInteger A0_LOG_COUNT = new AtomicInteger(0);
    private static final AtomicInteger UNLOCK_LOG_COUNT = new AtomicInteger(0);
    private static final AtomicInteger TOUCH_LOG_COUNT = new AtomicInteger(0);

    private static volatile WeakReference<Object> dockServiceRef = new WeakReference<Object>(null);
    private static volatile WeakReference<Object> sidebarCtrlRef = new WeakReference<Object>(null);
    private static volatile WeakReference<Object> sidebarTouchRef = new WeakReference<Object>(null);
    private static volatile boolean hasOpenedInVideoLandscape = false;
    private static volatile boolean dumpedModesOnce = false;

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) {
        if (!TARGET_PKG.equals(lp.packageName)) {
            return;
        }

        final String proc = lp.processName != null ? lp.processName : "unknown";
        log("handleLoadPackage pkg=" + lp.packageName + ", proc=" + proc);

        Class<?> dockCls = XposedHelpers.findClassIfExists(DOCK_SERVICE_CLASS, lp.classLoader);
        if (dockCls == null) {
            log("DockWindowManagerService not found in proc=" + proc);
            return;
        }

        log("Found DockWindowManagerService in proc=" + proc + ", installing hooks...");
        hookDockWindowManagerService(dockCls);
        hookSidebarController(lp.classLoader);
        hookSidebarTouchAndCollapse(lp.classLoader);
    }

    private static Handler getMainHandler() {
        Handler h = mainHandler;
        if (h != null) {
            return h;
        }
        Looper looper = Looper.getMainLooper();
        if (looper != null) {
            h = new Handler(looper);
            mainHandler = h;
            return h;
        }
        return null;
    }

    private static void hookDockWindowManagerService(Class<?> dockCls) {
        // 1. 在构造函数就尽早捕获 dockServiceRef，避免 p#a0(int) 先于 j2() 执行时拿不到实例
        try {
            XposedBridge.hookAllConstructors(dockCls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        dockServiceRef = new WeakReference<Object>(param.thisObject);
                        log("Captured DockWindowManagerService instance via ctor");
                    }
                }
            });
        } catch (Throwable t) {
            log("Hook DockWindowManagerService ctor failed: " + t);
        }

        // 2. 监听 z0(int) 调用，确认视频工具箱横屏下实际查询的模式编号
        try {
            XposedHelpers.findAndHookMethod(dockCls, "z0", int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        dockServiceRef = new WeakReference<Object>(param.thisObject);
                    }
                    if (Boolean.TRUE.equals(IN_HOOK.get())) {
                        return;
                    }
                    if (Z0_LOG_COUNT.incrementAndGet() <= 30) {
                        log("Dock#z0(" + param.args[0] + ") => " + param.getResult()
                                + ", land=" + isLandscape(param.thisObject));
                    }
                }
            });
            log("Hooked DockWindowManagerService#z0(int)");
        } catch (Throwable t) {
            log("Hook DockWindowManagerService#z0(int) failed (obfuscation changed?): " + t);
            dumpCandidateMethods(dockCls, "DockWindowManagerService");
        }

        // 3. 放行横屏视频工具箱模式下的左上角原生透明滑动条开关 j2()
        try {
            XposedHelpers.findAndHookMethod(dockCls, "j2", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        dockServiceRef = new WeakReference<Object>(param.thisObject);
                    }
                    if (Boolean.TRUE.equals(IN_HOOK.get())) {
                        return;
                    }

                    Object orig = param.getResult();
                    IN_HOOK.set(Boolean.TRUE);
                    try {
                        boolean land = isLandscape(param.thisObject);
                        boolean videoMode = isVideoToolboxMode(param.thisObject);

                        if (!dumpedModesOnce && land) {
                            dumpedModesOnce = true;
                            probeModes(param.thisObject);
                        }

                        if (!(orig instanceof Boolean && ((Boolean) orig).booleanValue())) {
                            if (videoMode && land) {
                                param.setResult(Boolean.TRUE);
                                if (J2_LOG_COUNT.incrementAndGet() <= 30) {
                                    log("Dock#j2() OVERRIDE false -> true (videoMode=true, land=true)");
                                }
                                return;
                            }
                        }

                        if (!videoMode || !land) {
                            hasOpenedInVideoLandscape = false;
                        }

                        if (J2_LOG_COUNT.incrementAndGet() <= 30) {
                            log("Dock#j2() orig=" + orig + ", videoMode=" + videoMode + ", land=" + land);
                        }
                    } finally {
                        IN_HOOK.set(Boolean.FALSE);
                    }
                }
            });
            log("Hooked DockWindowManagerService#j2()");
        } catch (Throwable t) {
            log("Hook DockWindowManagerService#j2() failed (obfuscation changed?): " + t);
            dumpCandidateMethods(dockCls, "DockWindowManagerService");
        }
    }

    private static void hookSidebarController(ClassLoader cl) {
        Class<?> ctrlCls = XposedHelpers.findClassIfExists(SIDEBAR_CTRL_CLASS, cl);
        if (ctrlCls == null) {
            log("Class NOT found: " + SIDEBAR_CTRL_CLASS);
            return;
        }

        try {
            XposedBridge.hookAllConstructors(ctrlCls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        sidebarCtrlRef = new WeakReference<Object>(param.thisObject);
                        log("Captured sidebar.p instance via ctor");
                    }
                }
            });
        } catch (Throwable t) {
            log("Hook sidebar.p ctor failed: " + t);
        }

        // 纠正横屏下 Y 坐标（避免误用竖屏保存的 Y）
        try {
            XposedHelpers.findAndHookMethod(ctrlCls, "a0", int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        sidebarCtrlRef = new WeakReference<Object>(param.thisObject);
                    }
                    Object dock = dockServiceRef.get();
                    boolean videoMode = isVideoToolboxMode(dock);
                    boolean land = isLandscape(dock);
                    int y = ((Integer) param.args[0]).intValue();
                    if (videoMode && land && y > 100) {
                        param.args[0] = Integer.valueOf(0);
                        if (A0_LOG_COUNT.incrementAndGet() <= 20) {
                            log("sidebar.p#a0(" + y + ") -> 0 (videoMode=true, land=true)");
                        }
                    } else if (A0_LOG_COUNT.incrementAndGet() <= 20) {
                        log("sidebar.p#a0(" + y + ") untouched (dock=" + (dock != null)
                                + ", videoMode=" + videoMode + ", land=" + land + ")");
                    }
                }
            });
            log("Hooked sidebar.p#a0(int)");
        } catch (Throwable t) {
            log("Hook sidebar.p#a0(int) failed: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(ctrlCls, "W", boolean.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        sidebarCtrlRef = new WeakReference<Object>(param.thisObject);
                    }
                    boolean expanded = ((Boolean) param.args[0]).booleanValue();
                    Object dock = dockServiceRef.get();
                    boolean videoLand = isVideoToolboxMode(dock) && isLandscape(dock);
                    if (expanded && videoLand) {
                        hasOpenedInVideoLandscape = true;
                        log("sidebar.p#W(true) in video+landscape");
                    } else if (!expanded && hasOpenedInVideoLandscape) {
                        scheduleUnlockAfterClose("p#W(false)", 380L);
                    }
                }
            });
            log("Hooked sidebar.p#W(boolean)");
        } catch (Throwable t) {
            log("Hook sidebar.p#W(boolean) failed: " + t);
        }
    }

    private static void hookSidebarTouchAndCollapse(ClassLoader cl) {
        Class<?> touchCls = XposedHelpers.findClassIfExists(SIDEBAR_TOUCH_CLASS, cl);
        if (touchCls == null) {
            log("Class NOT found: " + SIDEBAR_TOUCH_CLASS);
        } else {
            try {
                XposedHelpers.findAndHookMethod(touchCls, "u", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.thisObject != null) {
                            sidebarTouchRef = new WeakReference<Object>(param.thisObject);
                        }
                        Object dock = dockServiceRef.get();
                        if (isVideoToolboxMode(dock) && isLandscape(dock)) {
                            hasOpenedInVideoLandscape = true;
                        }
                    }
                });

                XposedHelpers.findAndHookMethod(touchCls, "q", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.thisObject != null) {
                            sidebarTouchRef = new WeakReference<Object>(param.thisObject);
                        }
                        if (hasOpenedInVideoLandscape) {
                            logTouchControllerBooleans("after k#q()");
                            scheduleUnlockAfterClose("k#q()", 380L);
                        }
                    }
                });
                log("Hooked sidebar.k#u() & q()");
            } catch (Throwable t) {
                log("Hook sidebar.k failed: " + t);
            }
        }

        Class<?> rootCls = XposedHelpers.findClassIfExists(HANDLE_ROOT_CLASS, cl);
        if (rootCls == null) {
            log("Class NOT found: " + HANDLE_ROOT_CLASS);
        } else {
            try {
                XposedHelpers.findAndHookMethod(
                        rootCls, "onTouch", View.class, MotionEvent.class, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                MotionEvent me = (MotionEvent) param.args[1];
                                if (me != null
                                        && me.getActionMasked() == MotionEvent.ACTION_DOWN
                                        && TOUCH_LOG_COUNT.incrementAndGet() <= 12) {
                                    log("sidebar.e#onTouch DOWN x=" + Math.round(me.getRawX())
                                            + ", y=" + Math.round(me.getRawY())
                                            + ", handled=" + param.getResult());
                                }
                            }
                        });
                log("Hooked sidebar.e#onTouch()");
            } catch (Throwable t) {
                log("Hook sidebar.e#onTouch() failed: " + t);
            }
        }

        Class<?> handleCls = XposedHelpers.findClassIfExists(HANDLE_VIEW_CLASS, cl);
        if (handleCls == null) {
            log("Class NOT found: " + HANDLE_VIEW_CLASS);
        } else {
            try {
                XposedHelpers.findAndHookMethod(handleCls, "g", boolean.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        boolean arg = ((Boolean) param.args[0]).booleanValue();
                        if (!arg && hasOpenedInVideoLandscape) {
                            scheduleUnlockAfterClose("RegionSamplingImageView#g(false)", 60L);
                        }
                    }
                });
                log("Hooked RegionSamplingImageView#g(boolean)");
            } catch (Throwable t) {
                log("Hook RegionSamplingImageView#g(boolean) failed: " + t);
            }
        }

        Class<?> animCls = XposedHelpers.findClassIfExists(ANIM_LISTENER_CLASS, cl);
        if (animCls == null) {
            log("Class NOT found: " + ANIM_LISTENER_CLASS);
        } else {
            try {
                XposedHelpers.findAndHookMethod(animCls, "onComplete", Object.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (hasOpenedInVideoLandscape && "transform".equals(String.valueOf(param.args[0]))) {
                            scheduleUnlockAfterClose("d$d#onComplete", 60L);
                        }
                    }
                });
                log("Hooked sidebar.d$d#onComplete()");
            } catch (Throwable t) {
                log("Hook sidebar.d$d#onComplete() failed: " + t);
            }
        }
    }

    private static void scheduleUnlockAfterClose(final String source, long delayMs) {
        Handler h = getMainHandler();
        if (h == null) {
            log("scheduleUnlockAfterClose skipped: mainLooper is null");
            return;
        }
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                unlockHandleAfterClose(source);
            }
        }, delayMs);
    }

    /**
     * 侧边栏收起后在主线程安全检查滑条状态，不再破坏 WRAP_CONTENT 或暴力清零触摸控制器字段。
     */
    private static void unlockHandleAfterClose(String source) {
        if (!hasOpenedInVideoLandscape || Boolean.TRUE.equals(IN_RESTORE.get())) {
            return;
        }
        Object dock = dockServiceRef.get();
        Object ctrl = sidebarCtrlRef.get();
        if (dock == null || ctrl == null) {
            return;
        }
        if (!isVideoToolboxMode(dock) || !isLandscape(dock)) {
            hasOpenedInVideoLandscape = false;
            return;
        }
        if (isSidebarExpanded(ctrl)) {
            return;
        }

        IN_RESTORE.set(Boolean.TRUE);
        try {
            try {
                XposedHelpers.callMethod(ctrl, "K", Boolean.FALSE);
            } catch (Throwable t) {
                log("ctrl#K(false) failed: " + t);
            }

            Object handleObj = XposedHelpers.callMethod(ctrl, "y");
            if (handleObj instanceof View) {
                View handleView = (View) handleObj;
                handleView.setVisibility(View.VISIBLE);
                handleView.setEnabled(true);
                handleView.setAlpha(1.0f);
                handleView.setTranslationX(0f);
                handleView.setTranslationY(0f);
            }

            Object boxObj = XposedHelpers.callMethod(ctrl, "B");
            if (boxObj instanceof View) {
                View boxView = (View) boxObj;
                boxView.setVisibility(View.VISIBLE);
                boxView.setEnabled(true);
                boxView.setAlpha(1.0f);
                boxView.setTranslationX(0f);
                boxView.setTranslationY(0f);
            }

            Object rootObj = XposedHelpers.callMethod(ctrl, "w");
            View rootView = (rootObj instanceof View) ? (View) rootObj : null;
            String wlpInfo = "null";
            if (rootView != null) {
                rootView.setVisibility(View.VISIBLE);
                rootView.setEnabled(true);
                if (rootView.getLayoutParams() instanceof WindowManager.LayoutParams) {
                    WindowManager.LayoutParams wlp =
                            (WindowManager.LayoutParams) rootView.getLayoutParams();
                    boolean changed = false;

                    if ((wlp.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0) {
                        wlp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                        changed = true;
                    }
                    if (changed && rootView.isAttachedToWindow()) {
                        WindowManager wm = (WindowManager) rootView.getContext()
                                .getSystemService(Context.WINDOW_SERVICE);
                        if (wm != null) {
                            wm.updateViewLayout(rootView, wlp);
                        }
                    }
                    wlpInfo = "x=" + wlp.x + ",y=" + wlp.y
                            + ",w=" + wlp.width + ",h=" + wlp.height
                            + ",gravity=0x" + Integer.toHexString(wlp.gravity)
                            + ",flags=0x" + Integer.toHexString(wlp.flags);
                }
            }

            if (UNLOCK_LOG_COUNT.incrementAndGet() <= 15) {
                log("Unlocked via " + source + " [" + wlpInfo + "]");
            }
        } catch (Throwable t) {
            log("unlockHandleAfterClose error: " + t);
        } finally {
            IN_RESTORE.set(Boolean.FALSE);
        }
    }

    private static void logTouchControllerBooleans(String tag) {
        Object touchObj = sidebarTouchRef.get();
        if (touchObj == null) {
            return;
        }
        try {
            StringBuilder sb = new StringBuilder();
            Field[] fields = touchObj.getClass().getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                Field f = fields[i];
                if (f.getType() == boolean.class) {
                    f.setAccessible(true);
                    if (sb.length() > 0) {
                        sb.append(", ");
                    }
                    sb.append(f.getName()).append('=').append(f.getBoolean(touchObj));
                }
            }
            log("sidebar.k booleans (" + tag + "): " + sb);
        } catch (Throwable t) {
            log("logTouchControllerBooleans error: " + t);
        }
    }

    private static void probeModes(Object dockService) {
        if (dockService == null) {
            return;
        }
        StringBuilder sb = new StringBuilder("z0 probe in landscape: ");
        for (int m = 0; m <= 6; m++) {
            try {
                Object res = XposedHelpers.callMethod(dockService, "z0", Integer.valueOf(m));
                if (m > 0) {
                    sb.append(", ");
                }
                sb.append(m).append('=').append(res);
            } catch (Throwable t) {
                sb.append(m).append("=ERR");
                break;
            }
        }
        log(sb.toString());
    }

    private static void dumpCandidateMethods(Class<?> cls, String name) {
        try {
            StringBuilder noArgBool = new StringBuilder();
            StringBuilder intArgBool = new StringBuilder();
            Method[] methods = cls.getDeclaredMethods();
            for (int i = 0; i < methods.length; i++) {
                Method m = methods[i];
                if (m.getReturnType() != boolean.class) {
                    continue;
                }
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length == 0) {
                    if (noArgBool.length() > 0) {
                        noArgBool.append(',');
                    }
                    noArgBool.append(m.getName());
                } else if (pts.length == 1 && pts[0] == int.class) {
                    if (intArgBool.length() > 0) {
                        intArgBool.append(',');
                    }
                    intArgBool.append(m.getName());
                }
            }
            log(name + " boolean() methods: " + noArgBool);
            log(name + " boolean(int) methods: " + intArgBool);
        } catch (Throwable t) {
            log("dumpCandidateMethods failed: " + t);
        }
    }

    private static boolean isSidebarExpanded(Object ctrl) {
        try {
            Object res = XposedHelpers.callMethod(ctrl, "H");
            return res instanceof Boolean && ((Boolean) res).booleanValue();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isVideoToolboxMode(Object dockService) {
        if (dockService == null) {
            return false;
        }
        try {
            Object res = XposedHelpers.callMethod(
                    dockService, "z0", Integer.valueOf(MODE_VIDEO_TOOLBOX));
            return res instanceof Boolean && ((Boolean) res).booleanValue();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isLandscape(Object dockService) {
        try {
            Context ctx = (dockService instanceof Context)
                    ? (Context) dockService
                    : AndroidAppHelper.currentApplication();
            if (ctx == null) {
                ctx = AndroidAppHelper.currentApplication();
            }
            if (ctx == null) {
                return false;
            }

            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
                if (display != null) {
                    int rot = display.getRotation();
                    if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
                        return true;
                    }
                    if (rot == Surface.ROTATION_0 || rot == Surface.ROTATION_180) {
                        return false;
                    }
                }
            }

            Configuration cfg = ctx.getResources().getConfiguration();
            return cfg != null && cfg.orientation == Configuration.ORIENTATION_LANDSCAPE;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void log(String msg) {
        String line = TAG + msg;
        try {
            XposedBridge.log(line);
        } catch (Throwable ignored) {
        }
        writeLogToFile(line);
    }

    private static File resolveLogFile() {
        try {
            Context ctx = AndroidAppHelper.currentApplication();
            if (ctx != null && ctx.getCacheDir() != null) {
                return new File(ctx.getCacheDir(), LOG_FILE_NAME);
            }
        } catch (Throwable ignored) {
        }
        File f = new File(FALLBACK_LOG_PATH);
        File parent = f.getParentFile();
        if (parent != null && (parent.exists() || parent.mkdirs())) {
            return f;
        }
        return new File(FALLBACK_DE_LOG_PATH);
    }

    private static void writeLogToFile(String line) {
        synchronized (LOG_LOCK) {
            BufferedWriter bw = null;
            try {
                File f = resolveLogFile();
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                boolean append = !(f.exists() && f.length() > MAX_LOG_BYTES);
                String ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
                bw = new BufferedWriter(new FileWriter(f, append));
                bw.write(ts + " " + line);
                bw.newLine();
                bw.flush();
            } catch (Throwable ignored) {
            } finally {
                if (bw != null) {
                    try {
                        bw.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }
}
