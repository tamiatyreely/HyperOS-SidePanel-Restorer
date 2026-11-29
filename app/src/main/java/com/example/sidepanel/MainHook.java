package com.example.sidepanel;

import android.content.ComponentName;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import dalvik.system.DexFile;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 纯原生路径定位版（不绘制任何自定义浮层）：
 * 对比「横屏进入游戏（原生透明条出现）」与「横屏进入视频工具箱应用（透明条未出现）」
 * 在 com.miui.securitycenter 与 com.android.systemui 中的原生调用、参数与返回值差异。
 */
public final class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "[SP-NATIVE] ";

    private static final Set<String> HOOKED = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<String, AtomicInteger> COUNTS = new ConcurrentHashMap<>();
    private static final ExecutorService SCAN_EXEC = Executors.newSingleThreadExecutor();

    private static final String[] SECURITY_CORE_CLASSES = {
            "com.miui.gamebooster.service.VideoToolBoxService",
            "com.miui.gamebooster.videobox.services.VideoToolBoxService",
            "com.miui.gamebooster.service.GameBoosterService",
            "com.miui.gamebooster.service.DockWindowManagerService",
            "com.miui.gamebooster.service.DockWindowManagerService$SidebarOverlayBinder"
    };

    private static final String[] METHOD_KEYWORDS = {
            "sidebar", "slidebar", "toolbox", "videobox", "vtb",
            "dock", "overlay", "line", "bar", "handle", "tips",
            "region", "drag", "swipe", "gesture", "show", "hide",
            "enter", "exit", "foreground", "activity", "orient", "land",
            "support", "enable", "game"
    };

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) {
        final String pkg = lp.packageName;
        if (!"com.miui.securitycenter".equals(pkg) && !"com.android.systemui".equals(pkg)) {
            return;
        }

        // 只要作用域勾选正确，重启后这里必出日志，用于确认模块已加载
        XposedBridge.log(TAG + "LOADED pkg=" + pkg + " process=" + lp.processName);

        SCAN_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                if ("com.miui.securitycenter".equals(pkg)) {
                    for (String cls : SECURITY_CORE_CLASSES) {
                        hookClassIfPresent(lp, cls, true);
                    }
                    scanAllDex(lp, true);
                } else if ("com.android.systemui".equals(pkg)) {
                    scanAllDex(lp, false);
                }
            }
        });
    }

    /**
     * 遍历 ClassLoader 内全部 Multi-DEX（解决 SecurityCenter 多 dex 漏扫问题）
     */
    private static void scanAllDex(XC_LoadPackage.LoadPackageParam lp, boolean isSecurityCenter) {
        Set<String> matchedClasses = new HashSet<>();
        boolean scannedFromClassLoader = false;

        try {
            Class<?> baseDexCls = Class.forName("dalvik.system.BaseDexClassLoader");
            Field pathListField = baseDexCls.getDeclaredField("pathList");
            pathListField.setAccessible(true);
            Object pathList = pathListField.get(lp.classLoader);

            if (pathList != null) {
                Field dexElementsField = pathList.getClass().getDeclaredField("dexElements");
                dexElementsField.setAccessible(true);
                Object[] elements = (Object[]) dexElementsField.get(pathList);
                if (elements != null) {
                    for (Object elem : elements) {
                        if (elem == null) {
                            continue;
                        }
                        Field dexFileField = elem.getClass().getDeclaredField("dexFile");
                        dexFileField.setAccessible(true);
                        DexFile df = (DexFile) dexFileField.get(elem);
                        if (df != null) {
                            collectMatchingClasses(df, isSecurityCenter, matchedClasses);
                            scannedFromClassLoader = true;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "ClassLoader dex scan fallback (" + lp.processName + "): " + t);
        }

        if (!scannedFromClassLoader && lp.appInfo != null && lp.appInfo.sourceDir != null) {
            DexFile dex = null;
            try {
                dex = new DexFile(lp.appInfo.sourceDir);
                collectMatchingClasses(dex, isSecurityCenter, matchedClasses);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "APK DexFile scan failed: " + t);
            } finally {
                if (dex != null) {
                    try {
                        dex.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        XposedBridge.log(TAG + "SCAN DONE process=" + lp.processName
                + " matchedClasses=" + matchedClasses.size());

        for (String cls : matchedClasses) {
            hookClassIfPresent(lp, cls, false);
        }
    }

    private static void collectMatchingClasses(
            DexFile df, boolean isSecurityCenter, Set<String> out) {
        Enumeration<String> entries = df.entries();
        while (entries.hasMoreElements()) {
            String name = entries.nextElement();
            if (name == null) {
                continue;
            }
            String lower = name.toLowerCase();

            if (isSecurityCenter) {
                if (name.startsWith("com.miui.dock.sidebar.")
                        || name.startsWith("com.miui.sidebar.")
                        || name.startsWith("com.miui.gamebooster.videobox.")
                        || lower.contains("videotoolbox")
                        || lower.contains("dockwindowmanager")
                        || lower.contains("sidebaroverlay")
                        || lower.contains("slidebar")
                        || lower.contains("sidebarline")
                        || lower.contains("dockline")) {
                    out.add(name);
                }
            } else {
                // SystemUI 中只关注侧边栏/滑动条相关类，避免噪音
                if (lower.contains("sidebar")
                        || lower.contains("slidebar")
                        || lower.contains("videotoolbox")
                        || lower.contains("dockline")) {
                    out.add(name);
                }
            }
        }
    }

    private static void hookClassIfPresent(
            final XC_LoadPackage.LoadPackageParam lp,
            final String className,
            final boolean isCore) {
        final String key = lp.processName + "|" + className;
        if (!HOOKED.add(key)) {
            return;
        }

        try {
            Class<?> c = Class.forName(className, false, lp.classLoader);
            if (c.isInterface() || c.isEnum() || c.isAnnotation()) {
                return;
            }

            final boolean hookAllNonNoisy = isCore
                    || className.startsWith("com.miui.dock.sidebar.")
                    || className.startsWith("com.miui.sidebar.")
                    || className.toLowerCase().contains("slidebar")
                    || className.toLowerCase().contains("sidebarline")
                    || className.toLowerCase().contains("dockline")
                    || className.toLowerCase().contains("videotoolboxservice");

            int hookedCount = 0;
            for (final Method m : c.getDeclaredMethods()) {
                int mod = m.getModifiers();
                if (Modifier.isAbstract(mod) || Modifier.isNative(mod) || m.isSynthetic()) {
                    continue;
                }

                String mn = m.getName().toLowerCase();
                if (isNoisyMethod(mn)) {
                    continue;
                }

                boolean match = hookAllNonNoisy;
                if (!match) {
                    for (String word : METHOD_KEYWORDS) {
                        if (mn.contains(word)) {
                            match = true;
                            break;
                        }
                    }
                }
                if (!match) {
                    continue;
                }

                final String sig = describe(m);
                try {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            AtomicInteger counter = COUNTS.computeIfAbsent(
                                    lp.processName + "|" + sig,
                                    k -> new AtomicInteger());
                            int n = counter.incrementAndGet();
                            if (n <= 15) {
                                XposedBridge.log(TAG + "[" + lp.processName + "] #" + n + " "
                                        + sig
                                        + " args=" + formatArgs(param.args)
                                        + " => " + formatObj(param.getResult()));
                            }
                        }
                    });
                    hookedCount++;
                } catch (Throwable ignored) {
                }
            }

            if (isCore || hookedCount > 0) {
                XposedBridge.log(TAG + "HOOKED [" + lp.processName + "] "
                        + className + " methods=" + hookedCount);
            }
        } catch (ClassNotFoundException ignored) {
            if (isCore) {
                XposedBridge.log(TAG + "CORE CLASS NOT FOUND [" + lp.processName + "] " + className);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "CLASS ERROR " + className + " : " + t);
        }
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
                || lower.startsWith("access$")
                || lower.startsWith("lambda$");
    }

    private static String describe(Method m) {
        StringBuilder sb = new StringBuilder();
        sb.append(m.getDeclaringClass().getName()).append('#').append(m.getName()).append('(');
        Class<?>[] p = m.getParameterTypes();
        for (int i = 0; i < p.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(p[i].getSimpleName());
        }
        sb.append(')');
        return sb.toString();
    }

    private static String formatArgs(Object[] args) {
        if (args == null || args.length == 0) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(formatObj(args[i]));
        }
        sb.append(']');
        return sb.toString();
    }

    private static String formatObj(Object obj) {
        if (obj == null) {
            return "null";
        }
        if (obj instanceof Boolean || obj instanceof Number) {
            return String.valueOf(obj);
        }
        if (obj instanceof CharSequence) {
            String s = obj.toString();
            return s.length() > 80 ? "\"" + s.substring(0, 80) + "...\"" : "\"" + s + "\"";
        }
        if (obj instanceof ComponentName) {
            return ((ComponentName) obj).flattenToShortString();
        }
        // 提取 MIUI ForegroundInfo 中的前台包名
        if (obj.getClass().getName().endsWith("ForegroundInfo")) {
            try {
                Field f = obj.getClass().getField("mForegroundPackageName");
                return "ForegroundInfo(" + f.get(obj) + ")";
            } catch (Throwable ignored) {
            }
        }
        return obj.getClass().getSimpleName();
    }
}
