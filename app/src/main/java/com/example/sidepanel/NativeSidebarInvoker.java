package com.example.sidepanel;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.XposedBridge;

/**
 * 原生视频侧边栏呼出调度器：
 * 1. 优先复用自学习到的本机 HyperOS 4 真实触发方法
 * 2. 按评分自动尝试 DockWindowManagerService / SidebarOverlayBinder / VideoToolBoxService 原生方法
 * 3. 回退尝试官方 Service / Broadcast 动作
 */
public final class NativeSidebarInvoker {

    private static final NativeSidebarInvoker INSTANCE = new NativeSidebarInvoker();

    private static final String PREF_NAME = "sp_restorer_learned";
    private static final String KEY_LEARNED_CLASS = "learned_class";
    private static final String KEY_LEARNED_METHOD = "learned_method";
    private static final String KEY_LEARNED_PARAMS = "learned_params";

    private static final String[] POSITIVE_WORDS = {
            "showsidebar", "opensidebar", "invokesidebar", "triggersidebar",
            "showvideotoolbox", "openvideotoolbox", "showvideobox", "openvideobox",
            "showdock", "opendock", "expanddock", "showpanel", "openpanel",
            "startsidebar", "onswipe", "onslide", "show"
    };

    private static final String[] NEGATIVE_WORDS = {
            "hide", "close", "dismiss", "remove", "destroy", "cancel", "stop",
            "exit", "clear", "reset", "release", "unbind", "delete",
            "get", "is", "has", "check", "set", "update", "init", "create",
            "oncreate", "ondestroy", "onbind", "onconfigurationchanged"
    };

    private final ConcurrentHashMap<String, WeakReference<Object>> liveInstances = new ConcurrentHashMap<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile Context appContext;
    private volatile String learnedClass = "";
    private volatile String learnedMethod = "";
    private volatile String learnedParams = "";
    private volatile Object[] learnedSampleArgs = null;
    private volatile boolean selfInvoking = false;
    private volatile long lastInvokeTime = 0L;

    private NativeSidebarInvoker() {
    }

    public static NativeSidebarInvoker get() {
        return INSTANCE;
    }

    public void init(Context ctx) {
        if (ctx == null) {
            return;
        }
        Context app = ctx.getApplicationContext();
        this.appContext = app != null ? app : ctx;
        loadLearnedSignature();
    }

    public void registerInstance(String className, Object obj) {
        if (className == null || obj == null) {
            return;
        }
        liveInstances.put(className, new WeakReference<>(obj));
    }

    /**
     * 观察系统原生侧边栏触发路径（用户在横屏下用系统原手势呼出一次即可自动学习）
     */
    public void observeMethodCall(Object target, Method m, Object[] args) {
        if (selfInvoking || target == null || m == null) {
            return;
        }
        if (!TopLeftHandleOverlay.get().isLandscapeNow()) {
            return;
        }
        String lower = m.getName().toLowerCase();
        if (isNegativeMethod(lower)) {
            return;
        }
        int score = scoreMethod(m);
        if (score < 30) {
            return;
        }
        if (!isSimpleInvokableParams(m.getParameterTypes())) {
            return;
        }

        String clsName = target.getClass().getName();
        String paramSig = encodeParams(m.getParameterTypes());
        if (!clsName.equals(learnedClass) || !m.getName().equals(learnedMethod) || !paramSig.equals(learnedParams)) {
            learnedClass = clsName;
            learnedMethod = m.getName();
            learnedParams = paramSig;
            learnedSampleArgs = args != null ? Arrays.copyOf(args, args.length) : new Object[0];
            saveLearnedSignature();
            XposedBridge.log(MainHook.TAG + "Learned native sidebar trigger: "
                    + clsName + "#" + m.getName() + "(" + paramSig + ")");
        }
    }

    /**
     * 从左上角透明条向右滑动后调用，呼出原生视频工具箱侧边栏
     */
    public void invokeSidebar(final float touchY) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastInvokeTime < 450L) {
            return;
        }
        lastInvokeTime = now;

        final String pkg = VtbAllowlistTracker.get().getCurrentForegroundPkg();
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                selfInvoking = true;
                try {
                    if (tryInvokeLearned(pkg, touchY)) {
                        return;
                    }
                    if (tryInvokeDiscoveredCandidates(pkg, touchY)) {
                        return;
                    }
                    tryInvokeViaIntent(pkg);
                } finally {
                    selfInvoking = false;
                }
            }
        });
    }

    private boolean tryInvokeLearned(String pkg, float touchY) {
        if (learnedClass.isEmpty() || learnedMethod.isEmpty()) {
            return false;
        }
        Object target = getLiveInstance(learnedClass);
        if (target == null) {
            return false;
        }
        for (Method m : target.getClass().getDeclaredMethods()) {
            if (!m.getName().equals(learnedMethod)) {
                continue;
            }
            if (!encodeParams(m.getParameterTypes()).equals(learnedParams)) {
                continue;
            }
            try {
                m.setAccessible(true);
                Object[] invokeArgs = learnedSampleArgs != null
                        && learnedSampleArgs.length == m.getParameterTypes().length
                        ? adjustSampleArgs(m.getParameterTypes(), learnedSampleArgs, pkg, touchY)
                        : buildArgs(m.getParameterTypes(), pkg, touchY);
                m.invoke(target, invokeArgs);
                XposedBridge.log(MainHook.TAG + "Invoked learned trigger: "
                        + learnedClass + "#" + learnedMethod);
                return true;
            } catch (Throwable t) {
                XposedBridge.log(MainHook.TAG + "Learned trigger failed: " + t);
            }
        }
        return false;
    }

    private boolean tryInvokeDiscoveredCandidates(String pkg, float touchY) {
        List<Candidate> candidates = new ArrayList<>();

        for (Map.Entry<String, WeakReference<Object>> entry : liveInstances.entrySet()) {
            Object obj = entry.getValue().get();
            if (obj == null) {
                continue;
            }
            Class<?> cls = obj.getClass();
            String clsName = cls.getName();
            int classBonus = 0;
            if (clsName.contains("SidebarOverlayBinder")) {
                classBonus = 40;
            } else if (clsName.contains("DockWindowManagerService")) {
                classBonus = 35;
            } else if (clsName.contains("VideoToolBoxService")) {
                classBonus = 30;
            } else if (clsName.startsWith("com.miui.dock.sidebar.") || clsName.startsWith("com.miui.sidebar.")) {
                classBonus = 25;
            }

            for (Method m : cls.getDeclaredMethods()) {
                int mod = m.getModifiers();
                if (Modifier.isAbstract(mod) || Modifier.isNative(mod) || m.isSynthetic()) {
                    continue;
                }
                if (isNegativeMethod(m.getName().toLowerCase())) {
                    continue;
                }
                if (!isSimpleInvokableParams(m.getParameterTypes())) {
                    continue;
                }
                int score = scoreMethod(m) + classBonus;
                if (score >= 55) {
                    candidates.add(new Candidate(obj, m, score));
                }
            }
        }

        Collections.sort(candidates, new Comparator<Candidate>() {
            @Override
            public int compare(Candidate a, Candidate b) {
                return Integer.compare(b.score, a.score);
            }
        });

        int attempts = 0;
        for (Candidate c : candidates) {
            if (attempts >= 4) {
                break;
            }
            try {
                c.method.setAccessible(true);
                Object[] args = buildArgs(c.method.getParameterTypes(), pkg, touchY);
                c.method.invoke(c.target, args);
                XposedBridge.log(MainHook.TAG + "Invoked native candidate (score=" + c.score + "): "
                        + c.target.getClass().getName() + "#" + c.method.getName()
                        + "(" + encodeParams(c.method.getParameterTypes()) + ")");
                return true;
            } catch (Throwable t) {
                attempts++;
                XposedBridge.log(MainHook.TAG + "Candidate failed: "
                        + c.target.getClass().getName() + "#" + c.method.getName() + " -> " + t);
            }
        }
        return false;
    }

    private void tryInvokeViaIntent(String pkg) {
        Context ctx = appContext;
        if (ctx == null) {
            return;
        }
        String[] actions = {
                "com.miui.gamebooster.action.SHOW_SIDEBAR",
                "com.miui.securitycenter.action.SHOW_SIDEBAR",
                "com.miui.gamebooster.action.SHOW_VIDEO_TOOLBOX",
                "com.miui.dock.action.SHOW_SIDEBAR"
        };
        for (String act : actions) {
            try {
                Intent i = new Intent(act);
                i.setPackage("com.miui.securitycenter");
                i.putExtra("pkg", pkg);
                i.putExtra("packageName", pkg);
                i.putExtra("side", 0);
                i.putExtra("is_left", true);
                ctx.sendBroadcast(i);
            } catch (Throwable ignored) {
            }
        }
        XposedBridge.log(MainHook.TAG + "Dispatched fallback sidebar broadcast intents for pkg=" + pkg);
    }

    private Object getLiveInstance(String className) {
        WeakReference<Object> ref = liveInstances.get(className);
        return ref != null ? ref.get() : null;
    }

    private static int scoreMethod(Method m) {
        String lower = m.getName().toLowerCase();
        int score = 0;
        for (String w : POSITIVE_WORDS) {
            if (lower.equals(w)) {
                score += 60;
            } else if (lower.contains(w)) {
                score += 30;
            }
        }
        if (lower.contains("sidebar") || lower.contains("toolbox") || lower.contains("videobox") || lower.contains("dock")) {
            score += 20;
        }
        if (m.getParameterTypes().length == 0) {
            score += 10;
        }
        if (m.getReturnType() == void.class || m.getReturnType() == boolean.class) {
            score += 5;
        }
        return score;
    }

    private static boolean isNegativeMethod(String lower) {
        for (String neg : NEGATIVE_WORDS) {
            if (lower.equals(neg) || lower.startsWith(neg)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSimpleInvokableParams(Class<?>[] params) {
        if (params.length > 3) {
            return false;
        }
        for (Class<?> p : params) {
            if (!(p == int.class || p == Integer.class
                    || p == boolean.class || p == Boolean.class
                    || p == float.class || p == Float.class
                    || p == String.class)) {
                return false;
            }
        }
        return true;
    }

    private static Object[] buildArgs(Class<?>[] params, String pkg, float touchY) {
        Object[] args = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            Class<?> p = params[i];
            if (p == String.class) {
                args[i] = pkg != null ? pkg : "";
            } else if (p == boolean.class || p == Boolean.class) {
                args[i] = Boolean.TRUE;
            } else if (p == float.class || p == Float.class) {
                args[i] = touchY;
            } else if (p == int.class || p == Integer.class) {
                // 0 通常代表左侧呼出
                args[i] = 0;
            }
        }
        return args;
    }

    private static Object[] adjustSampleArgs(Class<?>[] params, Object[] sample, String pkg, float touchY) {
        Object[] args = Arrays.copyOf(sample, sample.length);
        for (int i = 0; i < params.length; i++) {
            if (params[i] == String.class && pkg != null && !pkg.isEmpty()) {
                Object cur = args[i];
                if (cur instanceof String && ((String) cur).contains(".")) {
                    args[i] = pkg;
                }
            } else if ((params[i] == float.class || params[i] == Float.class) && touchY > 0f) {
                args[i] = touchY;
            }
        }
        return args;
    }

    private static String encodeParams(Class<?>[] params) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < params.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(params[i].getSimpleName());
        }
        return sb.toString();
    }

    private void loadLearnedSignature() {
        try {
            if (appContext == null) {
                return;
            }
            SharedPreferences sp = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            learnedClass = sp.getString(KEY_LEARNED_CLASS, "");
            learnedMethod = sp.getString(KEY_LEARNED_METHOD, "");
            learnedParams = sp.getString(KEY_LEARNED_PARAMS, "");
        } catch (Throwable ignored) {
        }
    }

    private void saveLearnedSignature() {
        try {
            if (appContext == null) {
                return;
            }
            SharedPreferences sp = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            sp.edit()
                    .putString(KEY_LEARNED_CLASS, learnedClass)
                    .putString(KEY_LEARNED_METHOD, learnedMethod)
                    .putString(KEY_LEARNED_PARAMS, learnedParams)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private static final class Candidate {
        final Object target;
        final Method method;
        final int score;

        Candidate(Object target, Method method, int score) {
            this.target = target;
            this.method = method;
            this.score = score;
        }
    }
}
