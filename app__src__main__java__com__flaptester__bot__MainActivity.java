package com.flaptester.bot;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 41, REQ_NOTIF = 42;

    private TextView state, stats, runs;
    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            ui.postDelayed(this, 1200);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences(CaptureService.PREFS, MODE_PRIVATE);

        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        sv.addView(root);

        TextView title = new TextView(this);
        title.setText("Flap Tester");
        title.setTextSize(24f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView how = new TextView(this);
        how.setText("Plays your game by looking at the screen and tapping it, and learns from every death.\n"
                + "It only reads screen pixels and writes nothing to your game.\n\n"
                + "1. Enable the tap service (Installed apps > Flap Tester taps > On).\n"
                + "2. Press Start and choose to record the ENTIRE screen.\n"
                + "3. Open your game. The bot starts when it sees the bird.");
        how.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(how);

        state = new TextView(this);
        state.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(state);

        root.addView(button("1. Enable tap service", new View.OnClickListener() {
            @Override
            public void onClick(View v) { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
        }));
        root.addView(button("2. Start tester", new View.OnClickListener() {
            @Override
            public void onClick(View v) { start(); }
        }));
        root.addView(button("Stop tester", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startService(new Intent(MainActivity.this, CaptureService.class).setAction(CaptureService.ACTION_STOP));
            }
        }));

        CheckBox ov = new CheckBox(this);
        ov.setText("Show small stats box over the game (hides part of the screen from the bot)");
        ov.setChecked(prefs.getBoolean("overlay", false));
        ov.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton c, boolean on) { prefs.edit().putBoolean("overlay", on).apply(); }
        });
        root.addView(ov);

        CheckBox dbg = new CheckBox(this);
        dbg.setText("Show what the bot sees: bird box + gap lines + planned path (takes effect at next Start)");
        dbg.setChecked(prefs.getBoolean("debugOverlay", false));
        dbg.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton c, boolean on) { prefs.edit().putBoolean("debugOverlay", on).apply(); }
        });
        root.addView(dbg);

        stats = new TextView(this);
        stats.setTypeface(Typeface.MONOSPACE);
        stats.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(stats);

        root.addView(button("Copy run log", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("runs", readLog(500)));
                Toast.makeText(MainActivity.this, "Copied", Toast.LENGTH_SHORT).show();
            }
        }));
        root.addView(button("Reset learning", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs.edit().remove("params").apply();
                new File(getFilesDir(), "runs.csv").delete();
                Toast.makeText(MainActivity.this, "Cleared. Takes effect on the next start.", Toast.LENGTH_SHORT).show();
            }
        }));

        runs = new TextView(this);
        runs.setTypeface(Typeface.MONOSPACE);
        runs.setTextSize(11f);
        runs.setPadding(0, pad / 2, 0, 0);
        root.addView(runs);

        setContentView(sv);
    }

    private Button button(String text, View.OnClickListener l) {
        Button bt = new Button(this);
        bt.setText(text);
        bt.setAllCaps(false);
        bt.setOnClickListener(l);
        return bt;
    }

    private void start() {
        if (TapService.instance == null) {
            Toast.makeText(this, "First enable \"Flap Tester taps\" in Accessibility settings.", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            return;
        }
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == REQ_NOTIF) start(); // proceed even if refused; the notification is optional
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != REQ_CAPTURE) return;
        if (result != RESULT_OK || data == null) {
            Toast.makeText(this, "Screen capture was not allowed.", Toast.LENGTH_LONG).show();
            return;
        }
        Intent i = new Intent(this, CaptureService.class).setAction(CaptureService.ACTION_START)
                .putExtra("code", result).putExtra("data", data);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        Toast.makeText(this, "Started. Open your game now.", Toast.LENGTH_LONG).show();
        moveTaskToBack(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(tick);
    }

    private void refresh() {
        boolean tap = TapService.instance != null;
        boolean running = CaptureService.active;
        state.setText("Tap service: " + (tap ? "ON" : "OFF  (needed)") + "\nTester: " + (running ? "RUNNING" : "stopped"));
        Params p = Params.parse(prefs.getString("params", null));
        String st = prefs.getString("status", "-");
        stats.setText((running ? st : "Learned so far:\n" + p.attempts + " tries, best score ~" + (int) p.bestScore
                + "\n" + String.format("g %.2f  flap %.2f  lag %.0fms", p.gFrac, p.apexFrac, (p.latency + p.latencyBias) * 1000)));
        runs.setText("Recent runs:\n" + readLog(25));
    }

    private String readLog(int n) {
        File f = new File(getFilesDir(), "runs.csv");
        if (!f.exists()) return "(none yet)";
        List<String> lines = new ArrayList<>();
        try {
            BufferedReader r = new BufferedReader(new FileReader(f));
            String s;
            while ((s = r.readLine()) != null) {
                lines.add(s);
                if (lines.size() > n) lines.remove(0);
            }
            r.close();
        } catch (Exception e) {
            return "(log unreadable)";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = lines.size() - 1; i >= 0; i--) sb.append(lines.get(i)).append('\n');
        return sb.toString();
    }
}
