package com.example.sidepanel;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.res.Configuration;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * HyperOS 4 视频工具箱横屏原生左上角透明滑动条恢复模块（纯原生解锁版）。
 *
 * 原理（基于 OS4.0.0.12.XNBCNXM 运行日志）：
 * 1. 视频工具箱前台激活时，DockWindowManagerService 处于模式 3（z0(3) == true）。
 * 2. 横屏状态下，DockWindowManagerService 通过 j2() 判断是否显示左上角原生透明滑动条
 *    （RegionSamplingImageView + com.miui.dock.sidebar.f）。
 * 3. 仅在「视频工具箱模式 (z0(3) == true) + 当前为横屏」时将 j2() 放行为 true，
 *    既完整恢复与游戏工具箱一致的原生左上角透明滑动条，又不影响竖屏表现。
 */
public final class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "[SP-RESTORE] ";
    private static final String TARGET_PKG = "com.miui.securitycenter";
    private static final String DOCK_SERVICE_CLASS =
            "com.miui.gamebooster.service.DockWindowManagerService";
    private static final int MODE_VIDEO_TOOLBOX = 3;

    private static final ThreadLocal<Boolean> IN_HOOK = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final AtomicInteger UNLOCK_LOG_COUNT = new AtomicInteger(0);

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) {
        if (!TARGET_PKG.equals(lp.packageName)) {
            return;
        }

        // DockWindowManagerService 运行在 com.miui.securitycenter:ui 进程中
        if (lp.processName != null && !lp.processName.endsWith(":ui")) {
            return;
        }

        try {
            Class<?> dockCls = XposedHelpers.findClassIfExists(DOCK_SERVICE_CLASS, lp.classLoader);
            if (dockCls == null) {
                XposedBridge.log(TAG + "DockWindowManagerService not found in " + lp.processName);
                return;
            }

            XposedHelpers.findAndHookMethod(dockCls, "j2", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(IN_HOOK.get())) {
                        return;
                    }
                    // 若原生已返回 true（如游戏模式），直接保持原样
                    Object orig = param.getResult();
                    if (orig instanceof Boolean && ((Boolean) orig).booleanValue()) {
                        return;
                    }

                    IN_HOOK.set(Boolean.TRUE);
                    try {
                        if (isVideoToolboxMode(param.thisObject) && isLandscape()) {
                            param.setResult(Boolean.TRUE);
                            if (UNLOCK_LOG_COUNT.incrementAndGet() <= 5) {
                                XposedBridge.log(TAG + "Unlocked native top-left bar for VideoToolbox in landscape");
                            }
                        }
                    } finally {
                        IN_HOOK.set(Boolean.FALSE);
                    }
                }
            });

            XposedBridge.log(TAG + "Hooked DockWindowManagerService#j2() in " + lp.processName);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Hook failed: " + t);
        }
    }

    /**
     * 调用原生 DockWindowManagerService#z0(3) 判断当前是否处于视频工具箱模式
     */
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

    /**
     * 判断当前屏幕是否处于横屏（90° 或 270°）
     */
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
