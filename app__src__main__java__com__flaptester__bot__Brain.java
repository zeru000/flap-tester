package com.flaptester.bot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * Decision making + learning. Works only on what Vision saw on screen.
 * Learns online: gravity, flap strength, reaction delay, obstacle speed,
 * and after every death adjusts its aim / safety margins from what killed it.
 */
final class Brain {
    static final int NONE = 0, TAP = 1, RESTART = 2;

    interface Listener {
        void onRunEnded(int attempt, int score, String cause, Params params);
    }

    private static final class Track {
        float x0, x1, gapTop, gapBottom, gapSize, vGap;
        double vx;            // px/s (negative = moving left)
        double lastT, firstT;
        int age;
        boolean golden, scored;
        float width = -1;
    }

    private static final class Snap {
        float y, vy, br, bx;
        double tapAge;
        boolean chasingCoin;
        List<float[]> obs = new ArrayList<>(); // x0,x1,gapTop,gapBottom
    }

    Params P;
    private Params best;
    private final double[] recent = new double[6];
    private int recentN = 0;
    private double bestAvg = -1;
    private final Listener listener;
    private final Random rnd = new Random(7);
    private final int w, h;
    private float pb;

    // run state
    boolean running;
    private double dynSince = -1, staticSince = -1, lastBirdT = -1, lastRestartT = -10, lastTapT = -10, idleStart = -1;
    private double runStart;
    private int score, passes, coins;
    private final List<Track> tracks = new ArrayList<>();
    private List<Vision.Pickup> lastPickups = new ArrayList<>();
    private double speed = -1; // px/s leftwards (positive)
    private double lastSpeedLog;

    // bird kinematics
    private final double[] bt = new double[16], by = new double[16];
    private int bn = 0;
    private float bx = -1, brad = 20, birdY;
    private double vy;
    private double stillSince = -1;

    // physics learning
    private boolean measuring, latSet;
    private double mTapT, mV0, mMinY, mYAtLat;
    private final List<Double> inflight = new ArrayList<>();

    // stats for display
    String lastCause = "-";
    String lastInfo = "";
    int lastScore = 0;
    boolean isDay;
    private boolean themeInit;
    int themeSwitches;
    int obstaclesSeen;
    private Snap snap = new Snap();

    Brain(Params p, int w, int h, Listener l) {
        this.P = p;
        this.best = p.copy();
        this.w = w;
        this.h = h;
        this.listener = l;
    }

    // ===================================================================
    int onFrame(Vision.Result r, double t, boolean frameStatic) {
        pb = r.playBottom > 0 ? r.playBottom : h;
        boolean day = r.brightness > 105;
        if (themeInit && day != isDay) themeSwitches++;
        isDay = day;
        themeInit = true;

        if (r.birdFound) {
            pushBird(t, r.bx, r.by);
            bx = r.bx; brad = r.br; birdY = r.by; lastBirdT = t;
        }
        // a repeated (unchanged) frame carries no motion information: do not let it drag the speed estimates to zero
        if (!frameStatic && running && r.birdFound) updateTracks(r, t);
        lastPickups = r.pickups;
        obstaclesSeen = r.obstacles.size();

        if (!running) {
            if (idleStart < 0) idleStart = t;
            boolean dynamic = !frameStatic && r.birdFound;
            if (dynamic) {
                if (dynSince < 0) dynSince = t;
                if (t - dynSince > 0.2) startRun(t);
            } else dynSince = -1;
            if (!running) {
                if (t - lastRestartT > 1.25) { lastRestartT = t; return RESTART; }
                return NONE;
            }
        }

        // ---- death detection ----
        if (!r.birdFound) {
            if (lastBirdT >= 0 && t - lastBirdT > 0.45) endRun(t);
            return NONE;
        }
        if (frameStatic) {
            if (staticSince < 0) staticSince = t;
            if (t - staticSince > 0.9) { endRun(t); return NONE; }
        } else staticSince = -1;

        learnPhysics(t);
        return control(t, r);
    }

    double speedWps() { return speed > 0 ? speed / w : 0; }

    double idleSeconds(double t) { return running || idleStart < 0 ? 0 : t - idleStart; }

    // ===================================================================
    private void startRun(double t) {
        running = true;
        idleStart = -1;
        runStart = t;
        score = 0; passes = 0; coins = 0;
        tracks.clear();
        inflight.clear();
        measuring = false;
        stillSince = -1;
        bn = 0;
        if (speed < 0.3 * w || speed > 0.9 * w) speed = 0.49 * w; // typical cactus speed seen in your logs
        P.attempts++;
    }

    private void endRun(double t) {
        running = false;
        dynSince = -1; staticSince = -1; lastRestartT = t; idleStart = t;
        String cause = classify();
        lastInfo = describeDeath();
        learnFromDeath(cause);
        lastCause = cause;
        lastScore = score;
        if (listener != null) listener.onRunEnded(P.attempts, score, cause, P);
        tracks.clear();
        bn = 0;
    }

    // ---------------------------------------------------------------
    private void pushBird(double t, float x, float y) {
        if (bn == bt.length) {
            System.arraycopy(bt, 1, bt, 0, bn - 1);
            System.arraycopy(by, 1, by, 0, bn - 1);
            bn--;
        }
        bt[bn] = t; by[bn] = y; bn++;
        // velocity: least squares over the last <=5 samples within 0.18s
        int k = 0;
        for (int i = bn - 1; i >= 0 && k < 5 && t - bt[i] <= 0.18; i--) k++;
        if (k >= 2) {
            double mt = 0, my = 0;
            for (int i = bn - k; i < bn; i++) { mt += bt[i]; my += by[i]; }
            mt /= k; my /= k;
            double num = 0, den = 0;
            for (int i = bn - k; i < bn; i++) { num += (bt[i] - mt) * (by[i] - my); den += (bt[i] - mt) * (bt[i] - mt); }
            if (den > 1e-9) vy = num / den;
        }
        if (bn >= 2 && Math.abs(by[bn - 1] - by[bn - 2]) < 1.0) {
            if (stillSince < 0) stillSince = t;
        } else stillSince = -1;
    }

    // ---------------------------------------------------------------
    private void updateTracks(Vision.Result r, double t) {
        List<Vision.Obstacle> obs = new ArrayList<>(r.obstacles);
        Collections.sort(obs, new Comparator<Vision.Obstacle>() {
            public int compare(Vision.Obstacle a, Vision.Obstacle b) { return Float.compare(a.x0, b.x0); }
        });
        boolean[] used = new boolean[tracks.size()];
        for (Vision.Obstacle o : obs) {
            boolean truncRight = o.x1 >= w - 3;
            int bi = -1; float bd = 1e9f;
            for (int i = 0; i < tracks.size(); i++) {
                if (used[i]) continue;
                Track tr = tracks.get(i);
                double dt = t - tr.lastT;
                float pred = (float) (tr.x0 + tr.vx * dt);
                float d = Math.abs(pred - o.x0);
                if (d < bd) { bd = d; bi = i; }
            }
            float tol = Math.max(0.10f * w, 10f);
            Track tr;
            if (bi >= 0 && bd < tol) {
                tr = tracks.get(bi); used[bi] = true;
                double dt = t - tr.lastT;
                if (dt > 0.004) {
                    double v = (o.x0 - tr.x0) / dt;
                    if (!truncRight && o.x0 > 1) tr.vx = tr.age < 2 ? v : tr.vx * 0.65 + v * 0.35;
                    float gc = o.gapCenter(), pgc = (tr.gapTop + tr.gapBottom) * 0.5f;
                    float vg = (float) ((gc - pgc) / dt);
                    tr.vGap = tr.age < 2 ? 0 : tr.vGap * 0.7f + vg * 0.3f;
                }
                tr.age++;
            } else {
                tr = new Track();
                tr.firstT = t;
                tr.vx = -(speed > 0 ? speed : 0.3 * w);
                tracks.add(tr);
                obstacles++;
            }
            tr.x0 = o.x0;
            if (!truncRight) { tr.x1 = o.x1; tr.width = o.x1 - o.x0; }
            else tr.x1 = o.x0 + (tr.width > 0 ? tr.width : 0.24f * w);
            tr.gapTop = o.gapTop; tr.gapBottom = o.gapBottom; tr.gapSize = o.gapSize();
            if (o.golden) tr.golden = true;
            tr.lastT = t;
        }
        // drop stale tracks
        for (int i = tracks.size() - 1; i >= 0; i--) {
            Track tr = tracks.get(i);
            if (t - tr.lastT > 0.35 || tr.x1 < -10) tracks.remove(i);
        }
        // speed from median of established tracks
        List<Double> vs = new ArrayList<>();
        for (Track tr : tracks) if (tr.age >= 3 && tr.vx < -1 && t - tr.lastT < 0.1) vs.add(-tr.vx);
        if (!vs.isEmpty()) {
            Collections.sort(vs);
            double med = vs.get(vs.size() / 2);
            if (med < 0.3 * w || med > 0.9 * w) { /* junk reading: ignore */ }
            else if (speed < 0) speed = med;
            else {
                double a = Math.abs(med - speed) > 0.15 * speed ? 0.3 : 0.1; // react quickly to speed changes
                speed += a * (med - speed);
            }
        }
        // scoring (estimate of the game score from what we see)
        if (running && bx > 0) {
            for (Track tr : tracks) {
                if (!tr.scored && tr.age >= 2 && tr.x1 < bx - brad) {
                    tr.scored = true; passes++;
                    score += tr.golden ? 20 : 10;
                }
            }
            // emoji collected: it was beside the bird last frame and is now gone
            for (Vision.Pickup p : lastPickups) {
                if (Math.abs(p.x - bx) < brad + p.r + 6 && Math.abs(p.y - birdY) < brad + p.r + 6) {
                    boolean still = false;
                    for (Vision.Pickup q : r.pickups) if (Math.hypot(q.x - p.x, q.y - p.y) < p.r) still = true;
                    if (!still) { coins++; } // coins are NOT added to score: too many false alarms
                }
            }
        }
    }
    private int obstacles; // total tracked, for info

    // ---------------------------------------------------------------
    private double gPx() { return P.gFrac * h; }
    private double vJ() { return Math.sqrt(2 * gPx() * P.apexFrac * h); }
    private double tau() { return P.latency + P.latencyBias; }

    private void learnPhysics(double t) {
        if (bn < 3) return;
        double t0 = bt[bn - 3], t1 = bt[bn - 2], t2 = bt[bn - 1];
        double d1 = t1 - t0, d2 = t2 - t1;
        boolean freefall = t2 - lastTapT > tau() + 0.40;
        if (freefall && vy > 0 && d1 > 0.012 && d1 < 0.07 && Math.abs(d1 - d2) < 0.006) {
            double a = ((by[bn - 1] - by[bn - 2]) / d2 - (by[bn - 2] - by[bn - 3]) / d1) / ((d1 + d2) * 0.5);
            double gs = a / h;
            if (gs > 0.3 && gs < 12 && gs < 3 * P.gFrac && gs > P.gFrac / 3) P.gFrac += 0.02 * (gs - P.gFrac);
        }
        if (measuring) {
            double y = by[bn - 1], dt = t2 - t1;
            if (y < mMinY) mMinY = y;
            double vInst = dt > 1e-4 ? (by[bn - 1] - by[bn - 2]) / dt : 0;
            if (!latSet && vInst < -0.35 * vJ()) {
                latSet = true;
                double lat = t2 - mTapT - 0.5 * dt;
                if (lat > 0.02 && lat < 0.4) P.latency += 0.2 * (lat - P.latency);
                mYAtLat = y; mMinY = y;
            }
            boolean done = (latSet && vy > 0.15 * vJ()) || t2 - mTapT > 0.8;
            if (done) {
                if (latSet) {
                    double rise = mYAtLat - mMinY + vJ() * 0.5 * dt;
                    double f = rise / h;
                    if (f > 0.02 && f < 0.4) P.apexFrac += 0.25 * (f - P.apexFrac);
                }
                measuring = false;
            }
        }
        P.clamp();
    }

    // ---------------------------------------------------------------
    private int control(double t, Vision.Result r) {
        final double dt = 1.0 / 60.0;
        final int N = 78;
        double s = speed > 5 ? speed : 0.30 * w;
        double g = gPx(), vj = vJ(), tau = tau();
        float brEff = (float) (brad * (0.92 + P.margin));

        // upcoming obstacles, nearest first
        List<Track> up = new ArrayList<>();
        for (Track tr : tracks) if (tr.x1 + brad > bx - brad && t - tr.lastT < 0.2) up.add(tr);
        Collections.sort(up, new Comparator<Track>() {
            public int compare(Track a, Track b) { return Float.compare(a.x0, b.x0); }
        });

        float lo0 = brad + 0.012f * h, hi0 = pb - brad - 0.012f * h;
        double[] lo = new double[N], hi = new double[N], aim = new double[N];
        boolean[] coinWin = new boolean[N];
        int[] winIdx = new int[N];
        for (int k = 0; k < N; k++) {
            double tk = k * dt;
            double l = lo0, hh = hi0;
            int active = -1;
            for (int i = 0; i < up.size(); i++) {
                Track o = up.get(i);
                double ti = (o.x0 - bx - brEff) / s, to = (o.x1 - bx + brEff) / s;
                // use gap as it will be at the moment the bird is inside
                double tt = Math.min(Math.max(tk, ti), to);
                double gc = (o.gapTop + o.gapBottom) * 0.5 + dampVel(o.vGap, h) * tt;
                double half = o.gapSize * 0.5;
                gc = Math.max(half, Math.min(pb - half, gc));
                if (tk >= ti - 0.02 && tk <= to + 0.02) {
                    l = Math.max(l, gc - half + brEff);
                    hh = Math.min(hh, gc + half - brEff);
                    active = i;
                }
            }
            lo[k] = l; hi[k] = hh; winIdx[k] = active;
            double a;
            if (active >= 0) {
                Track o = up.get(active);
                double ti2 = Math.min(Math.max(tk, (o.x0 - bx - brEff) / s), (o.x1 - bx + brEff) / s);
                double gc = (o.gapTop + o.gapBottom) * 0.5 + dampVel(o.vGap, h) * ti2;
                double half = o.gapSize * 0.5;
                gc = Math.max(half, Math.min(pb - half, gc));
                a = gc + P.aimBias * Math.max(0, (hh - l) * 0.5);
            } else {
                // pre-position for the next gap
                Track nxt = null; double nti = 1e9;
                for (Track o : up) {
                    double ti = (o.x0 - bx - brEff) / s;
                    if (ti > tk && ti < nti) { nti = ti; nxt = o; }
                }
                if (nxt != null && nti - tk < 0.9) {
                    double gc = (nxt.gapTop + nxt.gapBottom) * 0.5 + dampVel(nxt.vGap, h) * Math.min(nti, 0.8);
                    double half = nxt.gapSize * 0.5;
                    gc = Math.max(half, Math.min(pb - half, gc));
                    a = gc + P.aimBias * Math.max(0, (half - brEff) * 0.5);
                } else a = (lo0 + hi0) * 0.5;
            }
            aim[k] = a;
        }
        // emoji: build a second aim track that detours through the coin, used only if it stays safe
        double[] aimCoin = aim.clone();
        boolean anyCoin = false;
        for (Vision.Pickup p : r.pickups) {
            double tc = (p.x - bx) / s;
            if (tc < 0.05 || tc > 1.0) continue;
            int kc = (int) Math.round(tc / dt);
            if (kc >= N) continue;
            if (p.y >= lo[kc] + 0.4 * brad && p.y <= hi[kc] - 0.4 * brad) {
                for (int k = Math.max(0, kc - 7); k <= Math.min(N - 1, kc + 7); k++) {
                    aimCoin[k] = (1 - P.coinGreed) * aimCoin[k] + P.coinGreed * p.y;
                    coinWin[k] = true;
                }
                anyCoin = true;
            }
        }

        // pending taps still in flight
        List<Double> pend = new ArrayList<>();
        for (int i = inflight.size() - 1; i >= 0; i--) {
            double eff = inflight.get(i) - t;
            if (eff <= -0.02) inflight.remove(i); else pend.add(Math.max(0, eff));
        }

        double db = 0.5 * P.apexFrac * h + (P.deadband - 0.20) * brad;
        double earliest = Math.max(0, P.cooldown - (t - lastTapT));
        boolean canFlap = earliest <= 1e-9;

        double[] plain = decide(aim, canFlap, pend, tau, g, vj, lo, hi, N, dt, db, t);
        double[] chosen = plain;
        if (anyCoin) {
            double[] withCoin = decide(aimCoin, canFlap, pend, tau, g, vj, lo, hi, N, dt, db, t);
            // take the detour only when it keeps nearly as much clearance as the plain path
            if (withCoin[1] >= 0.30 && withCoin[1] >= plain[1] - 0.15) chosen = withCoin;
            else java.util.Arrays.fill(coinWin, false);
        }
        boolean flapNow = chosen[0] > 0.5;

        // snapshot for cause-of-death analysis
        snap = new Snap();
        snap.y = birdY; snap.vy = (float) vy; snap.br = brad; snap.bx = bx;
        snap.tapAge = t - lastTapT; snap.chasingCoin = coinWin[Math.min(N - 1, 6)];
        for (Track o : up) { if (snap.obs.size() < 3) snap.obs.add(new float[]{o.x0, o.x1, o.gapTop, o.gapBottom}); }

        boolean starter = stillSince >= 0 && t - stillSince > 0.8 && t - lastTapT > 0.8;
        if (flapNow || starter) {
            registerTap(t);
            return TAP;
        }
        return NONE;
    }

    private static double dampVel(float v, int h) {
        double d = v * 0.8;
        double cap = 0.35 * h; // px/s
        return Math.max(-cap, Math.min(cap, d));
    }

    private void registerTap(double t) {
        boolean recent = t - lastTapT < 0.42;
        lastTapT = t;
        inflight.add(t + tau());
        if (recent) measuring = false;
        else {
            measuring = true; latSet = false;
            mTapT = t; mV0 = vy; mMinY = birdY; mYAtLat = birdY;
        }
    }

    /** Threshold rule (flap when the bird would sink half an apex below the aim), vetoed only when a look-ahead predicts a crash. */
    private double[] decide(double[] aim, boolean canFlap, List<Double> pend, double tau, double g, double vj,
                            double[] lo, double[] hi, int N, double dt, double db, double now) {
        // what the plain rule would do right now
        double yp = birdY + vy * tau + 0.5 * g * tau * tau;
        for (double e : pend) if (e < tau) { double dtau = tau - e; yp = Math.min(yp, birdY - vj * dtau + 0.5 * g * dtau * dtau + (vy + g * e) * 0); }
        int ka = Math.min(N - 1, (int) Math.round(tau / dt));
        boolean rule = canFlap && yp > aim[ka] + db && vy > -0.35 * vj && pend.isEmpty();
        double base = rollout(rule ? 0 : -1, birdY, vy, pend, tau, g, vj, lo, hi, aim, N, dt, db, now);
        boolean flap = rule;
        double score = base;
        if (canFlap) {
            double alt = rollout(rule ? -1 : 0, birdY, vy, pend, tau, g, vj, lo, hi, aim, N, dt, db, now);
            if (alt > base + 0.25 || (base < 0 && alt > base)) { flap = !rule; score = alt; }
        }
        return new double[]{flap ? 1 : 0, score};
    }

    /** Simulate: wait d steps, flap, then follow the greedy aim-following policy. */
    private double rollout(int d, double y0, double v0, List<Double> pend, double tau, double g, double vj,
                           double[] lo, double[] hi, double[] aim, int N, double dt, double db, double now) {
        double y = y0, v = v0;
        double[] eff = new double[48];
        int ne = 0;
        for (double e : pend) if (ne < 20) eff[ne++] = e;
        double lastTap = -1;
        double sinceReal = now - lastTapT;
        double minSlack = 1e9, drift = 0;
        for (int k = 0; k < N; k++) {
            double t = k * dt;
            if (k == d) { eff[ne++] = t + tau; lastTap = t; }
            for (int i = 0; i < ne; i++) {
                if (eff[i] >= t - 1e-9 && eff[i] < t + dt - 1e-9) v = -vj;
            }
            if (k != d && ne < 44) {
                double sinceTap = lastTap >= 0 ? t - lastTap : sinceReal + t;
                if (sinceTap >= P.cooldown) {
                    double yp = y + v * tau + 0.5 * g * tau * tau;
                    int ka = Math.min(N - 1, k + (int) Math.round(tau / dt));
                    if (yp > aim[ka] + db && v > -0.35 * vj) { eff[ne++] = t + tau; lastTap = t; }
                }
            }
            v += g * dt;
            y += v * dt;
            double slack = Math.min(y - lo[k], hi[k] - y);
            if (slack < 0) return -1000.0 + t * 100.0 + slack * 0.01;
            if (slack < minSlack) minSlack = slack;
            drift += Math.abs(y - aim[k]);
        }
        double br = Math.max(1.0, brad);
        return Math.min(minSlack / br, 2.0) - 0.05 * (drift / N) / br;
    }

    // ===================================================================
    private String describeDeath() {
        Snap s = snap;
        if (s == null || s.br <= 0) return "nosnap";
        java.util.Locale L = java.util.Locale.US;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(L, "y %.2f vy %.2f br %.3f tap %.2fs pb %.2f", s.y / h, s.vy / h, s.br / w, s.tapAge, pb / h));
        if (s.obs.isEmpty()) sb.append(" obs none");
        for (float[] o : s.obs) {
            sb.append(String.format(L, " [dx %.2f w %.2f gap %.2f-%.2f]", (o[0] - s.bx) / w, (o[1] - o[0]) / w, o[2] / h, o[3] / h));
        }
        return sb.toString().replace(',', ' ');
    }

    private String classify() {
        Snap s = snap;
        if (s == null || s.br <= 0) return "UNKNOWN";
        float y = s.y, br = s.br;
        if (y < br * 1.25f + 0.01f * h) return "CEILING";
        if (y > pb - br * 1.25f - 0.01f * h) return "FLOOR";
        float[] hit = null;
        for (float[] o : s.obs) if (s.bx + br * 1.15f > o[0] && s.bx - br * 1.15f < o[1]) hit = o;
        if (hit == null) {
            for (float[] o : s.obs) if (o[0] - s.bx < br * 2.4f) { hit = o; break; }
        }
        if (hit == null) return "UNKNOWN";
        float dTop = (y - br) - hit[2];
        float dBot = hit[3] - (y + br);
        boolean narrow = (hit[3] - hit[2]) < 3.2f * 2 * br;
        String c = dTop < dBot ? "TOP_PIPE" : "BOTTOM_PIPE";
        return narrow ? c + "_NARROW" : c;
    }

    private void learnFromDeath(String cause) {
        double lr = 0.4 * Math.max(0.25, 1.0 / (1.0 + 0.04 * P.attempts));
        // keep best-known settings; sometimes fall back to them after a clearly worse run
        // judge settings by the AVERAGE of the last 6 runs, so one lucky run cannot lock the learning
        if (score > P.bestScore) P.bestScore = score;
        recent[recentN % recent.length] = score;
        recentN++;
        if (recentN >= recent.length) {
            double avg = 0;
            for (double v : recent) avg += v;
            avg /= recent.length;
            if (avg >= bestAvg) {
                bestAvg = avg;
                best = P.copy();
            } else if (avg < 0.6 * bestAvg && rnd.nextDouble() < 0.4) {
                Params b = best.copy();
                b.attempts = P.attempts; b.bestScore = P.bestScore;
                b.gFrac = P.gFrac; b.apexFrac = P.apexFrac; b.latency = P.latency; // physics always stays fresh
                P = b;
                recentN = 0; bestAvg = -1; // judge the restored settings fresh
            }
        }
        boolean narrow = cause.endsWith("_NARROW");
        String c = narrow ? cause.substring(0, cause.length() - 7) : cause;
        double tapAge = snap != null ? snap.tapAge : 1;
        if (c.equals("TOP_PIPE")) {
            P.aimBias += 0.08 * lr; P.margin += (narrow ? 0.02 : 0.03) * lr;
            if (tapAge < 0.18) { P.deadband += 0.05 * lr; P.cooldown += 0.01 * lr; }
        } else if (c.equals("BOTTOM_PIPE")) {
            P.aimBias -= 0.08 * lr; P.margin += (narrow ? 0.02 : 0.03) * lr;
            P.latencyBias += 0.008 * lr; P.deadband -= 0.02 * lr;
        } else if (c.equals("CEILING")) {
            P.aimBias += 0.05 * lr; P.deadband += 0.05 * lr;
        } else if (c.equals("FLOOR")) {
            P.aimBias -= 0.05 * lr; P.latencyBias += 0.006 * lr; P.deadband -= 0.03 * lr;
        } else {
            // UNKNOWN death: nothing reliable to learn from
        }
        if (snap != null && snap.chasingCoin) P.coinGreed -= 0.15 * lr;
        P.margin -= 0.004; // slow relax so safety margins do not only grow
        P.clamp();
    }

    // ===================================================================
    String status(double t) {
        double sp = speed > 0 ? speed / w : 0;
        return (running ? "RUN " : "WAIT ") + (isDay ? "DAY" : "NIGHT") + "\n"
                + "score~" + score + " best~" + (int) P.bestScore + " tries " + P.attempts + "\n"
                + String.format("speed %.2f w/s  obs %d", sp, obstaclesSeen) + "\n"
                + String.format("g %.2f  flap %.2f  lag %.0fms", P.gFrac, P.apexFrac, (P.latency + P.latencyBias) * 1000) + "\n"
                + String.format("aim %+.2f  margin %.2f", P.aimBias, P.margin) + "\n"
                + "last: " + lastCause + " (" + lastScore + ")";
    }
}
