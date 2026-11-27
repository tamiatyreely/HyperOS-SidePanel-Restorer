package com.example.sidepanel;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

import de.robv.android.xposed.XposedBridge;

/**
 * 还原 HyperOS 3.0 / 游戏工具箱同款横屏左上角透明滑动条。
 * 仅在：横屏 + 亮屏已解锁 + 非游戏加速态 + 前台为视频工具箱应用 时显示。
 */
public final class TopLeftHandleOverlay {

    private static final TopLeftHandleOverlay INSTANCE = new TopLeftHandleOverlay();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile Context appContext;
    private WindowManager windowManager;
    private DisplayManager displayManager;
    private HandleView handleView;
    private WindowManager.LayoutParams layoutParams;

    private volatile boolean initialized = false;
    private volatile boolean attached = false;
    private volatile boolean screenOn = true;

    private TopLeftHandleOverlay() {
    }

    public static TopLeftHandleOverlay get() {
        return INSTANCE;
    }

    public void init(final Context ctx) {
        if (ctx == null || initialized) {
            return;
        }
        Context app = ctx.getApplicationContext();
        this.appContext = app != null ? app : ctx;
        this.initialized = true;

        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                setupInternal();
            }
        });
    }

    private void setupInternal() {
        try {
            windowManager = (WindowManager) appContext.getSystemService(Context.WINDOW_SERVICE);
            displayManager = (DisplayManager) appContext.getSystemService(Context.DISPLAY_SERVICE);

            if (displayManager != null) {
                displayManager.registerDisplayListener(new DisplayManager.DisplayListener() {
                    @Override
                    public void onDisplayAdded(int displayId) {
                    }

                    @Override
                    public void onDisplayRemoved(int displayId) {
                    }

                    @Override
                    public void onDisplayChanged(int displayId) {
                        if (displayId == Display.DEFAULT_DISPLAY) {
                            refreshVisibilityAsync();
                        }
                    }
                }, mainHandler);
            }

            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_CONFIGURATION_CHANGED);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);

            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                        screenOn = false;
                    } else if (Intent.ACTION_SCREEN_ON.equals(action)
                            || Intent.ACTION_USER_PRESENT.equals(action)) {
                        screenOn = true;
                    }
                    refreshVisibilityAsync();
                }
            };

            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                appContext.registerReceiver(receiver, filter);
            }

            handleView = new HandleView(appContext);
            layoutParams = createLayoutParams();

            XposedBridge.log(MainHook.TAG + "TopLeftHandleOverlay initialized");
            refreshVisibilityAsync();
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + "TopLeftHandleOverlay init failed: " + t);
        }
    }

    public boolean isLandscapeNow() {
        Context ctx = appContext;
        if (ctx == null) {
            return false;
        }
        try {
            DisplayManager dm = displayManager != null
                    ? displayManager
                    : (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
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
            return cfg.orientation == Configuration.ORIENTATION_LANDSCAPE;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void refreshVisibilityAsync() {
        if (!initialized) {
            return;
        }
        mainHandler.removeCallbacks(updateRunnable);
        mainHandler.postDelayed(updateRunnable, 40L);
    }

    private final Runnable updateRunnable = new Runnable() {
        @Override
        public void run() {
            updateOverlayVisibility();
        }
    };

    private void updateOverlayVisibility() {
        if (windowManager == null || handleView == null || layoutParams == null) {
            return;
        }

        boolean shouldShow = screenOn
                && !isKeyguardLocked()
                && isLandscapeNow()
                && !VtbAllowlistTracker.get().isGameBoosterActive()
                && VtbAllowlistTracker.get().isCurrentAppVideoToolbox();

        if (shouldShow && !attached) {
            try {
                layoutParams.y = dp(18);
                windowManager.addView(handleView, layoutParams);
                attached = true;
                XposedBridge.log(MainHook.TAG + "Show top-left handle for pkg="
                        + VtbAllowlistTracker.get().getCurrentForegroundPkg());
            } catch (Throwable t) {
                XposedBridge.log(MainHook.TAG + "addView failed: " + t);
            }
        } else if (!shouldShow && attached) {
            try {
                windowManager.removeViewImmediate(handleView);
                attached = false;
            } catch (Throwable t) {
                try {
                    windowManager.removeView(handleView);
                } catch (Throwable ignored) {
                }
                attached = false;
            }
        }
    }

    private boolean isKeyguardLocked() {
        try {
            KeyguardManager km = (KeyguardManager) appContext.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private WindowManager.LayoutParams createLayoutParams() {
        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_SYSTEM_ALERT;

        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                dp(24),
                dp(82),
                type,
                flags,
                PixelFormat.TRANSLUCENT
        );
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 0;
        lp.y = dp(18);
        lp.setTitle("HyperOS_VTB_LeftHandle");

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        return lp;
    }

    private int dp(float value) {
        DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, dm));
    }

    /**
     * 左上角半透明胶囊滑动条视图（支持跟手向右拖动反馈与滑动呼出）
     */
    private final class HandleView extends View {

        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF barRect = new RectF();

        private final float barWidthPx;
        private final float barHeightPx;
        private final float barLeftMarginPx;
        private final float triggerDxPx;
        private final float maxDragVisualPx;

        private float downRawX;
        private float downRawY;
        private float dragProgress = 0f;
        private boolean triggeredInGesture = false;

        HandleView(Context context) {
            super(context);
            this.barWidthPx = dp(3.5f);
            this.barHeightPx = dp(52f);
            this.barLeftMarginPx = dp(2.5f);
            this.triggerDxPx = dp(26f);
            this.maxDragVisualPx = dp(10f);

            fillPaint.setStyle(Paint.Style.FILL);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(Math.max(1f, dp(0.6f)));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            float offsetX = dragProgress * maxDragVisualPx;
            float left = barLeftMarginPx + offsetX;
            float top = (getHeight() - barHeightPx) * 0.5f;
            float right = left + barWidthPx;
            float bottom = top + barHeightPx;
            float radius = barWidthPx * 0.5f;

            // 常规态柔和半透明白，滑动时微提亮，配极细暗描边确保白底与黑底均清晰可见
            int fillAlpha = Math.round(115 + 110 * dragProgress);
            int strokeAlpha = Math.round(45 + 40 * dragProgress);
            fillPaint.setColor(Color.argb(fillAlpha, 255, 255, 255));
            strokePaint.setColor(Color.argb(strokeAlpha, 0, 0, 0));

            barRect.set(left, top, right, bottom);
            canvas.drawRoundRect(barRect, radius, radius, fillPaint);
            canvas.drawRoundRect(barRect, radius, radius, strokePaint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    dragProgress = 0.15f;
                    triggeredInGesture = false;
                    invalidate();
                    return true;

                case MotionEvent.ACTION_MOVE:
                    if (triggeredInGesture) {
                        return true;
                    }
                    float dx = event.getRawX() - downRawX;
                    float dy = Math.abs(event.getRawY() - downRawY);

                    if (dx > 0f) {
                        dragProgress = Math.min(1f, dx / triggerDxPx);
                        invalidate();
                    }

                    if (dx >= triggerDxPx && dx > dy * 1.15f) {
                        triggeredInGesture = true;
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        NativeSidebarInvoker.get().invokeSidebar(event.getRawY());
                        resetVisual();
                    }
                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    resetVisual();
                    return true;

                default:
                    return super.onTouchEvent(event);
            }
        }

        private void resetVisual() {
            dragProgress = 0f;
            invalidate();
        }
    }
}
