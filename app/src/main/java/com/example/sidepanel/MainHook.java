package com.example.sidepanel;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.MotionEvent;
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
 */
public final class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "[SP-RESTORE] ";
    private static final String TARGET_PKG = "com.miui.securitycenter";

    private static final String DOCK_SERVICE_CLASS =
            "com.miui.gamebooster.service.DockWindowManagerService";
    private static final String SIDEBAR_CTRL_CLASS = "com.miui.dock.sidebar.p";
    private static final String SIDEBAR_TOUCH_CLASS = "com.miui.dock.sidebar.k";
    private static final String HANDLE_ROOT_CLASS = "com.miui.dock.sidebar.e";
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

    private static final ThreadLocal<Boolean> IN_RESTORE = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final AtomicInteger LOG_COUNT = new AtomicInteger(0);
    private static final AtomicInteger TOUCH_LOG_COUNT = new AtomicInteger(0);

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

            // 放行横屏视频工具箱模式下的左上角原生透明滑动条开关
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

            // 捕获控制器 p 实例，并纠正横屏下 Y 坐标（避免误用竖屏 Y=770）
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
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        sidebarCtrlRef = new WeakReference<Object>(param.thisObject);
                    }
                    boolean expanded = ((Boolean) param.args[0]).booleanValue();
                    if (expanded) {
                        hasOpenedOnce = true;
                    } else if (hasOpenedOnce) {
                        scheduleUnlockAfterClose("p#W(false)");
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
                            scheduleUnlockAfterClose("k#q()");
                        }
                    }
                });
            }

            // 记录第二次滑动时的触摸事件是否成功送达滑条根视图 e
            Class<?> rootCls = XposedHelpers.findClassIfExists(HANDLE_ROOT_CLASS, cl);
            if (rootCls != null) {
                XposedHelpers.findAndHookMethod(
                        rootCls, "onTouch", View.class, MotionEvent.class, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                MotionEvent me = (MotionEvent) param.args[1];
                                if (hasOpenedOnce
                                        && me != null
                                        && me.getActionMasked() == MotionEvent.ACTION_DOWN
                                        && TOUCH_LOG_COUNT.incrementAndGet() <= 6) {
                                    XposedBridge.log(TAG + "2nd+ swipe DOWN received at x="
                                            + Math.round(me.getRawX()) + ", y="
                                            + Math.round(me.getRawY()) + " => " + param.getResult());
                                }
                            }
                        });
            }

            Class<?> handleCls = XposedHelpers.findClassIfExists(HANDLE_VIEW_CLASS, cl);
            if (handleCls != null) {
                XposedHelpers.findAndHookMethod(handleCls, "g", boolean.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        boolean arg = ((Boolean) param.args[0]).booleanValue();
                        if (!arg && hasOpenedOnce) {
                            unlockHandleAfterClose("RegionSamplingImageView#g(false)");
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
                            unlockHandleAfterClose("d$d#onComplete");
                        }
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Hook collapse unlock failed: " + t);
        }
    }

    private static void scheduleUnlockAfterClose(final String source) {
        MAIN_HANDLER.postDelayed(new Runnable() {
            @Override
            public void run() {
                unlockHandleAfterClose(source);
            }
        }, 380L);
    }

    /**
     * 侧边栏收起后解除交互锁定并确保滑条窗口可触摸，绝不隐藏任何滑条父容器。
     */
    private static void unlockHandleAfterClose(String source) {
        if (!hasOpenedOnce || Boolean.TRUE.equals(IN_RESTORE.get())) {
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
            // 1. 复位触摸监听器 k 内部的触发锁标志
            resetTouchControllerFlags();

            // 2. 解除控制器 p 内部在打开/关闭动画期间置为 true 的交互锁 K(false)
            try {
                XposedHelpers.callMethod(ctrl, "K", Boolean.FALSE);
            } catch (Throwable ignored) {
            }

            // 3. 保持滑条本身（p#y()）与父容器（p#B()）可见且变换归零
            Object handleObj = XposedHelpers.callMethod(ctrl, "y");
            View handleView = (handleObj instanceof View) ? (View) handleObj : null;
            if (handleView != null) {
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

            // 4. 校验根窗口 e（p#w()）的 WindowManager.LayoutParams 位置、尺寸与可触摸标志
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
                    if (wlp.x != 0 || wlp.y != 0) {
                        wlp.x = 0;
                        wlp.y = 0;
                        changed = true;
                    }
                    if (wlp.width <= 0 || wlp.width > 300 || wlp.height <= 0 || wlp.height > 600) {
                        wlp.width = 88;
                        wlp.height = 308;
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
                            + ",flags=0x" + Integer.toHexString(wlp.flags);
                }
            }

            if (LOG_COUNT.incrementAndGet() <= 10) {
                XposedBridge.log(TAG + "Unlocked after close via " + source + " [" + wlpInfo + "]");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "unlockHandleAfterClose error: " + t);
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
}
