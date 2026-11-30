package com.example.sidepanel;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.res.Configuration;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * HyperOS 4 视频工具箱横屏原生左上角透明滑动条恢复模块
 * （带展开/收起状态链精简追踪，用于定位第二次无法滑出的状态锁）
 */
public final class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "[SP-RESTORE] ";
    private static final String TARGET_PKG = "com.miui.securitycenter";
    private static final String DOCK_SERVICE_CLASS =
            "com.miui.gamebooster.service.DockWindowManagerService";
    private static final int MODE_VIDEO_TOOLBOX = 3;

    private static final String[] TRACE_CLASSES = {
            "com.miui.gamebooster.service.DockWindowManagerService",
            "com.miui.gamebooster.service.DockWindowManagerService$SidebarOverlayBinder",
            "com.miui.dock.sidebar.k",
            "com.miui.dock.sidebar.p",
            "com.miui.dock.sidebar.d",
            "com.miui.dock.sidebar.e",
            "com.miui.dock.sidebar.RegionSamplingImageView"
    };

    private static final ThreadLocal<Boolean> IN_HOOK = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final ConcurrentHashMap<String, AtomicInteger> CALL_COUNTS =
            new ConcurrentHashMap<String, AtomicInteger>();

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) {
        if (!TARGET_PKG.equals(lp.packageName)) {
            return;
        }

        if (lp.processName != null && !lp.processName.endsWith(":ui")) {
            return;
        }

        hookJ2Unlock(lp.classLoader);
        hookLifecycleTrace(lp.classLoader);
    }

    private static void hookJ2Unlock(ClassLoader cl) {
        try {
            Class<?> dockCls = XposedHelpers.findClassIfExists(DOCK_SERVICE_CLASS, cl);
            if (dockCls == null) {
                return;
            }

            XposedHelpers.findAndHookMethod(dockCls, "j2", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(IN_HOOK.get())) {
                        return;
                    }
                    Object orig = param.getResult();
                    if (orig instanceof Boolean && ((Boolean) orig).booleanValue()) {
                        return;
                    }

                    IN_HOOK.set(Boolean.TRUE);
                    try {
                        if (isVideoToolboxMode(param.thisObject) && isLandscape()) {
                            param.setResult(Boolean.TRUE);
                        }
                    } finally {
                        IN_HOOK.set(Boolean.FALSE);
                    }
                }
            });

            XposedBridge.log(TAG + "Hooked j2() in :ui");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Hook j2() failed: " + t);
        }
    }

    private static void hookLifecycleTrace(ClassLoader cl) {
        for (String clsName : TRACE_CLASSES) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(clsName, cl);
                if (cls == null) {
                    continue;
                }
                for (final Method m : cls.getDeclaredMethods()) {
                    int mod = m.getModifiers();
                    if (Modifier.isAbstract(mod) || Modifier.isNative(mod) || m.isSynthetic()) {
                        continue;
                    }
                    final String mn = m.getName();
                    // 跳过高频动画帧与重复 getter，只保留状态切换与手势判定
                    if (isNoisy(mn)) {
                        continue;
                    }
                    final String sig = cls.getSimpleName() + "#" + mn + "(" + paramNames(m) + ")";
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            AtomicInteger c = CALL_COUNTS.get(sig);
                            if (c == null) {
                                AtomicInteger n = new AtomicInteger(0);
                                AtomicInteger old = CALL_COUNTS.putIfAbsent(sig, n);
                                c = old != null ? old : n;
                            }
                            int count = c.incrementAndGet();
                            if (count <= 25) {
                                XposedBridge.log(TAG + "#" + count + " " + sig
                                        + " args=" + formatArgs(param.args)
                                        + " => " + formatVal(param.getResult()));
                            }
                        }
                    });
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isNoisy(String mn) {
        return mn.equals("N0") || mn.equals("Y0") || mn.equals("B")
                || mn.equals("C") || mn.equals("n") || mn.equals("o")
                || mn.equals("w") || mn.equals("x") || mn.equals("y")
                || mn.equals("J") || mn.equals("L") || mn.equals("s")
                || mn.equals("m") || mn.equals("l") || mn.equals("i")
                || mn.equals("j") || mn.equals("h") || mn.equals("draw")
                || mn.equals("onDraw") || mn.equals("onMeasure") || mn.equals("onLayout")
                || mn.equals("toString") || mn.equals("hashCode") || mn.equals("equals")
                || mn.startsWith("access$") || mn.startsWith("lambda$");
    }

    private static String paramNames(Method m) {
        Class<?>[] ps = m.getParameterTypes();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ps.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(ps[i].getSimpleName());
        }
        return sb.toString();
    }

    private static String formatArgs(Object[] args) {
        if (args == null || args.length == 0) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(formatVal(args[i]));
        }
        return sb.append(']').toString();
    }

    private static String formatVal(Object o) {
        if (o == null) return "null";
        if (o instanceof Boolean || o instanceof Number) return String.valueOf(o);
        if (o instanceof CharSequence) return "\"" + o + "\"";
        if (o instanceof MotionEvent) {
            MotionEvent e = (MotionEvent) o;
            return "ME(act=" + e.getActionMasked() + ",x=" + Math.round(e.getRawX()) + ",y=" + Math.round(e.getRawY()) + ")";
        }
        if (o instanceof View) {
            View v = (View) o;
            return v.getClass().getSimpleName() + "(vis=" + v.getVisibility() + ",w=" + v.getWidth() + ",h=" + v.getHeight() + ")";
        }
        return o.getClass().getSimpleName();
    }

    private static boolean isVideoToolboxMode(Object dockService) {
        if (dockService == null) {
            return false;
        }
        try {
            Object res = XposedHelpers.callMethod(dockService, "z0", MODE_VIDEO_TOOLBOX);
            return res instanceof Boolean && ((Boolean) res).booleanValue();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean isLandscape() {
        try {
            Context ctx = AndroidAppHelper.currentApplication();
            if (ctx == null) {
                return false;
            }
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                Display display = wm.getDefaultDisplay();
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
}
