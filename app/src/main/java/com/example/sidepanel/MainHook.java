package com.example.sidepanel;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;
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
 * HyperOS 4 视频工具箱横屏原生左上角透明滑动条恢复模块。
 *
 * 1. 放行 DockWindowManagerService#j2()，恢复横屏视频工具箱原生左上角透明滑条。
 * 2. 侧边栏实际展开并收起后，隐藏残留的透明全屏面板容器 p#B() 并复位触摸状态，
 *    避免透明面板遮挡左上角滑条导致第二次无法滑动。
 */
public final class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "[SP-RESTORE] ";
    private static final String TARGET_PKG = "com.miui.securitycenter";

    private static final String DOCK_SERVICE_CLASS =
            "com.miui.gamebooster.service.DockWindowManagerService";
    private static final String SIDEBAR_CTRL_CLASS = "com.miui.dock.sidebar.p";
    private static final String SIDEBAR_TOUCH_CLASS = "com.miui.dock.sidebar.k";
    private static final String HANDLE_VIEW_CLASS =
            "com.miui.dock.sidebar.RegionSamplingImageView";
    private static final String ANIM_LISTENER_CLASS = "com.miui.dock.sidebar.d$d";

    private static final int MODE_VIDEO_TOOLBOX = 3;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static final ThreadLocal<Boolean> IN_HOOK = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final ThreadLocal<Boolean> IN_CLEANUP = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final AtomicInteger LOG_COUNT = new AtomicInteger(0);

    private static volatile WeakReference<Object> dockServiceRef = new WeakReference<Object>(null);
    private static volatile WeakReference<Object> sidebarCtrlRef = new WeakReference<Object>(null);
    private static volatile WeakReference<Object> sidebarTouchRef = new WeakReference<Object>(null);
    private static volatile boolean hasOpenedOnce = false;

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
        hookSidebarTouchAndCollapse(lp.classLoader);
    }

    private static void hookDockWindowManagerService(ClassLoader cl) {
        try {
            Class<?> dockCls = XposedHelpers.findClassIfExists(DOCK_SERVICE_CLASS, cl);
            if (dockCls == null) {
                return;
            }

            // 放行横屏视频工具箱模式下的左上角透明滑条开关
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

            XposedBridge.log(TAG + "Hooked DockWindowManagerService#j2() in :ui");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Hook DockWindowManagerService failed: " + t);
        }
    }

    private static void hookSidebarController(ClassLoader cl) {
        try {
            Class<?> ctrlCls = XposedHelpers.findClassIfExists(SIDEBAR_CTRL_CLASS, cl);
            if (ctrlCls == null) {
                return;
            }

            // 捕获控制器 p 实例，并纠正横屏下 Y 坐标（避免变成竖屏的 770）
            XposedHelpers.findAndHookMethod(ctrlCls, "a0", int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        sidebarCtrlRef = new WeakReference<Object>(param.thisObject);
                    }
                    Object dock = dockServiceRef.get();
                    if (isVideoToolboxMode(dock) && isLandscape()) {
                        int y = ((Integer) param.args[0]).intValue();
                        if (y > 100) {
                            param.args[0] = Integer.valueOf(0);
                        }
                    }
                }
            });

            // 监听侧边栏展开/收起状态切换
            XposedHelpers.findAndHookMethod(ctrlCls, "W", boolean.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        sidebarCtrlRef = new WeakReference<Object>(param.thisObject);
                    }
                    boolean expanded = ((Boolean) param.args[0]).booleanValue();
                    if (expanded) {
                        hasOpenedOnce = true;
                    } else if (hasOpenedOnce) {
                        scheduleCleanup("p#W(false)");
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Hook sidebar.p failed: " + t);
        }
    }

    private static void hookSidebarTouchAndCollapse(ClassLoader cl) {
        try {
            Class<?> touchCls = XposedHelpers.findClassIfExists(SIDEBAR_TOUCH_CLASS, cl);
            if (touchCls != null) {
                XposedHelpers.findAndHookMethod(touchCls, "u", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.thisObject != null) {
                            sidebarTouchRef = new WeakReference<Object>(param.thisObject);
                        }
                        hasOpenedOnce = true;
                    }
                });

                XposedHelpers.findAndHookMethod(touchCls, "q", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.thisObject != null) {
                            sidebarTouchRef = new WeakReference<Object>(param.thisObject);
                        }
                        if (hasOpenedOnce) {
                            resetTouchControllerFlags();
                            scheduleCleanup("k#q()");
                        }
                    }
                });
            }

            // 关闭动画结束时会调用 RegionSamplingImageView#g(false)
            Class<?> handleCls = XposedHelpers.findClassIfExists(HANDLE_VIEW_CLASS, cl);
            if (handleCls != null) {
                XposedHelpers.findAndHookMethod(handleCls, "g", boolean.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        boolean arg = ((Boolean) param.args[0]).booleanValue();
                        if (!arg && hasOpenedOnce) {
                            cleanupAfterSidebarClose("RegionSamplingImageView#g(false)");
                        }
                    }
                });
            }

            Class<?> animCls = XposedHelpers.findClassIfExists(ANIM_LISTENER_CLASS, cl);
            if (animCls != null) {
                XposedHelpers.findAndHookMethod(animCls, "onComplete", Object.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (hasOpenedOnce && "transform".equals(String.valueOf(param.args[0]))) {
                            cleanupAfterSidebarClose("d$d#onComplete");
                        }
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Hook collapse cleanup failed: " + t);
        }
    }

    private static void scheduleCleanup(final String source) {
        MAIN_HANDLER.postDelayed(new Runnable() {
            @Override
            public void run() {
                cleanupAfterSidebarClose(source);
            }
        }, 380L);
    }

    /**
     * 侧边栏实际展开并关闭后，清理透明残留的全屏面板 p#B()，绝不调用 p#N() 或 v2() 销毁滑条。
     */
    private static void cleanupAfterSidebarClose(String source) {
        if (!hasOpenedOnce || Boolean.TRUE.equals(IN_CLEANUP.get())) {
            return;
        }
        Object dock = dockServiceRef.get();
        Object ctrl = sidebarCtrlRef.get();
        if (dock == null || ctrl == null) {
            return;
        }
        if (!isVideoToolboxMode(dock) || !isLandscape()) {
            return;
        }
        if (isSidebarExpanded(ctrl)) {
            return;
        }

        IN_CLEANUP.set(Boolean.TRUE);
        try {
            resetTouchControllerFlags();

            try {
                XposedHelpers.callMethod(ctrl, "K", Boolean.FALSE);
            } catch (Throwable ignored) {
            }

            // 隐藏透明全屏面板容器 p#B()，防止 alpha=0 的全屏层继续拦截触摸事件
            int panelVisBefore = -1;
            try {
                Object panelObj = XposedHelpers.callMethod(ctrl, "B");
                if (panelObj instanceof View) {
                    View panelView = (View) panelObj;
                    panelVisBefore = panelView.getVisibility();
                    if (panelView.getVisibility() == View.VISIBLE) {
                        panelView.setVisibility(View.GONE);
                    }
                }
            } catch (Throwable ignored) {
            }

            // 确保左上角滑条 View（p#y()）与滑条窗口根视图（p#w()）保持可见且可接收触摸
            Object handleObj = XposedHelpers.callMethod(ctrl, "y");
            if (handleObj instanceof View) {
                View hv = (View) handleObj;
                if (hv.getVisibility() != View.VISIBLE) {
                    hv.setVisibility(View.VISIBLE);
                }
                hv.setEnabled(true);
            }

            Object rootObj = XposedHelpers.callMethod(ctrl, "w");
            if (rootObj instanceof View) {
                View rv = (View) rootObj;
                if (rv.getVisibility() != View.VISIBLE) {
                    rv.setVisibility(View.VISIBLE);
                }
                rv.setEnabled(true);
            }

            if (LOG_COUNT.incrementAndGet() <= 10) {
                XposedBridge.log(TAG + "Cleaned up closed panel via " + source
                        + " (panelVisBefore=" + panelVisBefore + ")");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "cleanupAfterSidebarClose error: " + t);
        } finally {
            IN_CLEANUP.set(Boolean.FALSE);
        }
    }

    private static void resetTouchControllerFlags() {
        Object touchObj = sidebarTouchRef.get();
        if (touchObj == null) {
            return;
        }
        try {
            Field[] fields = touchObj.getClass().getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                Field f = fields[i];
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
