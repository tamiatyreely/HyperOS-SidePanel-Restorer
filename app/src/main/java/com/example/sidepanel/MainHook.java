package com.example.sidepanel;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.res.Configuration;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * HyperOS 4 视频工具箱横屏原生左上角透明滑动条恢复模块（完整无限次呼出修复版）。
 */
public final class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "[SP-RESTORE] ";
    private static final String TARGET_PKG = "com.miui.securitycenter";

    private static final String DOCK_SERVICE_CLASS =
            "com.miui.gamebooster.service.DockWindowManagerService";
    private static final String SIDEBAR_TOUCH_CLASS = "com.miui.dock.sidebar.k";
    private static final String SIDEBAR_CTRL_CLASS = "com.miui.dock.sidebar.p";

    private static final int MODE_VIDEO_TOOLBOX = 3;

    private static final ThreadLocal<Boolean> IN_HOOK = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final AtomicInteger LOG_COUNT = new AtomicInteger(0);

    private static volatile WeakReference<Object> dockServiceRef = new WeakReference<Object>(null);
    private static volatile WeakReference<Object> sidebarCtrlRef = new WeakReference<Object>(null);
    private static volatile WeakReference<Object> sidebarTouchRef = new WeakReference<Object>(null);

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) {
        if (!TARGET_PKG.equals(lp.packageName)) {
            return;
        }
        if (lp.processName != null && !lp.processName.endsWith(":ui")) {
            return;
        }

        hookDockWindowManagerService(lp.classLoader);
        hookSidebarController(lp.classLoader);
        hookSidebarTouchReset(lp.classLoader);
    }

    /**
     * 1. 放行 DockWindowManagerService#j2()，并缓存服务实例
     */
    private static void hookDockWindowManagerService(ClassLoader cl) {
        try {
            Class<?> dockCls = XposedHelpers.findClassIfExists(DOCK_SERVICE_CLASS, cl);
            if (dockCls == null) {
                return;
            }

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

            // 防止横屏状态下配置刷新后坐标或状态被错误重置
            XposedHelpers.findAndHookMethod(dockCls, "f2", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    dockServiceRef = new WeakReference<Object>(param.thisObject);
                    ensureTopLeftHandleReady();
                }
            });

            XposedBridge.log(TAG + "Hooked DockWindowManagerService in :ui");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Hook DockWindowManagerService failed: " + t);
        }
    }

    /**
     * 2. 监听并修复侧边栏控制器 com.miui.dock.sidebar.p
     */
    private static void hookSidebarController(ClassLoader cl) {
        try {
            Class<?> ctrlCls = XposedHelpers.findClassIfExists(SIDEBAR_CTRL_CLASS, cl);
            if (ctrlCls == null) {
                return;
            }

            // 捕获 p 实例并纠正横屏 Y 坐标（横屏左上角必须为 0，不能是竖屏的 770）
            XposedHelpers.findAndHookMethod(ctrlCls, "a0", int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sidebarCtrlRef = new WeakReference<Object>(param.thisObject);
                    Object dock = dockServiceRef.get();
                    if (isVideoToolboxMode(dock) && isLandscape()) {
                        int y = (Integer) param.args[0];
                        if (y > 100) {
                            param.args[0] = 0;
                        }
                    }
                }
            });

            // 当 p#W(false) 收起侧边栏时，记录状态并确保滑条恢复可交互
            XposedHelpers.findAndHookMethod(ctrlCls, "W", boolean.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sidebarCtrlRef = new WeakReference<Object>(param.thisObject);
                    boolean expanded = (Boolean) param.args[0];
                    if (!expanded) {
                        resetTouchStateAfterCollapse();
                        ensureTopLeftHandleReady();
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Hook sidebar.p failed: " + t);
        }
    }

    /**
     * 3. 修复触摸控制器 com.miui.dock.sidebar.k 在侧边栏收起后的状态锁
     */
    private static void hookSidebarTouchReset(ClassLoader cl) {
        try {
            Class<?> touchCls = XposedHelpers.findClassIfExists(SIDEBAR_TOUCH_CLASS, cl);
            if (touchCls == null) {
                return;
            }

            XposedBridge.findAndHookMethod(touchCls, "u", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sidebarTouchRef = new WeakReference<Object>(param.thisObject);
                }
            });

            XposedHelpers.findAndHookMethod(touchCls, "q", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sidebarTouchRef = new WeakReference<Object>(param.thisObject);
                    resetTouchStateAfterCollapse();
                    ensureTopLeftHandleReady();
                    if (LOG_COUNT.incrementAndGet() <= 10) {
                        XposedBridge.log(TAG + "Reset sidebar touch state after collapse");
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Hook sidebar.k failed: " + t);
        }
    }

    /**
     * 复位触摸处理器 k 中的触发锁标志，避免第二次滑动被忽略
     */
    private static void resetTouchStateAfterCollapse() {
        Object dock = dockServiceRef.get();
        if (!isVideoToolboxMode(dock) || !isLandscape()) {
            return;
        }
        Object touchObj = sidebarTouchRef.get();
        if (touchObj == null) {
            return;
        }
        try {
            for (Field f : touchObj.getClass().getDeclaredFields()) {
                if (f.getType() == boolean.class) {
                    f.setAccessible(true);
                    if (f.getBoolean(touchObj)) {
                        f.setBoolean(touchObj, false);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 确保侧边栏收起后，原生左上角滑条（RegionSamplingImageView）恢复可见与可触摸状态
     */
    private static void ensureTopLeftHandleReady() {
        Object dock = dockServiceRef.get();
        Object ctrl = sidebarCtrlRef.get();
        if (dock == null || ctrl == null) {
            return;
        }
        if (!isVideoToolboxMode(dock) || !isLandscape()) {
            return;
        }
        try {
            // 强制将滑条归位到左上角并重新显示
            XposedHelpers.callMethod(ctrl, "a0", 0);
            Object handleView = XposedHelpers.callMethod(ctrl, "y");
            if (handleView instanceof View) {
                View v = (View) handleView;
                v.setVisibility(View.VISIBLE);
                v.setEnabled(true);
                v.setAlpha(1.0f);
                XposedHelpers.callMethod(handleView, "g", false);
            }
        } catch (Throwable ignored) {
        }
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
