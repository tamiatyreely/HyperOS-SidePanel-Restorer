package com.example.sidepanel;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.res.Configuration;
import android.util.TypedValue;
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
 * HyperOS 4 视频工具箱横屏原生左上角透明滑动条恢复模块（无限次呼出完整复位版）。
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

    private static final AtomicInteger RESTORE_LOG_COUNT = new AtomicInteger(0);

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
        hookSidebarTouchAndCollapse(lp.classLoader);
    }

    private static void hookDockWindowManagerService(ClassLoader cl) {
        try {
            Class<?> dockCls = XposedHelpers.findClassIfExists(DOCK_SERVICE_CLASS, cl);
            if (dockCls == null) {
                return;
            }

            // 1. 放行横屏视频工具箱下的左上角透明滑条开关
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

            // 2. 配置更新后，若侧边栏未展开则补全滑条待机复位
            XposedHelpers.findAndHookMethod(dockCls, "f2", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        dockServiceRef = new WeakReference<Object>(param.thisObject);
                    }
                    restoreHandleStateAfterCollapse("f2");
                }
            });

            XposedBridge.log(TAG + "Hooked DockWindowManagerService in :ui");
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

            // 捕获控制器 p 实例，并防止横屏下 Y 坐标被设为竖屏的 770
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

            XposedHelpers.findAndHookMethod(ctrlCls, "W", boolean.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        sidebarCtrlRef = new WeakReference<Object>(param.thisObject);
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
                    }
                });

                XposedHelpers.findAndHookMethod(touchCls, "q", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.thisObject != null) {
                            sidebarTouchRef = new WeakReference<Object>(param.thisObject);
                        }
                        resetTouchControllerFlags();
                    }
                });
            }

            // 关闭动画末端会调用 RegionSamplingImageView#g(false)，但视频模式下漏掉了后续的 p#N() 复位
            Class<?> handleCls = XposedHelpers.findClassIfExists(HANDLE_VIEW_CLASS, cl);
            if (handleCls != null) {
                XposedHelpers.findAndHookMethod(handleCls, "g", boolean.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        boolean arg = ((Boolean) param.args[0]).booleanValue();
                        if (!arg) {
                            restoreHandleStateAfterCollapse("RegionSamplingImageView#g(false)");
                        }
                    }
                });
            }

            Class<?> animCls = XposedHelpers.findClassIfExists(ANIM_LISTENER_CLASS, cl);
            if (animCls != null) {
                XposedHelpers.findAndHookMethod(animCls, "onComplete", Object.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if ("transform".equals(String.valueOf(param.args[0]))) {
                            restoreHandleStateAfterCollapse("d$d#onComplete");
                        }
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Hook collapse restore failed: " + t);
        }
    }

    /**
     * 复刻初次进入横屏时 RegionSamplingImageView#g(false) 之后的完整待机复位链路：
     * p#V() -> p#Q(10000L) -> p#P() -> p#N()，并确保面板容器隐藏、滑条变换归零。
     */
    private static void restoreHandleStateAfterCollapse(String source) {
        if (Boolean.TRUE.equals(IN_RESTORE.get())) {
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

        IN_RESTORE.set(Boolean.TRUE);
        try {
            resetTouchControllerFlags();

            // 1. 补调 DockWindowManagerService#v2() 清理服务侧展开态
            try {
                XposedHelpers.callMethod(dock, "v2");
            } catch (Throwable ignored) {
            }

            // 2. 补齐原生滑条控制器 p 的完整待机复位序列（此前视频模式下在 g(false) 后被跳过）
            XposedHelpers.callMethod(ctrl, "a0", Integer.valueOf(0));
            try {
                XposedHelpers.callMethod(ctrl, "V");
            } catch (Throwable ignored) {
            }
            try {
                XposedHelpers.callMethod(ctrl, "Q", Long.valueOf(10000L));
            } catch (Throwable ignored) {
            }
            try {
                XposedHelpers.callMethod(ctrl, "P");
            } catch (Throwable ignored) {
            }
            try {
                XposedHelpers.callMethod(ctrl, "N");
            } catch (Throwable ignored) {
            }

            // 3. 确保展开的侧边栏面板容器 p#B() 已彻底隐藏，避免遮挡左上角输入事件
            int panelVisBefore = -1;
            try {
                Object panelObj = XposedHelpers.callMethod(ctrl, "B");
                if (panelObj instanceof View) {
                    View panelView = (View) panelObj;
                    panelVisBefore = panelView.getVisibility();
                    if (panelView.getVisibility() != View.GONE) {
                        panelView.setVisibility(View.GONE);
                    }
                }
            } catch (Throwable ignored) {
            }

            // 4. 复位滑条 View 与根容器 View 的变换属性及窗口触摸标志
            Object handleObj = XposedHelpers.callMethod(ctrl, "y");
            View handleView = (handleObj instanceof View) ? (View) handleObj : null;
            if (handleView != null) {
                handleView.setVisibility(View.VISIBLE);
                handleView.setEnabled(true);
                handleView.setAlpha(1.0f);
                handleView.setTranslationX(0f);
                handleView.setTranslationY(0f);
                handleView.setScaleX(1.0f);
                handleView.setScaleY(1.0f);
            }

            Object rootObj = XposedHelpers.callMethod(ctrl, "w");
            View rootView = (rootObj instanceof View) ? (View) rootObj : null;
            if (rootView != null) {
                rootView.setVisibility(View.VISIBLE);
                rootView.setEnabled(true);
                rootView.setTranslationX(0f);
                rootView.setTranslationY(0f);
                rootView.setScaleX(1.0f);
                rootView.setScaleY(1.0f);

                if (rootView.getLayoutParams() instanceof WindowManager.LayoutParams) {
                    WindowManager.LayoutParams wlp =
                            (WindowManager.LayoutParams) rootView.getLayoutParams();
                    boolean notTouchable =
                            (wlp.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0;
                    boolean badSize = (wlp.width <= 0 || wlp.width > 300
                            || wlp.height <= 0 || wlp.height > 600);

                    if (notTouchable || badSize) {
                        Context ctx = rootView.getContext();
                        wlp.width = (handleView != null && handleView.getWidth() > 0)
                                ? handleView.getWidth() : dp(ctx, 34);
                        wlp.height = (handleView != null && handleView.getHeight() > 0)
                                ? handleView.getHeight() : dp(ctx, 118);
                        wlp.x = 0;
                        wlp.y = 0;
                        wlp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                        wlp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
                    }

                    WindowManager wm = (WindowManager) rootView.getContext()
                            .getSystemService(Context.WINDOW_SERVICE);
                    if (wm != null && rootView.isAttachedToWindow()) {
                        wm.updateViewLayout(rootView, wlp);
                    }
                }
            }

            if (RESTORE_LOG_COUNT.incrementAndGet() <= 10) {
                XposedBridge.log(TAG + "Full handle state reset via " + source
                        + " (panelVisBefore=" + panelVisBefore + ")");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "restoreHandleStateAfterCollapse error: " + t);
        } finally {
            IN_RESTORE.set(Boolean.FALSE);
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

    private static int dp(Context ctx, float value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                ctx.getResources().getDisplayMetrics()
        ));
    }
}
