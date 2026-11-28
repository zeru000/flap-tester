package com.flaptester.bot;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.TextView;

/**
 * Performs the taps. It also remembers the name of the app that is in front, so the tester can refuse
 * to tap anything other than the game. It never reads screen text.
 */
public class TapService extends AccessibilityService {
    static volatile TapService instance;
    static volatile String front = "";

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView overlay;

    @Override
    protected void onServiceConnected() {
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e == null || e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkg = e.getPackageName();
        if (pkg == null) return;
        String p = pkg.toString();
        if (p.equals(getPackageName()) || p.equals("com.android.systemui") || p.startsWith("com.android.inputmethod")
                || p.contains("keyboard")) return;
        front = p;
    }

    @Override
    public void onInterrupt() { }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        hideOverlay();
        return super.onUnbind(intent);
    }

    /** A short tap at absolute screen pixels. */
    void tap(float x, float y) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, 20);
        GestureDescription g = new GestureDescription.Builder().addStroke(stroke).build();
        dispatchGesture(g, null, null);
    }

    void showOverlay(final String text, final int widthPx, final int heightPx, final int bottomOffsetPx) {
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                    if (overlay == null) {
                        overlay = new TextView(TapService.this);
                        overlay.setTextColor(Color.WHITE);
                        overlay.setBackgroundColor(0x99000000);
                        overlay.setTextSize(10f);
                        overlay.setPadding(8, 4, 8, 4);
                        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                                widthPx, heightPx,
                                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                                PixelFormat.TRANSLUCENT);
                        lp.gravity = Gravity.BOTTOM | Gravity.START;
                        lp.y = bottomOffsetPx;
                        wm.addView(overlay, lp);
                    }
                    overlay.setText(text);
                } catch (Throwable ignored) { }
            }
        });
    }

    void hideOverlay() {
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (overlay != null) {
                        ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(overlay);
                        overlay = null;
                    }
                } catch (Throwable ignored) { }
            }
        });
    }
}
