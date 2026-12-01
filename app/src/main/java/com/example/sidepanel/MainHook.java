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
 * HyperOS 4 视频工具箱横屏原生左上角透明滑动条恢复模块（无限次呼出修复版）。
 *
 * 修复说明（基于 OS4.0.0.12.XNBCNXM 实机日志）：
 * 1. 横屏进入视频工具箱（模式 3）时，放行 DockWindowManagerService#j2() 显示原生左上角透明滑条。
 * 2. 侧边栏展开时，原生框架将悬浮窗（com.miui.dock.sidebar.p#w()）扩展为全屏以承接面板与外部点击关闭。
 * 3. 侧边栏关闭动画结束（RegionSamplingImageView#g(false) / d$d#onComplete）后，
 *    原生代码仅在游戏模式（模式 1）下调用 DockWindowManagerService#v2() 将悬浮窗收缩回左上角滑条热区；
 *    视频工具箱模式下因跳过 v2()，导致悬浮窗保持全屏/不可触摸状态，第二次无法再滑动呼出。
 * 4. 本模块在侧边栏收起完成后自动补调 v2()，并兜底恢复悬浮窗窗口尺寸与可触摸标志。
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

            // 2. 配置刷新后，若侧边栏未展开则确保滑条处于左上角就绪态
            XposedHelpers.findAndHookMethod(dockCls, "f2", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        dockServiceRef = new WeakReference<Object>(param.thisObject);
                    }
                    restoreHandleWindowAfterCollapse("f2");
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
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.thisObject != null) {
                            sidebarTouchRef = new WeakReference<Object>(param.thisObject);
                        }
                    }
                });
            }

            // 关键节点 1：侧边栏收起动画末端调用 RegionSamplingImageView#g(false)
            Class<?> handleCls = XposedHelpers.findClassIfExists(HANDLE_VIEW_CLASS, cl);
            if (handleCls != null) {
                XposedHelpers.findAndHookMethod(handleCls, "g", boolean.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        boolean arg = ((Boolean) param.args[0]).booleanValue();
                        if (!arg) {
                            restoreHandleWindowAfterCollapse("RegionSamplingImageView#g(false)");
                        }
                    }
                });
            }

            // 关键节点 2：动画回调 d$d#onComplete("transform")
            Class<?> animCls = XposedHelpers.findClassIfExists(ANIM_LISTENER_CLASS, cl);
            if (animCls != null) {
                XposedHelpers.findAndHookMethod(animCls, "onComplete", Object.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if ("transform".equals(String.valueOf(param.args[0]))) {
                            restoreHandleWindowAfterCollapse("d$d#onComplete");
                        }
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Hook collapse restore failed: " + t);
        }
    }

    /**
     * 侧边栏收起完成后，复刻游戏模式收起尾声逻辑：
     * 调用 DockWindowManagerService#v2() 收缩全屏悬浮窗回左上角滑条热区，并校验窗口可触摸状态。
     */
    private static void restoreHandleWindowAfterCollapse(String source) {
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
        // 如果侧边栏当前正处于展开状态，绝对不要收缩窗口
        if (isSidebarExpanded(ctrl)) {
            return;
        }

        IN_RESTORE.set(Boolean.TRUE);
        try {
            // 1. 复位触摸控制器 k 中的锁定布尔值
            resetTouchControllerFlags();

            // 2. 补调游戏模式下收起动画结束时调用的 DockWindowManagerService#v2()
            try {
                XposedHelpers.callMethod(dock, "v2");
            } catch (Throwable ignored) {
            }

            // 3. 确保滑条位置归零、View 可见，且 WindowManager 窗口已收缩为左上角滑条热区并可接收触摸
            XposedHelpers.callMethod(ctrl, "a0", Integer.valueOf(0));

            Object handleObj = XposedHelpers.callMethod(ctrl, "y");
            View handleView = (handleObj instanceof View) ? (View) handleObj : null;
            if (handleView != null) {
                handleView.setVisibility(View.VISIBLE);
                handleView.setEnabled(true);
                handleView.setAlpha(1.0f);
            }

            Object rootObj = XposedHelpers.callMethod(ctrl, "w");
            View rootView = (rootObj instanceof View) ? (View) rootObj : null;
            if (rootView != null) {
                rootView.setVisibility(View.VISIBLE);
                rootView.setEnabled(true);

                if (rootView.getLayoutParams() instanceof WindowManager.LayoutParams) {
                    WindowManager.LayoutParams wlp =
                            (WindowManager.LayoutParams) rootView.getLayoutParams();
                    int beforeW = wlp.width;
                    int beforeH = wlp.height;
                    int beforeFlags = wlp.flags;

                    boolean notTouchable =
                            (wlp.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0;
                    boolean badSize = (wlp.width <= 0 || wlp.width > 300
                            || wlp.height <= 0 || wlp.height > 600);

                    if (notTouchable || badSize) {
                        Context ctx = rootView.getContext();
                        int targetW = (handleView != null && handleView.getWidth() > 0)
                                ? handleView.getWidth() : dp(ctx, 34);
                        int targetH = (handleView != null && handleView.getHeight() > 0)
                                ? handleView.getHeight() : dp(ctx, 118);

                        wlp.width = targetW;
                        wlp.height = targetH;
                        wlp.x = 0;
                        wlp.y = 0;
                        wlp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                        wlp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;

                        WindowManager wm =
                                (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                        if (wm != null && rootView.isAttachedToWindow()) {
                            wm.updateViewLayout(rootView, wlp);
                        }
                    }

                    if (RESTORE_LOG_COUNT.incrementAndGet() <= 12) {
                        XposedBridge.log(TAG + "Restored via " + source
                                + " wlp(" + beforeW + "x" + beforeH + "-> " + wlp.width + "x" + wlp.height
                                + ", flags=0x" + Integer.toHexString(beforeFlags)
                                + "->0x" + Integer.toHexString(wlp.flags) + ")");
                    }
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "restoreHandleWindowAfterCollapse error: " + t);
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
            Object res = XposedHelpers.callMethod(dockService, "z0", Integer.valueOf(MODE_VIDEO_TOOLBOX));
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
