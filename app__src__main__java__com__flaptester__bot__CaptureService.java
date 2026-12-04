package com.flaptester.bot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;

import java.io.File;
import java.io.FileWriter;
import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * Live capture loop: screen pixels in, taps out. It reads only the screen image (never your game's files)
 * and keeps everything it learns in this app's own private storage.
 */
public class CaptureService extends Service {
    static final String ACTION_START = "com.flaptester.bot.START";
    static final String ACTION_STOP = "com.flaptester.bot.STOP";
    static final String PREFS = "flap";
    static volatile boolean active;

    private static final String CHANNEL = "flap";
    private static final int CAPTURE_W = 360;

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    // Update 6: the phone sometimes delivers or processes a frame 50-300 ms late, and a tap used to wait for the next frame.
    // The pilot now says when it plans to tap next; this timer thread fires that tap if no newer frame has been handled by then.
    private HandlerThread timerThread;
    private Handler timerH;
    private final java.util.concurrent.ConcurrentLinkedQueue<Double> timerTaps = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private volatile long planSeq;
    static volatile int timerFired;
    // taps are booked at the frame's display time but leave after processing: timer taps keep the same convention
    private volatile double procLag = 0.03;
    private Handler handler;
    private SharedPreferences prefs;

    private int w, h, realW, realH;
    private Vision vision;
    private Brain brain;
    private int[] px, prev;
    private byte[] rowBuf;
    private Vision.Result lastResult;
    private boolean haveFrame;
    private long t0;
    private double lastFrameT = -1;
    private float lbx = -1, lby = -1;

    private boolean armed;
    private double birdSeenSince = -1;
    private String gamePkg;
    private int restartStreak;
    private boolean wasRunning;
    private long runStartWall;
    private long lastUi;
    private boolean overlayOn, debugOn;
    private int[] ignore;
    private String lastStatus = "";

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @SuppressWarnings("deprecation")
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (active || intent == null) return START_NOT_STICKY;

        createChannel();
        Notification n = buildNotification("Starting. Open your game.");
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
        try {
            int code = intent.getIntExtra("code", 0);
            Intent data = (Intent) intent.getParcelableExtra("data");
            setup(code, data);
        } catch (Throwable e) {
            prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            prefs.edit().putString("status", "Could not start: " + e).apply();
            shutdown();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void setup(int code, Intent data) {
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        overlayOn = prefs.getBoolean("overlay", false);
        debugOn = prefs.getBoolean("debugOverlay", false);
        Pilot.VIZ = debugOn; // the planner only keeps its planned path / predicted gap when the drawing is on

        DisplayMetrics dm = new DisplayMetrics();
        DisplayManager dmg = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display d = dmg.getDisplay(Display.DEFAULT_DISPLAY);
        d.getRealMetrics(dm);
        realW = dm.widthPixels;
        realH = dm.heightPixels;
        w = CAPTURE_W;
        h = Math.round(realH * (float) CAPTURE_W / realW);
        px = new int[w * h];
        prev = new int[w * h];
        rowBuf = new byte[w * 4 + 16];
        vision = new Vision();
        float oy1 = h - 0.065f * h;
        ignore = new int[]{0, Math.round(oy1 - 0.06f * h), Math.round(0.5f * w), Math.round(oy1)};

        // v2: old saved settings were learned with a broken detector, so start fresh once
        if (prefs.getInt("ver", 0) < 6) prefs.edit().remove("params").putInt("ver", 6).apply();
        Params p = Params.parse(prefs.getString("params", null));
        brain = new Brain(p, w, h, new Brain.Listener() {
            @Override
            public void onRunEnded(int attempt, int score, String cause, Params params) {
                runEnded(attempt, score, cause, params);
            }
        });

        timerThread = new HandlerThread("flap-timer", Process.THREAD_PRIORITY_URGENT_DISPLAY);
        timerThread.start();
        timerH = new Handler(timerThread.getLooper());
        thread = new HandlerThread("flap-vision", Process.THREAD_PRIORITY_URGENT_DISPLAY);
        thread.start();
        handler = new Handler(thread.getLooper());

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(code, data);
        // Android 14+ requires a callback to be registered before the virtual display is created
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        shutdown();
                        stopSelf();
                    }
                });
            }
        }, handler);

        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override
            public void onImageAvailable(ImageReader r) { onImage(r); }
        }, handler);
        display = projection.createVirtualDisplay("flap-capture", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);

        t0 = SystemClock.elapsedRealtimeNanos();
        active = true;
        prefs.edit().putBoolean("active", true).putString("status", "Waiting for the game. Open it now.").apply();
        handler.postDelayed(watchdog, 33);
    }

    private double now() { return (SystemClock.elapsedRealtimeNanos() - t0) / 1e9; }

    // A still screen produces no new frames, so a timer re-feeds the last picture marked as "static".
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            try {
                double t = now();
                if (haveFrame && lastResult != null && t - lastFrameT > 0.09) step(lastResult, t, true);
            } catch (Throwable ignored) { }
            if (handler != null) handler.postDelayed(this, 33);
        }
    };

    private void onImage(ImageReader r) {
        if (!active) return;
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int rs = plane.getRowStride();
            int iw = Math.min(w, img.getWidth());
            int ih = Math.min(h, img.getHeight());
            for (int y = 0; y < ih; y++) {
                buf.position(y * rs);
                buf.get(rowBuf, 0, iw * 4);
                int o = y * w;
                for (int x = 0; x < iw; x++) {
                    int i = x * 4;
                    px[o + x] = ((rowBuf[i] & 255) << 16) | ((rowBuf[i + 1] & 255) << 8) | (rowBuf[i + 2] & 255);
                }
            }
            // use the moment the frame was SHOWN (image timestamp, monotonic clock), not when it reached us:
            // delivery delays vary from frame to frame and would look like noisy bird speed / tap delay
            double t = now();
            long shown = img.getTimestamp();
            if (shown > 0) {
                double age = (System.nanoTime() - shown) / 1e9;
                if (age >= 0 && age < 0.25) t -= age;
            }
            if (t <= lastFrameT) t = lastFrameT + 0.001;
            int diff = 0, n = 0;
            for (int i = 0; i < px.length; i += 13) {
                n++;
                int a = px[i], b = prev[i];
                if (Math.abs(((a >> 16) & 255) - ((b >> 16) & 255)) + Math.abs(((a >> 8) & 255) - ((b >> 8) & 255)) > 24) diff++;
            }
            boolean frameStatic = haveFrame && diff < n * 0.002;
            Vision.Result res = vision.analyze(px, w, h, overlayOn ? ignore : null, lbx, lby);
            if (res.birdFound) { lbx = res.bx; lby = res.by; }
            int[] tmp = prev; prev = px; px = tmp;
            haveFrame = true;
            lastResult = res;
            lastFrameT = t;
            step(res, t, frameStatic);
        } catch (Throwable e) {
            prefs.edit().putString("status", "Frame error: " + e).apply();
        } finally {
            if (img != null) img.close();
        }
    }

    private void step(Vision.Result res, double t, boolean frameStatic) {
        // never tap until the game has been seen on screen
        if (!armed) {
            if (res.birdFound) {
                if (birdSeenSince < 0) birdSeenSince = t;
                if (t - birdSeenSince > 1.0 && TapService.instance != null) {
                    armed = true;
                    restartStreak = 0;
                    String f = TapService.front;
                    gamePkg = (f == null || f.isEmpty()) ? null : f;
                }
            } else birdSeenSince = -1;
            if (!armed) { ui(t, "WAITING FOR GAME (open it, bird must be visible)"); return; }
        }

        // a newer frame is being handled: cancel the planned timer tap, and tell the pilot about any the timer already fired
        planSeq++;
        if (timerH != null) timerH.removeCallbacksAndMessages(null);
        for (Double ft; (ft = timerTaps.poll()) != null; ) if (brain.pilot != null && brain.running) brain.pilot.timerTap(ft);
        int act = brain.onFrame(res, t, frameStatic);
        { double lag = now() - t; if (lag >= 0 && lag < 0.3) procLag += 0.1 * (lag - procLag); }
        if (debugOn) {
            TapService dts = TapService.instance;
            if (dts != null) dts.showDebug(Pilot.snapshot(res, brain.pilot, t), realW / (float) w, realH / (float) h);
        }

        if (brain.running) {
            restartStreak = 0;
            if (!wasRunning) runStartWall = System.currentTimeMillis();
        }
        wasRunning = brain.running;

        if (act != Brain.NONE) {
            if (act == Brain.RESTART) restartStreak++;
            TapService ts = TapService.instance;
            boolean inGame = gamePkg == null || gamePkg.equals(TapService.front);
            if (ts != null && inGame) {
                float tx = realW * 0.55f, ty = realH * 0.55f;
                if (act == Brain.RESTART) { // press 'Play again' (seen on screen, else its usual spot)
                    boolean seen = res.btnY > 0;
                    tx = seen ? res.btnX * realW / w : realW * 0.5f;
                    ty = seen ? res.btnY * realH / h : realH * 0.77f;
                }
                ts.tap(tx, ty);
            }
        } else scheduleTimerTap();
        // game gone for a while: stop poking the screen until the bird shows up again
        if (!brain.running && (restartStreak > 24 || (!res.birdFound && brain.idleSeconds(t) > 30))) {
            armed = false;
            birdSeenSince = -1;
            restartStreak = 0;
            ui(t, "PAUSED: game not visible. Open it again.");
            return;
        }
        ui(t, null);
    }

    private void scheduleTimerTap() {
        Pilot pl = brain.pilot;
        if (timerH == null || pl == null || !brain.running || Double.isNaN(pl.nextTapAt)) return;
        TapService ts = TapService.instance;
        if (ts == null || !(gamePkg == null || gamePkg.equals(TapService.front))) return;
        final double lagNow = procLag;
        long delay = Math.round((pl.nextTapAt + lagNow + 0.008 - now()) * 1000);
        if (delay < 0 || delay > 400) return;
        final long seq = planSeq;
        timerH.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!active || planSeq != seq) return;
                TapService t2 = TapService.instance;
                if (t2 == null) return;
                timerTaps.add(now() - lagNow);
                timerFired++;
                t2.tap(realW * 0.55f, realH * 0.55f);
            }
        }, delay);
    }

    private void ui(double t, String override) {
        long ms = SystemClock.elapsedRealtime();
        if (ms - lastUi < 500) return;
        lastUi = ms;
        String s = override != null ? override : brain.status(t);
        lastStatus = s;
        prefs.edit().putString("status", s).apply();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(1, buildNotification(s));
        TapService ts = TapService.instance;
        if (ts != null) {
            if (overlayOn) {
                String[] lines = s.split("\n");
                String two = lines.length > 1 ? lines[0] + "\n" + lines[1] : s;
                ts.showOverlay(two, Math.round(0.5f * realW), Math.round(0.06f * realH), Math.round(0.065f * realH));
            } else ts.hideOverlay();
        }
    }

    private void runEnded(int attempt, int score, String cause, Params p) {
        try {
            prefs.edit().putString("params", p.serialize()).apply();
            long dur = runStartWall > 0 ? (System.currentTimeMillis() - runStartWall) / 1000 : 0;
            String line = String.format(Locale.US, "%tT,run %d,score %d,%s,%ds,speed %.2f w/s,%s,aim %+.2f,margin %.2f,lag %.0fms,%s",
                    System.currentTimeMillis(), attempt, score, cause, dur, brain.speedWps(),
                    brain.isDay ? "DAY" : "NIGHT", p.aimBias, p.margin, (p.latency + p.latencyBias) * 1000, brain.lastInfo)
                    + "," + brain.lastTrace + " TAPSTAT " + TapService.stats() + " timerTaps=" + timerFired;
            FileWriter fw = new FileWriter(new File(getFilesDir(), "runs.csv"), true);
            fw.write(line + "\n");
            fw.close();
        } catch (Throwable ignored) { }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Flap Tester", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent stop = new Intent(this, CaptureService.class).setAction(ACTION_STOP);
        PendingIntent pi = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Flap Tester running")
                .setContentText(text.split("\n")[0])
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_delete, "Stop", pi).build());
        return b.build();
    }

    private void shutdown() {
        active = false;
        try { if (prefs != null) prefs.edit().putBoolean("active", false).apply(); } catch (Throwable ignored) { }
        try { if (handler != null) handler.removeCallbacksAndMessages(null); } catch (Throwable ignored) { }
        try { if (display != null) display.release(); } catch (Throwable ignored) { }
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        try { if (projection != null) projection.stop(); } catch (Throwable ignored) { }
        try { if (thread != null) thread.quitSafely(); } catch (Throwable ignored) { }
        try { if (timerThread != null) timerThread.quitSafely(); } catch (Throwable ignored) { }
        display = null; reader = null; projection = null;
        TapService ts = TapService.instance;
        if (ts != null) { ts.hideOverlay(); ts.hideDebug(); }
        stopForeground(true);
    }

    @Override
    public void onDestroy() {
        if (active) shutdown();
        super.onDestroy();
    }
}
