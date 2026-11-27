package com.example.sidepanel;

import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Enumeration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dalvik.system.DexFile;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * HyperOS 4 视频工具箱横屏左上角透明滑动条恢复模块主入口。
 * 作用域：com.miui.securitycenter（手机管家 / 安全服务）
 */
public final class MainHook implements IXposedHookLoadPackage {

    public static final String TAG = "[SP-RESTORE] ";

    private static final String SECURITY_CENTER_PKG = "com.miui.securitycenter";
    private static final String CLS_VTB_SERVICE = "com.miui.gamebooster.service.VideoToolBoxService";
    private static final String CLS_GAME_SERVICE = "com.miui.gamebooster.service.GameBoosterService";
    private static final String CLS_DOCK_SERVICE = "com.miui.gamebooster.service.DockWindowManagerService";
    private static final String CLS_SIDEBAR_BINDER = "com.miui.gamebooster.service.DockWindowManagerService$SidebarOverlayBinder";

    private static final Set<String> HOOKED_CLASSES = ConcurrentHashMap.newKeySet();
    private static final ExecutorService BG_EXECUTOR = Executors.newSingleThreadExecutor();

    private static final String[] TRIGGER_KEYWORDS = {
            "sidebar", "toolbox", "videobox", "vtb", "slidebar", "slide",
            "dock", "overlay", "panel", "show", "open", "invoke",
            "trigger", "gesture", "drag", "swipe", "line", "region",
            "foreground", "activity", "enter", "exit"
    };

    private static volatile boolean overlayStarted = false;

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) {
        if (!SECURITY_CENTER_PKG.equals(lp.packageName)) {
            return;
        }

        XposedBridge.log(TAG + "Loaded in process=" + lp.processName);

        hookServiceLifecycle(lp, CLS_VTB_SERVICE, true);
        hookServiceLifecycle(lp, CLS_DOCK_SERVICE, true);
        hookServiceLifecycle(lp, CLS_GAME_SERVICE, false);
        hookSidebarBinder(lp);
        hookForegroundInfoListener(lp);

        // 异步扫描侧边栏核心类，避免阻塞安全中心启动
        BG_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                hookImportantMethods(lp, CLS_VTB_SERVICE, true);
                hookImportantMethods(lp, CLS_DOCK_SERVICE, true);
                hookImportantMethods(lp, CLS_SIDEBAR_BINDER, true);
                scanDexForSidebarClasses(lp);
            }
        });
    }

    /**
     * Hook 核心 Service 的生命周期（Android 框架标准方法，不会被混淆）
     */
    private static void hookServiceLifecycle(
            final XC_LoadPackage.LoadPackageParam lp,
            final String className,
            final boolean canHostOverlay) {
        try {
            Class<?> clazz = XposedHelpers.findClassIfExists(className, lp.classLoader);
            if (clazz == null) {
                return;
            }

            XposedHelpers.findAndHookMethod(clazz, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof Service)) {
                        return;
                    }
                    Service service = (Service) param.thisObject;
                    Context appCtx = service.getApplicationContext();
                    Context ctx = appCtx != null ? appCtx : service;

                    NativeSidebarInvoker.get().registerInstance(className, service);
                    NativeSidebarInvoker.get().init(ctx);
                    VtbAllowlistTracker.get().init(ctx);

                    if (CLS_GAME_SERVICE.equals(className)) {
                        VtbAllowlistTracker.get().onGameServiceActive(true);
                    }

                    if (canHostOverlay && !overlayStarted) {
                        overlayStarted = true;
                        XposedBridge.log(TAG + "Hosting top-left handle in " + className
                                + " (process=" + lp.processName + ")");
                        TopLeftHandleOverlay.get().init(ctx);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(clazz, "onDestroy", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (CLS_GAME_SERVICE.equals(className)) {
                        VtbAllowlistTracker.get().onGameServiceActive(false);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(clazz, "onBind", Intent.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object binder = param.getResult();
                    if (binder != null) {
                        NativeSidebarInvoker.get().registerInstance(
                                binder.getClass().getName(), binder);
                    }
                }
            });

            XposedBridge.log(TAG + "Lifecycle hooked: " + className);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Lifecycle hook failed for " + className + ": " + t);
        }
    }

    /**
     * 捕获 SidebarOverlayBinder 实例及其方法
     */
    private static void hookSidebarBinder(final XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> binderCls = XposedHelpers.findClassIfExists(CLS_SIDEBAR_BINDER, lp.classLoader);
            if (binderCls == null) {
                return;
            }
            XposedBridge.hookAllConstructors(binderCls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        NativeSidebarInvoker.get().registerInstance(CLS_SIDEBAR_BINDER, param.thisObject);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "SidebarOverlayBinder ctor hook failed: " + t);
        }
    }

    /**
     * Hook MIUI/HyperOS 框架级前台应用切换回调（IForegroundInfoListener.onForegroundInfoChanged）
     */
    private static void hookForegroundInfoListener(final XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> stubCls = XposedHelpers.findClassIfExists(
                    "miui.process.IForegroundInfoListener$Stub", lp.classLoader);
            if (stubCls != null) {
                XposedBridge.hookAllMethods(stubCls, "onTransact", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        // 仅用于确认 AIDL 存活，具体包名从实现类的 onForegroundInfoChanged 提取
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 扫描安全中心 DEX 中所有侧边栏相关类并挂钩
     */
    private static void scanDexForSidebarClasses(final XC_LoadPackage.LoadPackageParam lp) {
        String apk = lp.appInfo != null ? lp.appInfo.sourceDir : null;
        if (apk == null) {
            return;
        }
        DexFile dex = null;
        int matched = 0;
        try {
            dex = new DexFile(apk);
            Enumeration<String> entries = dex.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement();
                if (name.startsWith("com.miui.dock.sidebar.")
                        || name.startsWith("com.miui.sidebar.")
                        || name.startsWith("com.miui.gamebooster.videobox.")
                        || name.startsWith(CLS_VTB_SERVICE + "$")
                        || name.startsWith(CLS_DOCK_SERVICE + "$")) {
                    matched++;
                    hookImportantMethods(lp, name, false);
                }
            }
            XposedBridge.log(TAG + "Scanned sidebar/vtb classes=" + matched);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "DEX scan error: " + t);
        } finally {
            if (dex != null) {
                try {
                    dex.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 挂钩核心类方法：
     * 1. 捕获前台包名与 VTB 进入/退出信号
     * 2. 捕获侧边栏控制器活体实例与真实呼出方法（自学习）
     * 3. 尝试解除原生滑动条显示开关限制
     */
    private static void hookImportantMethods(
            final XC_LoadPackage.LoadPackageParam lp,
            final String className,
            final boolean isCoreService) {
        if (!HOOKED_CLASSES.add(className)) {
            return;
        }
        try {
            Class<?> clazz = Class.forName(className, false, lp.classLoader);
            if (clazz.isInterface() || clazz.isEnum() || clazz.isAnnotation()) {
                return;
            }

            final boolean isSidebarPkg = className.startsWith("com.miui.dock.sidebar.")
                    || className.startsWith("com.miui.sidebar.")
                    || className.equals(CLS_DOCK_SERVICE)
                    || className.equals(CLS_SIDEBAR_BINDER);

            if (isSidebarPkg) {
                try {
                    XposedBridge.hookAllConstructors(clazz, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.thisObject != null) {
                                NativeSidebarInvoker.get().registerInstance(className, param.thisObject);
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }

            for (final Method m : clazz.getDeclaredMethods()) {
                int mod = m.getModifiers();
                if (Modifier.isAbstract(mod) || Modifier.isNative(mod) || m.isSynthetic()) {
                    continue;
                }

                final String methodName = m.getName();
                final String lower = methodName.toLowerCase();

                // 1) 前台应用监听：onForegroundInfoChanged(ForegroundInfo) / onActivityChanged(ComponentName, ComponentName)
                if ("onForegroundInfoChanged".equals(methodName) || "onActivityChanged".equals(methodName)) {
                    hookForegroundCallback(m);
                    continue;
                }

                // 2) 判断是否需要监控
                boolean interested = isSidebarPkg || isCoreService;
                if (!interested) {
                    for (String word : TRIGGER_KEYWORDS) {
                        if (lower.contains(word)) {
                            interested = true;
                            break;
                        }
                    }
                }
                if (!interested) {
                    continue;
                }

                // 排除高频渲染/基础 Object 方法，防止卡顿
                if (isNoisyMethod(lower)) {
                    continue;
                }

                final boolean isLineGateGetter = isNativeLineGateMethod(m, lower);
                final boolean isVtbStateMethod = className.startsWith(CLS_VTB_SERVICE)
                        || className.startsWith("com.miui.gamebooster.videobox.");

                try {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            // 尝试解锁 HyperOS 4 可能残留的原生滑动条显示开关
                            if (isLineGateGateMatch(isLineGateGetter, m)) {
                                param.setResult(Boolean.TRUE);
                                return;
                            }

                            Object target = param.thisObject;
                            if (target != null && (isSidebarPkg || isCoreService)) {
                                NativeSidebarInvoker.get().registerInstance(className, target);
                            }

                            // 感知原生 VTB 进入/退出
                            if (isVtbStateMethod) {
                                inspectVtbStateCall(methodName, param.args);
                            }

                            // 捕获系统原生侧边栏打开动作用于自学习
                            if (isSidebarPkg || isCoreService) {
                                NativeSidebarInvoker.get().observeMethodCall(target, m, param.args);
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void hookForegroundCallback(final Method m) {
        try {
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length == 0) {
                        return;
                    }
                    Object first = param.args[0];
                    if (first == null) {
                        return;
                    }
                    String pkg = null;
                    if (first instanceof ComponentName) {
                        pkg = ((ComponentName) first).getPackageName();
                    } else if (first instanceof String) {
                        pkg = (String) first;
                    } else {
                        pkg = extractPackageFromForegroundInfo(first);
                    }
                    if (pkg != null && !pkg.isEmpty()) {
                        VtbAllowlistTracker.get().onForegroundPackageChanged(pkg);
                        TopLeftHandleOverlay.get().refreshVisibilityAsync();
                    }
                }
            });
            XposedBridge.log(TAG + "Foreground callback hooked: "
                    + m.getDeclaringClass().getName() + "#" + m.getName());
        } catch (Throwable ignored) {
        }
    }

    private static String extractPackageFromForegroundInfo(Object info) {
        try {
            Field f = info.getClass().getField("mForegroundPackageName");
            Object val = f.get(info);
            if (val instanceof String) {
                return (String) val;
            }
        } catch (Throwable ignored) {
        }
        try {
            Field f = info.getClass().getDeclaredField("mForegroundPackageName");
            f.setAccessible(true);
            Object val = f.get(info);
            if (val instanceof String) {
                return (String) val;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void inspectVtbStateCall(String methodName, Object[] args) {
        String lower = methodName.toLowerCase();
        if (lower.contains("exit") || lower.contains("stop") || lower.contains("hide") || lower.contains("dismiss")) {
            if (lower.contains("vtb") || lower.contains("videobox") || lower.contains("toolbox")) {
                VtbAllowlistTracker.get().onNativeVtbStateChanged(false, null);
                TopLeftHandleOverlay.get().refreshVisibilityAsync();
                return;
            }
        }
        if (lower.contains("enter") || lower.contains("start") || lower.contains("show") || lower.contains("open")) {
            if (lower.contains("vtb") || lower.contains("videobox") || lower.contains("toolbox")) {
                String pkg = null;
                if (args != null) {
                    for (Object a : args) {
                        if (a instanceof String && ((String) a).contains(".")) {
                            pkg = (String) a;
                            break;
                        }
                    }
                }
                VtbAllowlistTracker.get().onNativeVtbStateChanged(true, pkg);
                TopLeftHandleOverlay.get().refreshVisibilityAsync();
            }
        }
    }

    private static boolean isNativeLineGateMethod(Method m, String lower) {
        if (m.getReturnType() != boolean.class && m.getReturnType() != Boolean.class) {
            return false;
        }
        if (m.getParameterTypes().length > 1) {
            return false;
        }
        boolean hasLineWord = lower.contains("slidebar") || lower.contains("sidebarline")
                || lower.contains("dockline") || lower.contains("showline");
        boolean hasGateWord = lower.startsWith("is") || lower.startsWith("should")
                || lower.startsWith("can") || lower.startsWith("support");
        return hasLineWord && hasGateWord;
    }

    private static boolean isLineGateGateMatch(boolean isLineGateGetter, Method m) {
        if (!isLineGateGetter) {
            return false;
        }
        // 仅在横屏且前台是视频工具箱应用时才放行原生滑动条开关，避免污染竖屏或非视频应用
        return TopLeftHandleOverlay.get().isLandscapeNow()
                && VtbAllowlistTracker.get().isCurrentAppVideoToolbox()
                && !VtbAllowlistTracker.get().isGameBoosterActive();
    }

    private static boolean isNoisyMethod(String lower) {
        return lower.equals("tostring")
                || lower.equals("hashcode")
                || lower.equals("equals")
                || lower.equals("ondraw")
                || lower.equals("onmeasure")
                || lower.equals("onlayout")
                || lower.equals("dispatchtouchevent")
                || lower.equals("ontouchevent")
                || lower.equals("run")
                || lower.equals("handlemessage")
                || lower.startsWith("access$")
                || lower.startsWith("lambda$");
    }
}
