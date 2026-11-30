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
    private DebugOverlay debug;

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
        hideDebug();
        return super.onUnbind(intent);
    }

    // tap statistics (written into the run log so lost / slow taps become visible)
    static volatile int tapOk, tapCancelled, tapRetried, tapRejected, tapMaxLatMs;
    static volatile long tapLatSumMs;

    static String stats() {
        int n = Math.max(1, tapOk);
        return String.format(java.util.Locale.US, "ok=%d cancelled=%d retried=%d rejected=%d meanLatMs=%.1f maxLatMs=%d",
                tapOk, tapCancelled, tapRetried, tapRejected, tapLatSumMs / (double) n, tapMaxLatMs);
    }

    /** A short tap at absolute screen pixels. A cancelled gesture is sent once more (it was not executed). */
    void tap(float x, float y) {
        dispatch(x, y, System.nanoTime(), true);
    }

    private void dispatch(final float x, final float y, final long t0, final boolean retry) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, 20);
        GestureDescription g = new GestureDescription.Builder().addStroke(stroke).build();
        boolean accepted = dispatchGesture(g, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gd) {
                int ms = (int) ((System.nanoTime() - t0) / 1000000L);
                tapOk++; tapLatSumMs += ms; if (ms > tapMaxLatMs) tapMaxLatMs = ms;
            }

            @Override
            public void onCancelled(GestureDescription gd) {
                tapCancelled++;
                long ms = (System.nanoTime() - t0) / 1000000L;
                if (retry && ms < 90) { tapRetried++; dispatch(x, y, t0, false); }
            }
        }, main);
        if (!accepted) tapRejected++;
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

    /** Debug drawing over the whole screen (bird box, gap edges, predicted gap, planned path). Not touchable. */
    void showDebug(final Pilot.Viz v, final float scaleX, final float scaleY) {
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (debug == null) {
                        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                        debug = new DebugOverlay(TapService.this);
                        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                                PixelFormat.TRANSLUCENT);
                        lp.gravity = Gravity.TOP | Gravity.START;
                        if (android.os.Build.VERSION.SDK_INT >= 28)
                            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                        wm.addView(debug, lp);
                    }
                    debug.set(v, scaleX, scaleY);
                } catch (Throwable ignored) { }
            }
        });
    }

    void hideDebug() {
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (debug != null) {
                        ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(debug);
                        debug = null;
                    }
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
