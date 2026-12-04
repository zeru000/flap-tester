package com.flaptester.bot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Decision making + learning. Works only on what Vision saw on screen.
 *
 * Control idea (simple on purpose): hold the bird around the centre of the gap it has to pass.
 * Flap when the bird, predicted one tap-delay into the future, sits half a flap-height below that centre.
 * Gravity, flap height and tap delay are measured live from the bird's own movement.
 */
final class Brain {
    static final int NONE = 0, TAP = 1, RESTART = 2;

    interface Listener {
        void onRunEnded(int attempt, int score, String cause, Params params);
    }

    private static final class Track {
        float x0, x1, gapTop, gapBottom, gapSize;
        float cy = -1;        // gap centre (px)
        double vc, vcUse;     // gap centre velocity px/s (moving cactus), + = down
        double vx;            // px/s (negative = moving left)
        double lastT;
        int age;
        boolean scored, logged;
        float width = -1;
        double vcMax;
        final double[] ht = new double[24]; final float[] hc = new float[24]; int hn; // gap-centre history
        float sTop, sBot; int sn; // averaged gap edges
    }

    private static final class Snap {
        float y, vy, br, bx;
        double tapAge;
        List<float[]> obs = new ArrayList<>(); // x0,x1,gapTop,gapBottom
    }

    static boolean DEBUG = false;
    Params P;
    private final Listener listener;
    private final int w, h;
    private float pb;

    // run state
    boolean running;
    private double dynSince = -1, staticSince = -1, lastBirdT = -1, lastRestartT = -10, lastTapT = -10, idleStart = -1;
    private int score;
    private final List<Track> tracks = new ArrayList<>();
    private double speed = -1; // px/s leftwards (positive)

    // bird kinematics (fresh frames only)
    private final double[] bt = new double[28], by = new double[28];
    private int bn = 0;
    private float bx = -1, brad = 20, birdY;
    private double vy;      // smooth velocity (phase detection)
    private double vyFast;  // 3-sample velocity (control): reacts to a flap within ~2 frames
    private double stillSince = -1;
    private double dtAvg = 0.03; // average time between fresh frames

    // physics learning
    private int phase = 0;                 // +1 falling, -1 rising, 0 unknown
    private double turnT = -1, turnY, apexT = -1;
    private boolean turnValid;

    // stats for display
    String lastCause = "-";
    String lastInfo = "";
    int lastScore = 0;
    boolean isDay;
    private boolean themeInit;
    int themeSwitches;
    int obstaclesSeen;
    private int lostFrames; private double lostMax, lostSince = -1; private int lostRuns;
    private double estT = -1; private float estY; private double estV;
    private Snap snap = new Snap();

    Brain(Params p, int w, int h, Listener l) {
        this.P = p;
        this.w = w;
        this.h = h;
        this.listener = l;
        this.pilot = USE_PILOT ? new Pilot(pilotParams(), w, h) : null;
        // Update 6.1: a little more room above the bottom cactus (0.006 of the screen); phone-matched simulator, two sets of
        // fresh games: 87 -> 104 and 89 -> 102 cacti on average
        if (pilot != null) pilot.padBot = 0.006;
    }

    // ===================================================================
    int onFrame(Vision.Result r, double t, boolean frameStatic) {
        lastMask = -1; lastDepth = -1;
        boolean was = running;
        int act = onFrameInner(r, t, frameStatic);
        if (pilot != null && !frameStatic) {
            // Pilot (update 4) decides every flap while a run is going; Brain keeps run tracking, scoring, logging and
            // its start / fallback restart taps. A 'Play again' press comes from whichever sees the button.
            int pa = pilot.onFrame(r, t, frameStatic);
            if (running && act != RESTART) act = pa == TAP ? TAP : NONE;
            else if (pa == RESTART) act = RESTART;
        }
        if (was && !frameStatic) record(r, t, act);
        return act;
    }

    static boolean USE_PILOT = !Boolean.getBoolean("nopilot");
    final Pilot pilot;
    /** Pilot keeps its own physics (so the two never overwrite each other); start values measured on the 30 Nov video */
    private static Params pilotParams() { Params q = new Params(); q.gFrac = 1.05; q.apexFrac = 0.0644; q.latency = 0.085; return q; }

    private int onFrameInner(Vision.Result r, double t, boolean frameStatic) {
        pb = r.playBottom > 0 ? r.playBottom : h;
        boolean day = r.brightness > 105;
        if (themeInit && day != isDay) themeSwitches++;
        isDay = day;
        themeInit = true;

        // game-over screen ('Play again' button visible): the run is over, whatever else seems to move there
        // (falling laughing emojis on that screen used to look like the bird, so the bot never pressed the button)
        if (r.btnY > 0) {
            if (running) endRun(t);
            dynSince = -1;
            if (idleStart < 0) idleStart = t;
            if (t - lastRestartT > 0.7) { lastRestartT = t; return RESTART; }
            return NONE;
        }

        // a repeated (unchanged) frame carries no motion information, so it never feeds the bird or obstacle tracking
        if (r.birdFound) {
            bx = r.bx; brad = r.br; birdY = r.by; lastBirdT = t;
            if (!frameStatic) pushBird(t, r.by);
        }
        if (!frameStatic && running && (r.birdFound || (lastBirdT >= 0 && t - lastBirdT < 0.3))) updateTracks(r, t);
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
            lostFrames++;
            if (lostSince < 0) lostSince = lastBirdT >= 0 ? lastBirdT : t;
            lostMax = Math.max(lostMax, t - lostSince);
            if (lastBirdT >= 0 && t - lastBirdT > 0.45) { endRun(t); return NONE; }
            // short loss of the bird (vision flicker): keep flying on a prediction so we never stop tapping
            if (!frameStatic && estT >= 0 && bn >= 3 && t - lastBirdT < 0.3) {
                double dt = t - estT;
                if (dt > 0 && dt < 0.2) {
                    estY += estV * dt + 0.5 * gPx() * dt * dt;
                    estV += gPx() * dt;
                    estT = t;
                    birdY = estY; vyFast = estV;
                    return pilot != null ? NONE : control(t, r);   // Update 6: Pilot flies; the old planner only cost CPU
                }
            }
            return NONE;
        }
        lostSince = -1;
        if (frameStatic) {
            if (staticSince < 0) staticSince = t;
            if (t - staticSince > 0.9) { endRun(t); return NONE; }
            return NONE;
        }
        staticSince = -1;

        if (bn < 2) return NONE;
        trackPhysics(t);
        if (ESTIM) estUpdate(t, birdY);
        estT = t; estY = birdY; estV = vyFast;
        return pilot != null ? NONE : control(t, r);   // Update 6: Pilot flies; the old planner only cost CPU
    }

    double speedWps() { return speed > 0 ? speed / w : 0; }

    double idleSeconds(double t) { return running || idleStart < 0 ? 0 : t - idleStart; }

    // ===================================================================
    private void startRun(double t) {
        running = true;
        idleStart = -1;
        score = 0;
        tracks.clear();
        stillSince = -1;
        bn = 0;
        phase = 0; turnValid = false; turnT = -1; apexT = -1; vy = 0; vyFast = 0; estT = -1; eT = -1; flapN = 0;
        lostFrames = 0; lostMax = 0; lostSince = -1;
        recReset(t);
        if (speed < 0.3 * w || speed > 0.9 * w) speed = 0.49 * w; // typical cactus speed seen in your logs
        P.attempts++;
    }

    private void endRun(double t) {
        running = false;
        dynSince = -1; staticSince = -1; lastRestartT = t; idleStart = t;
        String cause = classify();
        lastInfo = describeDeath();
        for (Track tr : tracks) if (!tr.logged && tr.age >= 2) { tr.logged = true; seqAdd(tr); }
        lastTrace = buildTrace(t);
        learnFromDeath(cause);
        lastCause = cause;
        lastScore = score;
        if (listener != null) listener.onRunEnded(P.attempts, score, cause, P);
        tracks.clear();
        bn = 0;
    }


    // ===================================================================
    // Black-box recorder: the last ~2.5 s before every death + a summary of the whole run, written on the run's log line.
    private static final int RB = 200;
    private final double[] rcT = new double[RB];
    private final float[] rcY = new float[RB], rcV = new float[RB];
    private final byte[] rcF = new byte[RB], rcTap = new byte[RB], rcMask = new byte[RB], rcDep = new byte[RB];
    private final float[][] rcOb = new float[RB][10]; // 2 nearest obstacles: x0,x1,gapTop,gapBottom, then emoji x,y
    private int rcHead, rcN;
    private int lastMask = -1, lastDepth = -1;
    private double fLastT = -1, fDtSum, fDtMax; private int fCount, fOver50, ovrCount, doomedCount, tapCount;
    private double runStartT;
    private Vision.Pickup emoNow; private int emoSeen, emoChase;
    private final StringBuilder seq = new StringBuilder();
    String lastTrace = "";

    private void recReset(double t) {
        rcHead = 0; rcN = 0; fLastT = -1; fDtSum = 0; fDtMax = 0; fCount = 0; fOver50 = 0;
        ovrCount = 0; doomedCount = 0; tapCount = 0; emoSeen = 0; emoChase = 0; runStartT = t; seq.setLength(0);
    }

    private void record(Vision.Result r, double t, int act) {
        if (fLastT >= 0) {
            double d = t - fLastT;
            if (d < 1.0) { fDtSum += d; fCount++; if (d > fDtMax) fDtMax = d; if (d > 0.05) fOver50++; }
        }
        fLastT = t;
        int i = rcHead;
        rcT[i] = t; rcY[i] = birdY; rcV[i] = (float) vyFast;
        rcF[i] = (byte) (r.birdFound ? 1 : 0); rcTap[i] = (byte) (act == TAP ? 1 : 0);
        rcMask[i] = (byte) lastMask; rcDep[i] = (byte) Math.max(-1, Math.min(120, lastDepth));
        if (act == TAP) tapCount++;
        if (lastMask == 0) doomedCount++;
        // 2 nearest obstacles that are not yet fully behind the bird
        float[] o = rcOb[i];
        java.util.Arrays.fill(o, -1f);
        Vision.Pickup pe = null;
        for (Vision.Pickup pk : r.pickups) if (pk.x > bx - 0.03 * w && (pe == null || pk.x < pe.x)) pe = pk;
        if (pe != null) { o[8] = pe.x; o[9] = pe.y; emoSeen++; }
        Track a = null, b = null;
        for (Track tr : tracks) {
            if (tr.x1 < bx - brad * 1.5f || t - tr.lastT > 0.3) continue;
            if (a == null || tr.x0 < a.x0) { b = a; a = tr; } else if (b == null || tr.x0 < b.x0) b = tr;
        }
        if (a != null) { o[0] = a.x0; o[1] = a.x1; o[2] = a.gapTop; o[3] = a.gapBottom; }
        if (b != null) { o[4] = b.x0; o[5] = b.x1; o[6] = b.gapTop; o[7] = b.gapBottom; }
        rcHead = (rcHead + 1) % RB; if (rcN < RB) rcN++;
    }

    private void seqAdd(Track tr) {
        if (tr.gapSize <= 0 || seq.length() > 2200) return;
        seq.append(String.format(Locale.US, "%d:%d:%d:%d:%d|", Math.round(1000 * tr.gapTop / h), Math.round(1000 * tr.gapBottom / h),
                Math.round(1000 * Math.max(0, tr.width) / w), Math.round(1000 * Math.max(Math.abs(tr.vcMax), 0) / h),
                Math.round(1000 * (spd(tr, speed > 0 ? speed : 0.5 * w)) / w)));
    }

    private String buildTrace(double tEnd) {
        Locale L = Locale.US;
        StringBuilder sb = new StringBuilder(4096);
        double avgDt = fCount > 0 ? fDtSum / fCount : 0;
        sb.append(String.format(L, "TRACEv2 w=%d h=%d pb=%.0f runT=%.1f frames=%d fps=%.1f dtMax=%.0fms dt>50ms=%d lastSeen=%.0fms taps=%d planOvr=%d planDoomed=%d emoSeenFrames=%d emoChaseFrames=%d",
                w, h, pb, tEnd - runStartT, fCount, avgDt > 0 ? 1.0 / avgDt : 0, fDtMax * 1000, fOver50, (tEnd - lastBirdT) * 1000, tapCount, ovrCount, doomedCount, emoSeen, emoChase));
        sb.append(" SEQ ").append(seq.length() > 0 ? seq.toString() : "-");
        sb.append(" FR ");
        // frames: msBeforeEnd:y:vy:found:tap:mask:depth:o1x0:o1x1:o1gt:o1gb:o2x0:o2x1:o2gt:o2gb  (y,gt,gb in 1/1000 h ; vy in 1/1000 h per s ; x in 1/1000 w ; -1 = none)
        int n = Math.min(rcN, 100); // about 3 s
        for (int k = n; k >= 1; k--) {
            int i = ((rcHead - k) % RB + RB) % RB;
            float[] o = rcOb[i];
            sb.append(String.format(L, "%.0f:%.0f:%.0f:%d:%d:%d:%d", (tEnd - rcT[i]) * 1000, 1000 * rcY[i] / h, 1000 * rcV[i] / h, rcF[i], rcTap[i], rcMask[i], rcDep[i]));
            for (int q = 0; q < 10; q++) {
                float v = o[q];
                if (v < -0.5f) sb.append(":-");
                else sb.append(String.format(L, ":%.0f", 1000 * v / (q >= 8 ? (q == 8 ? w : h) : ((q & 3) < 2 ? w : h))));
            }
            sb.append('|');
        }
        return sb.toString().replace(',', ' ').replace('\n', ' ');
    }

    // ---------------------------------------------------------------
    private void pushBird(double t, float y) {
        if (bn == bt.length) {
            System.arraycopy(bt, 1, bt, 0, bn - 1);
            System.arraycopy(by, 1, by, 0, bn - 1);
            bn--;
        }
        if (bn > 0) { double d = t - bt[bn - 1]; if (d > 0.005 && d < 0.12) dtAvg += 0.1 * (d - dtAvg); }
        bt[bn] = t; by[bn] = y; bn++;
        // velocity: least squares over the last <=6 samples within 0.2s
        int k = 0;
        for (int i = bn - 1; i >= 0 && k < 6 && t - bt[i] <= 0.2; i--) k++;
        if (k >= 3) {
            double mt = 0, my = 0;
            for (int i = bn - k; i < bn; i++) { mt += bt[i]; my += by[i]; }
            mt /= k; my /= k;
            double num = 0, den = 0;
            for (int i = bn - k; i < bn; i++) { num += (bt[i] - mt) * (by[i] - my); den += (bt[i] - mt) * (bt[i] - mt); }
            if (den > 1e-9) vy = num / den;
        }
        if (bn >= 3) {
            double mt3 = (bt[bn - 1] + bt[bn - 2] + bt[bn - 3]) / 3, my3 = (by[bn - 1] + by[bn - 2] + by[bn - 3]) / 3, n3 = 0, d3 = 0;
            for (int i = bn - 3; i < bn; i++) { n3 += (bt[i] - mt3) * (by[i] - my3); d3 += (bt[i] - mt3) * (bt[i] - mt3); }
            if (d3 > 1e-9) vyFast = n3 / d3;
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
        boolean[] used = new boolean[tracks.size() + obs.size() + 1];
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
                }
                tr.age++;
            } else {
                tr = new Track();
                tr.vx = -(speed > 0 ? speed : 0.49 * w);
                tracks.add(tr);
            }
            tr.x0 = o.x0;
            if (!truncRight) { tr.x1 = o.x1; tr.width = o.x1 - o.x0; }
            else tr.x1 = o.x0 + (tr.width > 0 ? tr.width : 0.26f * w);
            float ncy = (o.gapTop + o.gapBottom) * 0.5f;
            if (tr.cy >= 0 && tr.age >= 1) {
                double dtc = t - tr.lastT;
                if (dtc > 0.004 && dtc < 0.2) {
                    double inst = Math.max(-1.5 * h, Math.min(1.5 * h, (ncy - tr.cy) / dtc));
                    tr.vc = tr.age < 3 ? inst * 0.5 : tr.vc * 0.8 + inst * 0.2;
                }
            }
            if (Math.abs(tr.vc) < 0.04 * h) tr.vcUse = 0; else tr.vcUse = tr.vc;
            if (GAP_FIT) {
                // least-squares slope of the gap centre over the last 0.6 s: far less noisy than frame differences,
                // so even slow movers (which still drift 15-20 px before the bird arrives) are followed
                if (tr.hn == tr.ht.length) { System.arraycopy(tr.ht, 1, tr.ht, 0, tr.hn - 1); System.arraycopy(tr.hc, 1, tr.hc, 0, tr.hn - 1); tr.hn--; }
                tr.ht[tr.hn] = t; tr.hc[tr.hn] = ncy; tr.hn++;
                double mt = 0, mc = 0; int k = 0;
                for (int i = tr.hn - 1; i >= 0 && t - tr.ht[i] <= 0.6; i--) { mt += tr.ht[i]; mc += tr.hc[i]; k++; }
                double vfit = 0;
                if (k >= 5 && t - tr.ht[tr.hn - k] >= 0.2) {
                    mt /= k; mc /= k;
                    double num = 0, den = 0;
                    for (int i = tr.hn - k; i < tr.hn; i++) { double u = tr.ht[i] - mt; num += u * (tr.hc[i] - mc); den += u * u; }
                    if (den > 1e-9) vfit = num / den;
                }
                tr.vcUse = Math.abs(vfit) < GAP_VMIN * h ? 0 : Math.max(-0.5 * h, Math.min(0.5 * h, vfit));
            }
            if (tr.age >= 3 && Math.abs(tr.vc) > Math.abs(tr.vcMax)) tr.vcMax = tr.vc;
            tr.cy = ncy;
            float gT = o.gapTop, gB = o.gapBottom;
            if (GAP_SMOOTH) {
                // a cactus that does not move up/down: average its edges over the frames seen (single readings jitter by a few px)
                if (tr.vcUse == 0 && tr.sn > 0 && Math.abs(gT - tr.sTop) < 0.03f * h && Math.abs(gB - tr.sBot) < 0.03f * h) {
                    int n = Math.min(tr.sn + 1, 12);
                    tr.sTop += (gT - tr.sTop) / n; tr.sBot += (gB - tr.sBot) / n; tr.sn++;
                } else { tr.sTop = gT; tr.sBot = gB; tr.sn = 1; }
                gT = tr.sTop; gB = tr.sBot;
            }
            tr.gapTop = gT; tr.gapBottom = gB; tr.gapSize = gB - gT;
            tr.lastT = t;
        }
        // drop stale tracks
        for (int i = tracks.size() - 1; i >= 0; i--) {
            Track tr = tracks.get(i);
            if (t - tr.lastT > 0.35 || tr.x1 < -10) tracks.remove(i);
        }
        // speed from median of established tracks (junk readings ignored)
        List<Double> vs = new ArrayList<>();
        for (Track tr : tracks) if (tr.age >= 3 && tr.vx < -1 && t - tr.lastT < 0.1) vs.add(-tr.vx);
        if (!vs.isEmpty()) {
            Collections.sort(vs);
            double med = vs.get(vs.size() / 2);
            if (med >= 0.3 * w && med <= 0.9 * w) {
                if (speed < 0) speed = med;
                else speed += (Math.abs(med - speed) > 0.15 * speed ? 0.3 : 0.1) * (med - speed);
            }
        }
        // cactus spacing (distance between neighbouring cactus), used to imagine the next one before it appears
        {
            Track a = null, b = null;
            for (Track tr : tracks) if (tr.age >= 3 && t - tr.lastT < 0.1 && tr.x1 < w - 3) { if (a == null || tr.x0 < a.x0) { b = a; a = tr; } else if (b == null || tr.x0 < b.x0) b = tr; }
            if (a != null && b != null) {
                double d = b.x0 - a.x0;
                if (d > 0.55 * w && d < 1.2 * w) spacingEst = spacingEst < 0 ? d : spacingEst + 0.1 * (d - spacingEst);
            }
        }
        // scoring estimate: an obstacle counts once the bird has fully passed it
        if (bx > 0) {
            for (Track tr : tracks) {
                if (!tr.scored && tr.age >= 2 && tr.x1 < bx - brad) {
                    tr.scored = true;
                    score += 10;
                    if (!tr.logged) { tr.logged = true; seqAdd(tr); }
                }
            }
        }
    }

    // ---------------------------------------------------------------
    /** each cactus may move at its own speed: use its own measured speed when we have one */
    private double spd(Track tr, double dflt) {
        return (tr != null && tr.age >= 3 && tr.vx < -0.25 * w && tr.vx > -1.3 * w) ? -tr.vx : dflt;
    }

    private double gPx() { return P.gFrac * h; }
    private double apexPx() { return P.apexFrac * h; }
    private double tau() { return P.latency; }

    /**
     * Learns from the bird's own motion:
     *  - tap delay: time from our tap to the moment the bird turns from falling to rising
     *  - flap height: the drop from that turning point up to the next top
     *  - gravity: parabola fitted to a free fall (done when we tap, see fitGravity)
     */
    static boolean FREEZE = Boolean.getBoolean("freeze"); // test switch: no physics learning
    static double SETTLED_RATE = d("lrslow", 0.03);
    private int physUpdates;
    /** the game's physics never change: learn fast at first, then only slowly so noisy frames cannot shake the values */
    private double lr(double fast) {
        physUpdates++;
        return (P.attempts > 3 || physUpdates > 150) ? Math.min(fast, SETTLED_RATE) : fast;
    }
    private void trackPhysics(double t) {
        if (FREEZE) { P.gFrac = 1.09; P.apexFrac = 0.084; P.latency = 0.085; }
        double vj = Math.sqrt(2 * gPx() * apexPx());
        double thr = 0.15 * vj;
        if (phase >= 0 && vy < -thr) {
            if (phase == 1) { // falling -> rising: a flap just took effect
                int best = Math.max(0, bn - 8);
                for (int i = best; i < bn; i++) if (by[i] > by[best]) best = i;
                turnT = bt[best]; turnY = by[best];
                // the real turning point lies somewhere between the last falling frame and the first rising one:
                // take the middle (the bird keeps sinking until then)
                if (best + 1 < bn && best >= 1) {
                    double dtf = bt[best + 1] - bt[best];
                    double vFall = (by[best] - by[best - 1]) / Math.max(1e-3, bt[best] - bt[best - 1]);
                    if (dtf > 0 && dtf < 0.15 && vFall > 0) { turnT += 0.5 * dtf; turnY += vFall * 0.5 * dtf; }
                }
                double d = turnT - lastTapT;
                if (LAT_FIT) { double e = flapMoment(best); if (e > 0) { d = e - lastTapT; turnT = e; turnY = (float) flapY; } }
                turnValid = d > 0.02 && d < 0.40;
                if (turnValid) P.latency += lr(0.25) * (d - P.latency);
            }
            phase = -1;
        } else if (phase <= 0 && vy > thr) {
            if (phase == -1) { // rising -> falling: top of the flap reached
                int best = Math.max(0, bn - 8);
                for (int i = best; i < bn; i++) if (by[i] < by[best]) best = i;
                apexT = bt[best];
                if (turnValid && lastTapT < turnT) {
                    double rise = (turnY - by[best]) / h;
                    if (rise > 0.03 && rise < 0.40) P.apexFrac += lr(0.3) * (rise - P.apexFrac);
                }
                turnValid = false;
            }
            phase = 1;
        } else if (phase == 0) {
            phase = vy > 0 ? 1 : -1;
        }
        P.clamp();
    }


    static boolean LAT_FIT = !Boolean.getBoolean("nolatfit");
    private double flapY;
    /**
     * Exact moment the last flap took effect: the falling arc before it and the rising arc after it (both with known
     * gravity and jump speed) must meet there. Frame times alone are only good to +-1 frame (33 ms).
     */
    private double flapMoment(int best) {
        double g = gPx(), vj = Math.sqrt(2 * g * apexPx());
        // falling arc: frames after the previous flap settled and before this tap could act
        double su = 0, sz = 0, suu = 0, suz = 0; int k = 0;
        double tref = lastTapT;
        for (int i = 0; i < bn; i++) {
            if (bt[i] > lastTapT + 0.02 || bt[i] < lastTapT - 0.3 || bt[i] < prevEffT + 0.06) continue;
            double u = bt[i] - tref, z = by[i] - 0.5 * g * u * u;
            su += u; sz += z; suu += u * u; suz += u * z; k++;
        }
        if (k < 3) return -1;
        double den = k * suu - su * su;
        if (den < 1e-9) return -1;
        double b = (k * suz - su * sz) / den, a = (sz - b * su) / k;
        int i0 = Math.max(0, best - 2), i1 = Math.min(bn - 1, best + 3);
        if (i1 - i0 < 3) return -1;
        double bestE = -1, bestS = 1e18;
        for (double te = bt[Math.max(0, best - 1)] - 0.005; te <= bt[Math.min(bn - 1, best + 1)] + 0.005; te += 0.001) {
            double ue = te - tref, ye = a + b * ue + 0.5 * g * ue * ue;
            double sse = 0;
            for (int i = i0; i <= i1; i++) {
                double y;
                if (bt[i] <= te) { double u = bt[i] - tref; y = a + b * u + 0.5 * g * u * u; }
                else { double u = bt[i] - te; y = ye - vj * u + 0.5 * g * u * u; }
                sse += (y - by[i]) * (y - by[i]);
            }
            if (sse < bestS) { bestS = sse; bestE = te; flapY = ye; }
        }
        if (bestE > 0) prevEffT = bestE;
        return bestE;
    }
    private double prevEffT = -10;

    /** Parabola fit over the free fall since the last top; called just before we flap again. */
    private void fitGravity() {
        if (phase != 1 || apexT < 0) return;
        int n = 0;
        double mt = 0;
        for (int i = 0; i < bn; i++) if (bt[i] >= apexT && bt[i] > lastTapT) { n++; mt += bt[i]; }
        if (n < 8) return;
        mt /= n;
        double s0 = 0, s1 = 0, s2 = 0, s3 = 0, s4 = 0, y0 = 0, y1 = 0, y2 = 0;
        double tmin = 1e9, tmax = -1e9;
        for (int i = 0; i < bn; i++) {
            if (!(bt[i] >= apexT && bt[i] > lastTapT)) continue;
            double u = bt[i] - mt, y = by[i];
            tmin = Math.min(tmin, bt[i]); tmax = Math.max(tmax, bt[i]);
            s0 += 1; s1 += u; s2 += u * u; s3 += u * u * u; s4 += u * u * u * u;
            y0 += y; y1 += u * y; y2 += u * u * y;
        }
        if (tmax - tmin < 0.2) return;
        // solve [s0 s1 s2; s1 s2 s3; s2 s3 s4] * [a0 a1 a2]^T = [y0 y1 y2]^T (Cramer)
        double det = s0 * (s2 * s4 - s3 * s3) - s1 * (s1 * s4 - s3 * s2) + s2 * (s1 * s3 - s2 * s2);
        if (Math.abs(det) < 1e-12) return;
        double a2 = (s0 * (s2 * y2 - y1 * s3) - s1 * (s1 * y2 - y1 * s2) + y0 * (s1 * s3 - s2 * s2)) / det;
        double gs = 2 * a2 / h;
        if (gs > 0.35 * P.gFrac && gs < 3.0 * P.gFrac) P.gFrac += lr(0.3) * (gs - P.gFrac);
        P.clamp();
    }

    // ---------------------------------------------------------------
    private int control(double t, Vision.Result r) {
        double s = speed > 5 ? speed : 0.49 * w;
        double g = gPx(), A = apexPx(), tau = tau();
        double vj = Math.sqrt(2 * g * A);
        P.aimBias = 0; // fixed: centre of the gap
        double rad = brad * (1.08 + Math.min(0.15, P.margin));

        // upcoming obstacles, nearest first (an obstacle counts until the bird has fully passed it)
        List<Track> up = new ArrayList<>();
        for (Track tr : tracks) if (tr.x1 > bx - rad && t - tr.lastT < 0.2 && tr.gapSize > 0.15 * h && tr.gapSize < 0.45 * h) up.add(tr);
        Collections.sort(up, new Comparator<Track>() {
            public int compare(Track a, Track b) { return Float.compare(a.x0, b.x0); }
        });
        Track focus = up.size() > 0 ? up.get(0) : null;
        Track after = up.size() > 1 ? up.get(1) : null;
        boolean inside = focus != null && focus.x0 < bx + rad;
        Track tgt = focus;
        boolean clearing = inside && after != null && (focus.x1 - (bx - rad)) / spd(focus, s) < tau + 0.05;
        if (clearing) tgt = after;
        double tE = tau + 0.5 * dtAvg; // a tap now lands on average half a frame later than the best moment

        double lowest = rad + A * 0.5 + 3, highest = pb - rad - A * 0.5 - 3;
        double target;
        if (tgt == null) target = 0.47 * pb;
        else {
            // aim where the gap WILL be (cactus can move up and down)
            double tArr = Math.max(0, (tgt.x0 - (bx + rad)) / spd(tgt, s));
            double lead = (inside && tgt == focus) ? tau + 0.25 : Math.min(1.0, Math.max(tau + 0.25, tArr));
            double center = (tgt.gapTop + tgt.gapBottom) * 0.5 + tgt.vcUse * lead;
            double half = tgt.gapSize * 0.5;
            target = center + P.aimBias * Math.max(0, half - rad);
            // still inside the current gap but the next one is higher/lower: drift towards it, staying well inside this one
            if (inside && after != null && tgt == focus) {
                double cc = (focus.gapTop + focus.gapBottom) * 0.5 + focus.vcUse * (tau + 0.25);
                double band = 0.8 * Math.max(0, focus.gapSize * 0.5 - rad - A * 0.5);
                double nc = (after.gapTop + after.gapBottom) * 0.5 + after.vcUse * 0.5;
                // only start once the previous pipe is nearly done: drift allowed in the second half of the overlap
                double leftFrac = (focus.x1 - (bx - rad)) / Math.max(1.0, focus.x1 - focus.x0 + 2 * rad);
                if (leftFrac < 0.97) target = Math.max(cc - band, Math.min(cc + band, nc));
            } else if (inside && after == null && tgt == focus && MID_K > 0) {
                // next gap not on screen yet: it can be anywhere from 0.33 to 0.75 h, so wait on the side of this gap
                // that is nearer the middle of that range (a high gap followed by a very low one is the classic killer)
                double cc = (focus.gapTop + focus.gapBottom) * 0.5 + focus.vcUse * (tau + 0.25);
                double band = MID_BAND * Math.max(0, focus.gapSize * 0.5 - rad - A * 0.5);
                double mid = MID_Y * pb;
                target = Math.max(cc - band, Math.min(cc + band, cc + MID_K * (mid - cc)));
            }
        }
        target = Math.max(lowest, Math.min(highest, target));

        // limits the bird must respect around the time a flap would peak
        double limTop = rad, limBot = pb - rad;
        if (focus != null && focus.x1 > bx - rad) {
            double tReach = (focus.x0 - (bx + rad)) / spd(focus, s);
            if (tReach < tau + vj / g + 0.15) {
                limTop = focus.gapTop + focus.vcUse * (tE + vj / g) + rad;
                limBot = focus.gapBottom + focus.vcUse * (tE + 0.2) - rad;
            }
        }

        snap = new Snap();
        snap.y = birdY; snap.vy = (float) vyFast; snap.br = brad; snap.bx = bx;
        snap.tapAge = t - lastTapT;
        for (Track o : up) { if (snap.obs.size() < 3) snap.obs.add(new float[]{o.x0, o.x1, o.gapTop, o.gapBottom}); }

        boolean starter = stillSince >= 0 && t - stillSince > 0.7 && t - lastTapT > 0.7;
        if (starter) { registerTap(t); return TAP; }

        // a tap is still on its way to the game: wait for its effect
        if (t - lastTapT < (ESTIM ? TAP_GAP : tau + 2.5 * dtAvg + 0.03)) return NONE;

        // smoother state: fit a free-fall parabola (known gravity) through every frame since the last flap took effect
        double y0 = birdY, v0 = vyFast;
        if (PHYS_FIT && bn >= 3 && bt[bn - 1] >= t - 1e-6) {
            double tFrom = Math.max(t - FIT_WIN, lastTapT + tau + 0.5 * dtAvg + 0.03);
            double tl = bt[bn - 1];
            double su = 0, sz = 0, suu = 0, suz = 0; int k = 0;
            for (int i = bn - 1; i >= 0 && bt[i] >= tFrom; i--) {
                double u = bt[i] - tl, z = by[i] - 0.5 * g * u * u;
                su += u; sz += z; suu += u * u; suz += u * z; k++;
            }
            if (k >= 3) {
                double den = k * suu - su * su;
                if (den > 1e-9) {
                    double b = (k * suz - su * sz) / den, a = (sz - b * su) / k;
                    if (Math.abs(b - vyFast) < 0.35 * vj) { y0 = a; v0 = b; fitUsed++; }
                }
            }
        }
        double yE = y0 + v0 * tE + 0.5 * g * tE * tE; // where the bird will be when a tap now takes effect
        double vEst = Double.NaN;
        if (ESTIM && eT >= 0) { predict(t + tE); yE = prY; vEst = prV; } // includes flaps already sent but not yet seen
        boolean want = yE > target + A * 0.5 + (P.deadband - 0.2) * brad;
        boolean hitsTop = yE - A < limTop;
        boolean emergency = yE > limBot - 0.3 * rad;
        boolean wantTap = want && (!hitsTop || emergency);
        boolean centreTap = wantTap;

        // the planner overrides the centre rule only when one of the two choices would lead to a certain crash
        double vE = Double.isNaN(vEst) ? v0 + g * tE : vEst;
        int mask;
        if (V_MODE) {
            mask = planValue(up, s, yE, vE, tE, brad * (1.0 + Math.min(0.15, Math.max(0, P.margin))), g, vj);
            if (mask == 0) { // nothing survives the whole horizon: fall back to the old "survive longest" answer
                mask = planMask(up, s, yE, vE, tE, brad * (1.0 + Math.min(0.15, Math.max(0, P.margin))), g, vj);
            }
        } else mask = planMask(up, s, yE, vE, tE, brad * (1.0 + Math.min(0.15, Math.max(0, P.margin))), g, vj);
        lastMask = mask; lastDepth = planDepth;
        // both choices survive: if the centre rule's choice leaves little room, take the one that keeps the bird furthest from everything
        if (V_MODE && mask == 3) {
            int pick = wantTap ? 1 : 0;
            double mine = pVal[pick], other = pVal[1 - pick];
            if (mine < V_CAP * brad && other > mine + V_EPS * brad) wantTap = !wantTap;
        }
        // exhaustive planner (every tap sequence, 1/60 s steps, up to the last cactus on screen): of the choices that
        // survive, keep the one that leaves the bird free to reach the most heights afterwards (the next gap is unknown)
        boolean p2ok = false;
        if (PLAN3) {
            double block = ESTIM ? TAP_GAP : tau + 2.5 * dtAvg + 0.03;
            for (double m : P2_MARGINS) {
                long t0n = System.nanoTime();
                int m3 = plan3(up, s, yE, vE, tE, brad * (1.0 + m), g, vj, t, block);
                planNs += System.nanoTime() - t0n; planCalls++;
                if (m3 > 0) {
                    p2ok = true;
                    mask = m3; lastMask = m3; lastDepth = planDepth;
                    if (m3 == 3) {
                        if (p3Cnt[1] > p3Cnt[0]) wantTap = true;
                        else if (p3Cnt[0] > p3Cnt[1]) wantTap = false;
                    }
                    break;
                }
            }
        }
        if (PLAN3) { if (p2ok) p3ok++; else p3fail++; }
        if (PLAN2 && !p2ok) {
            double block = ESTIM ? TAP_GAP : tau + 2.5 * dtAvg + 0.03;
            for (double m : P2_MARGINS) {
                int m2 = plan2(up, s, yE, vE, tE, brad * (1.0 + m), g, vj, t, block);
                if (m2 > 0) {
                    p2ok = true;
                    mask = m2; lastMask = m2; lastDepth = planDepth;
                    if (m2 == 3) {
                        if (p2Cov[1] > p2Cov[0] + P2_COVD) wantTap = true;
                        else if (p2Cov[0] > p2Cov[1] + P2_COVD) wantTap = false;
                    }
                    break;
                }
            }
        }
        // emoji (+10): detour for it only when a plan exists that gets it AND still survives the whole horizon with a safety margin
        Vision.Pickup emo = null;
        for (Vision.Pickup pk : r.pickups) if (pk.x > bx - 0.03 * w && (emo == null || pk.x < emo.x)) emo = pk;
        emoNow = emo;
        if (emo != null && mask > 0 && !p2ok && !Boolean.getBoolean("nochase")) {
            double tA = (emo.x - bx) / s;
            if (tA > tE + 0.05 && tA < 2.2) {
                pEmo = true; pEx = emo.x; pEy = emo.y; pEr = emo.r; pEsp = s;
                int gm = planMask(up, s, yE, vE, tE, brad * (1.0 + Math.min(0.15, Math.max(0, P.margin))), g, vj, new double[]{0.25, 0.12}, true, tA + 0.3);
                pEmo = false;
                if (gm > 0) { mask = gm; emoChase++; }
            }
        }
        boolean tap = wantTap;
        if (mask == 1) tap = false;
        else if (mask == 2) tap = true;
        if (DEBUG && tap != centreTap) System.out.printf("   PLAN override t=%.2f mask=%d depth=%d wantTap=%b%n", t, mask, planDepth, wantTap);
        if (tap != centreTap) ovrCount++;
        if (tap) { registerTap(t); return TAP; }
        return NONE;
    }

    // ===================================================================
    // Flight planner: looks ~2 s ahead and answers "can the bird still survive if I tap now / if I wait?"
    // It does not choose the aim point (the centre rule does); it only vetoes taps/waits that lead to a certain
    // crash (coming down from a high gap into a very low one, a gap that slides up/down, a small gap ...).
    private static final double P_DT = 0.05, P_TAPGATE = 0.55;
    private static final int P_YSTEP = 2;
    private static final double P_VSTEP = 16;
    private int pYB, pVB;
    private double pVmin;
    private byte[] pmA, pmB;
    private float[] pyA, pyB, pvA, pvB;
    private int[] pliA, pliB;
    private final double[] pOb = new double[6 * 6]; // up to 6 obstacles: x0,x1,speed,centre,half gap,centre velocity
    private int pNo;
    int planDepth;     // steps the best plan survived (debug)
    private boolean pEmo; private double pEx, pEy, pEr, pEsp; // optional emoji gate: be at the emoji when it passes the bird

    private void planAlloc(double vj) {
        int yb = (int) (pb / P_YSTEP) + 3;
        double vmin = -vj * 1.1;
        int vb = (int) ((1.7 * h - vmin) / P_VSTEP) + 3;
        if (pmA != null && yb == pYB && vb == pVB) return;
        pYB = yb; pVB = vb; pVmin = vmin;
        int n = yb * vb;
        pmA = new byte[n]; pmB = new byte[n];
        pyA = new float[n]; pyB = new float[n]; pvA = new float[n]; pvB = new float[n];
        pliA = new int[n]; pliB = new int[n];
    }

    private int cellOf(double y, double v) {
        int yb = (int) (y / P_YSTEP); if (yb < 0) yb = 0; if (yb >= pYB) yb = pYB - 1;
        int vb = (int) ((v - pVmin) / P_VSTEP); if (vb < 0) vb = 0; if (vb >= pVB) vb = pVB - 1;
        return yb * pVB + vb;
    }

    /**
     * The ball is ROUND (measured on a real game video: a pass that a square box would call a crash by 23 px was fine).
     * Near the cactus' left/right edge only the curved part of the ball can touch the cap, so the bird may be
     * that much further up/down. This gives about 0.14 s more falling time when entering and leaving a gap.
     */
    private double ry(double xl, double xr, double rr) {
        if (!ROUND) return rr;
        double dx = Math.max(0, Math.max(xl - bx, bx - xr));
        return dx >= rr ? 0 : Math.sqrt(rr * rr - dx * dx);
    }

    private boolean pOk(double y, double tr, double rr) {
        if (y < rr || y > pb - rr) return false;
        if (pEmo) {
            double ex = pEx - pEsp * tr;
            if (Math.abs(ex - bx) <= 0.25 * (pEr + brad) && Math.abs(y - pEy) > 0.7 * (pEr + brad)) return false;
        }
        for (int j = 0; j < pNo; j++) {
            int o = j * 6;
            double xl = pOb[o] - pOb[o + 2] * tr, xr = pOb[o + 1] - pOb[o + 2] * tr;
            if (xr > bx - rr && xl < bx + rr) {
                double vc = pOb[o + 5];
                double c = pOb[o + 3] + vc * Math.min(tr, 0.7);
                double half = pOb[o + 4] - 0.22 * Math.abs(vc) * Math.min(tr, 1.0); // moving gaps: trust less further out
                if (Math.abs(y - c) > half - ry(xl, xr, rr)) return false;
            }
        }
        return true;
    }

    /**
     * Forward search over every tap/no-tap sequence (states merged on a fine grid).
     * Returns bit0 = "no tap now" can survive, bit1 = "tap now" can survive, for the plan that lasts longest.
     * 0 = both doomed.  planDepth tells how many steps that plan lasted.
     */
    private int plan(double y0, double v0, double tE, double rr, double horizon, double g, double vj) {
        planAlloc(vj);
        int N = Math.max(3, Math.min(60, (int) Math.ceil(horizon / P_DT)));
        byte[] cm = pmA, nm = pmB; float[] cy = pyA, ny = pyB, cv = pvA, nv = pvB; int[] cl = pliA, nl = pliB;
        int cn = 0, nn;
        double vmaxC = 1.7 * h;
        int c0 = cellOf(y0, v0);
        cm[c0] = 0; cy[c0] = (float) y0; cv[c0] = (float) v0; cl[cn++] = c0;
        int result = 0;
        for (int i = 0; i < N; i++) {
            nn = 0;
            double tr = tE + (i + 1) * P_DT;
            int alive = 0;
            for (int k = 0; k < cn; k++) {
                int c = cl[k];
                double y = cy[c], v = cv[c];
                int m = cm[c] & 3;
                alive |= m;
                for (int a = 0; a < 2; a++) {
                    double vv = v;
                    if (a == 1) {
                        if (i > 0 && v < -P_TAPGATE * vj) continue; // a real tap needs ~0.18 s after the previous one
                        vv = -vj;
                    }
                    double yn = y + vv * P_DT + 0.5 * g * P_DT * P_DT;
                    double vn = Math.min(vmaxC, vv + g * P_DT);
                    if (!pOk(yn, tr, rr)) continue;
                    int mm = i == 0 ? (a == 0 ? 1 : 2) : m;
                    int nc = cellOf(yn, vn);
                    if ((nm[nc] & 4) == 0) { nm[nc] = (byte) (4 | mm); ny[nc] = (float) yn; nv[nc] = (float) vn; nl[nn++] = nc; }
                    else nm[nc] |= mm;
                }
            }
            for (int k = 0; k < cn; k++) cm[cl[k]] = 0;
            if (nn == 0) { planDepth = i; return i == 0 ? 0 : alive; }
            byte[] tm = cm; cm = nm; nm = tm;
            float[] tf = cy; cy = ny; ny = tf; tf = cv; cv = nv; nv = tf;
            int[] tl = cl; cl = nl; nl = tl; cn = nn;
        }
        for (int k = 0; k < cn; k++) { result |= cm[cl[k]] & 3; cm[cl[k]] = 0; }
        planDepth = N;
        return result;
    }

    // ---- max-min clearance planner: same search, but every state keeps the best "smallest distance to anything" so far ----
    private float[] pcA, pcB;
    final double[] pVal = new double[2]; // [wait now, tap now]: best worst-case clearance in px over the horizon, -1 = doomed

    private double pClear(double y, double tr, double rr) {
        double c = Math.min(y - rr, pb - rr - y);
        if (c > 0.12 * h) c = 0.12 * h; // floor / ceiling only matter when close
        for (int j = 0; j < pNo; j++) {
            int o = j * 6;
            double xl = pOb[o] - pOb[o + 2] * tr, xr = pOb[o + 1] - pOb[o + 2] * tr;
            if (xr > bx - rr && xl < bx + rr) {
                double vc = pOb[o + 5];
                double cc = pOb[o + 3] + vc * Math.min(tr, 0.7);
                double half = pOb[o + 4] - 0.22 * Math.abs(vc) * Math.min(tr, 1.0);
                double d = half - ry(xl, xr, rr) - Math.abs(y - cc);
                if (d < c) c = d;
            }
        }
        return c;
    }

    /** fills pVal; returns the usual mask (bit0 wait survives, bit1 tap survives) */
    private int planValue(List<Track> up, double s, double y0, double v0, double tE, double rr, double g, double vj) {
        pNo = 0;
        double lastClear = 0;
        for (Track o : up) {
            if (pNo >= 6) break;
            int k = pNo * 6;
            double sp = spd(o, s);
            pOb[k] = o.x0; pOb[k + 1] = o.x1; pOb[k + 2] = sp;
            pOb[k + 3] = (o.gapTop + o.gapBottom) * 0.5; pOb[k + 4] = o.gapSize * 0.5; pOb[k + 5] = o.vcUse;
            pNo++;
            lastClear = Math.max(lastClear, (o.x1 - (bx - rr)) / sp);
        }
        double horizon = Math.min(V_HMAX, Math.max(0.9, tE + lastClear + 0.15));
        planAlloc(vj);
        int n = pmA.length;
        if (pcA == null || pcA.length != 2 * n) { pcA = new float[2 * n]; pcB = new float[2 * n]; }
        int N = Math.max(3, Math.min(80, (int) Math.ceil(horizon / V_DT)));
        byte[] cm = pmA, nm = pmB; float[] cy = pyA, ny = pyB, cv = pvA, nv = pvB, cc = pcA, nc = pcB; int[] cl = pliA, nl = pliB;
        int cn = 0, nn;
        double vmaxC = 1.7 * h;
        // first step: the two first actions
        int depth = 0;
        {
            nn = 0;
            for (int a = 0; a < 2; a++) {
                double vv = a == 1 ? -vj : v0;
                double tr = tE + V_DT;
                double yn = y0 + vv * V_DT + 0.5 * g * V_DT * V_DT, vn = Math.min(vmaxC, vv + g * V_DT);
                double ym = y0 + vv * V_DT * 0.5 + 0.125 * g * V_DT * V_DT;
                double c1 = Math.min(pClear(y0, tE, rr), Math.min(pClear(ym, tr - 0.5 * V_DT, rr), pClear(yn, tr, rr)));
                if (c1 < 0) continue;
                int k = cellOf(yn, vn);
                if ((cm[k] & 4) == 0) { cm[k] = 4; cy[k] = (float) yn; cv[k] = (float) vn; cc[2 * k] = -1; cc[2 * k + 1] = -1; cl[cn++] = k; }
                cc[2 * k + a] = (float) c1;
            }
            depth = cn > 0 ? 1 : 0;
        }
        for (int i = 1; i < N && cn > 0; i++) {
            nn = 0;
            double tr = tE + (i + 1) * V_DT;
            for (int k = 0; k < cn; k++) {
                int c = cl[k];
                double y = cy[c], v = cv[c];
                float va = cc[2 * c], vb = cc[2 * c + 1];
                for (int a = 0; a < 2; a++) {
                    double vv = v;
                    if (a == 1) {
                        if (v < -P_TAPGATE * vj) continue; // a real tap needs ~0.18 s after the previous one
                        vv = -vj;
                    }
                    double yn = y + vv * V_DT + 0.5 * g * V_DT * V_DT;
                    double vn = Math.min(vmaxC, vv + g * V_DT);
                    double ym = y + vv * V_DT * 0.5 + 0.125 * g * V_DT * V_DT;
                    double c1 = Math.min(pClear(ym, tr - 0.5 * V_DT, rr), pClear(yn, tr, rr));
                    if (c1 < 0) continue;
                    float na = (float) Math.min(va, c1), nb = (float) Math.min(vb, c1);
                    if (va < 0) na = -1; if (vb < 0) nb = -1;
                    int q = cellOf(yn, vn);
                    if ((nm[q] & 4) == 0) { nm[q] = 4; ny[q] = (float) yn; nv[q] = (float) vn; nc[2 * q] = na; nc[2 * q + 1] = nb; nl[nn++] = q; }
                    else { if (na > nc[2 * q]) nc[2 * q] = na; if (nb > nc[2 * q + 1]) nc[2 * q + 1] = nb; }
                }
            }
            for (int k = 0; k < cn; k++) cm[cl[k]] = 0;
            if (nn == 0) { cn = 0; break; }
            byte[] tm = cm; cm = nm; nm = tm;
            float[] tf = cy; cy = ny; ny = tf; tf = cv; cv = nv; nv = tf; tf = cc; cc = nc; nc = tf;
            int[] tl = cl; cl = nl; nl = tl; cn = nn;
            depth = i + 1;
        }
        double best0 = -1, best1 = -1;
        for (int k = 0; k < cn; k++) {
            int c = cl[k];
            if (cc[2 * c] > best0) best0 = cc[2 * c];
            if (cc[2 * c + 1] > best1) best1 = cc[2 * c + 1];
            cm[c] = 0;
        }
        int mask = 0;
        if (depth >= N) { if (best0 >= 0) mask |= 1; if (best1 >= 0) mask |= 2; }
        else { best0 = -1; best1 = -1; }
        pVal[0] = best0; pVal[1] = best1;
        planDepth = depth;
        return mask;
    }

    static boolean ROUND = !Boolean.getBoolean("square");
    static double MID_K = d("midk", 0.0), MID_BAND = d("midband", 0.8), MID_Y = d("midy", 0.56);
    static boolean GAP_SMOOTH = !Boolean.getBoolean("nogapsmooth");
    static boolean GAP_FIT = !Boolean.getBoolean("nogapfit");
    static double GAP_VMIN = d("gapvmin", 0.006);
    static boolean PHYS_FIT = !Boolean.getBoolean("nofit");
    static double FIT_WIN = d("fitwin", 0.40);
    int fitUsed;
    static boolean V_MODE = !Boolean.getBoolean("oldplan");
    static double V_DT = d("vdt", 0.04), V_HMAX = d("vh", 2.4), V_CAP = d("vcap", 0.45), V_EPS = d("veps", 0.2);
    private static double d(String k, double def) { try { String v = System.getProperty(k); return v == null ? def : Double.parseDouble(v); } catch (Exception e) { return def; } } // CAP/EPS in bird radii


    // ===================================================================
    // Planner 2: exhaustive search like a perfect player (verified offline: with full knowledge of the course such a
    // player passes 300+ cactus every time). State = (height when the bird last flapped, steps since that flap).
    static boolean PLAN2 = !Boolean.getBoolean("noplan2");
    static double P2_LATJ = d("p2latj", 0.025);
    static double P2_DT = d("p2dt", 1.0 / 60), P2_HMAX = d("p2h", 3.0), P2_TAIL = d("p2tail", 0.35);
    static int P2_COVD = (int) d("p2covd", 1);
    static double[] P2_MARGINS = {d("p2m0", 0.25), d("p2m1", 0.10), d("p2m2", 0.0)};
    final int[] p2Cov = new int[2];
    private byte[] p2A, p2B; private int[] p2LA, p2LB; private double[] p2d; private int p2K = -1, p2Y = -1;

    private int plan2(List<Track> up, double s, double y0, double v0, double tE, double rr, double g, double vj, double tNow, double block) {
        pEmo = false;
        pNo = 0;
        double lastClear = 0;
        for (Track o : up) {
            if (pNo >= 6) break;
            int k = pNo * 6;
            double sp = spd(o, s);
            pOb[k] = o.x0; pOb[k + 1] = o.x1; pOb[k + 2] = sp;
            pOb[k + 3] = (o.gapTop + o.gapBottom) * 0.5; pOb[k + 4] = o.gapSize * 0.5; pOb[k + 5] = o.vcUse;
            pNo++;
            lastClear = Math.max(lastClear, (o.x1 - (bx - rr)) / sp);
        }
        double dt = P2_DT;
        double horizon = Math.min(P2_HMAX, Math.max(0.8, lastClear + P2_TAIL));
        int N = (int) Math.ceil(horizon / dt);
        int K = N + 2;
        int YB = (int) (pb / 2) + 2;
        if (p2K != K || p2Y != YB) {
            p2K = K; p2Y = YB;
            p2A = new byte[YB * (K + 1)]; p2B = new byte[YB * (K + 1)];
            p2LA = new int[YB * (K + 1)]; p2LB = new int[YB * (K + 1)];
            p2d = new double[K + 2];
        }
        for (int k = 0; k < K + 2; k++) { double u = k * dt; p2d[k] = -vj * u + 0.5 * g * u * u; }
        int kmin = (int) Math.ceil(block / dt);
        byte[] cur = p2A, nxt = p2B; int[] cl = p2LA, nl = p2LB; int cn = 0, nn;
        int KS = K + 1;
        // label bits: 1 = first action "wait", 2 = first action "tap"
        // the "never tapped since now" path is tracked on its own (exact start velocity)
        boolean freeAlive = true;
        // tap now: the phone's delay varies, so the flap may land anywhere in [tE - LATJ, tE + LATJ].
        // Plan from the LATEST moment (T0 = tE + LATJ); the early case is the same flap 2*LATJ sooner.
        // label 2 = flap late, label 4 = flap early: "tap" survives only if both do.
        {
            double sh = Math.max(0, P2_LATJ);
            y0 = y0 + v0 * sh + 0.5 * g * sh * sh; v0 = v0 + g * sh; tE = tE + sh; tNow = tNow + sh;
            if (pOk(y0 + p2d[1], tE + dt, rr)) {
                int yb = (int) Math.round(y0 / 2); if (yb < 0) yb = 0; if (yb >= YB) yb = YB - 1;
                int c = yb * KS + 1; cur[c] = 2; cl[cn++] = c;
            }
            int es = (int) Math.round(2 * sh / dt);
            if (es > 0) {
                double ue = -es * dt;
                double yf = y0 + v0 * ue + 0.5 * g * ue * ue; // bird height when the early flap happens
                boolean okPath = true;
                for (int q = 0; q <= es && okPath; q++) okPath = pOk(yf + p2d[q], tE + ue + q * dt, rr);
                if (okPath && pOk(yf + p2d[es + 1], tE + dt, rr)) {
                    int yb = (int) Math.round(yf / 2); if (yb < 0) yb = 0; if (yb >= YB) yb = YB - 1;
                    int c = yb * KS + es + 1;
                    if (cur[c] == 0) cl[cn++] = c;
                    cur[c] |= 4;
                }
            }
        }
        int depth = 0;
        int i;
        for (i = 1; i < N; i++) {
            double tr = tE + (i + 1) * dt;
            nn = 0;
            // free path (label wait)
            if (freeAlive) {
                double u = i * dt;
                double yNow = y0 + v0 * u + 0.5 * g * u * u;
                double un = u + dt;
                double yN = y0 + v0 * un + 0.5 * g * un * un;
                boolean canTap = (tNow + u) - lastTapT >= block;
                if (canTap && pOk(yNow + p2d[1], tr, rr)) {
                    int yb = (int) Math.round(yNow / 2); if (yb < 0) yb = 0; if (yb >= YB) yb = YB - 1;
                    int c = yb * KS + 1;
                    if (nxt[c] == 0) nl[nn++] = c;
                    nxt[c] |= 1;
                }
                freeAlive = pOk(yN, tr, rr);
            }
            for (int q = 0; q < cn; q++) {
                int c = cl[q];
                byte lab = cur[c];
                cur[c] = 0;
                int yb = c / KS, k = c - yb * KS;
                double ytap = yb * 2.0;
                // keep falling / rising
                if (k + 1 <= K) {
                    double yN = ytap + p2d[k + 1];
                    if (pOk(yN, tr, rr)) {
                        int c2 = c + 1;
                        if (nxt[c2] == 0) nl[nn++] = c2;
                        nxt[c2] |= lab;
                    }
                }
                // flap now
                if (k >= kmin) {
                    double yNow = ytap + p2d[k];
                    if (pOk(yNow + p2d[1], tr, rr)) {
                        int yb2 = (int) Math.round(yNow / 2); if (yb2 < 0) yb2 = 0; if (yb2 >= YB) yb2 = YB - 1;
                        int c2 = yb2 * KS + 1;
                        if (nxt[c2] == 0) nl[nn++] = c2;
                        nxt[c2] |= lab;
                    }
                }
            }
            byte[] tb = cur; cur = nxt; nxt = tb; int[] ti = cl; cl = nl; nl = ti; cn = nn;
            if (cn == 0 && !freeAlive) break;
            depth = i;
        }
        // coverage of heights at the end of the horizon, per first action
        boolean[] cw = new boolean[48], ct = new boolean[48];
        int mask = 0; boolean tapLate = false, tapEarly = false;
        if (freeAlive) {
            mask |= 1;
            double u = N * dt; double yE2 = y0 + v0 * u + 0.5 * g * u * u;
            int b = (int) (yE2 / pb * 48); if (b >= 0 && b < 48) cw[b] = true;
        }
        for (int q = 0; q < cn; q++) {
            int c = cl[q]; byte lab = cur[c]; cur[c] = 0;
            int yb = c / KS, k = c - yb * KS;
            double y = yb * 2.0 + p2d[k];
            int b = (int) (y / pb * 48);
            if (b < 0 || b >= 48) continue;
            if ((lab & 1) != 0) { cw[b] = true; mask |= 1; }
            if ((lab & 2) != 0) { ct[b] = true; tapLate = true; }
            if ((lab & 4) != 0) tapEarly = true;
        }
        if (tapLate && (tapEarly || P2_LATJ <= 0)) mask |= 2;
        int a = 0, bb = 0;
        for (int q = 0; q < 48; q++) { if (cw[q]) a++; if (ct[q]) bb++; }
        p2Cov[0] = a; p2Cov[1] = bb;
        planDepth = depth;
        if (i < N) return 0;
        return mask;
    }


    // ===================================================================
    // Planner 3 = planner 2 + the NEXT, not yet visible cactus: it will appear one spacing behind the last one, at an
    // unknown height. Every state carries, per imagined height, which first actions (wait / flap late / flap early)
    // can still get through it. The bot picks the first action that keeps the most imagined heights passable.
    static long planNs, planCalls, p3ok, p3fail;
    static boolean PLAN3 = !Boolean.getBoolean("noplan3");
    static int P3_NH = (int) d("p3nh", 7);
    static double P3_LO = d("p3lo", 0.29), P3_HI = d("p3hi", 0.69), P3_HMAX = d("p3h", 3.6), P3_DT = d("p3dt", 1.0 / 30);
    final int[] p3Cnt = new int[2];
    private int[] q3A, q3B, q3LA, q3LB; private double[] q3d; private int q3K = -1, q3Y = -1;
    private double spacingEst = -1;

    private int plan3(List<Track> up, double s, double y0, double v0, double tE, double rr, double g, double vj, double tNow, double block) {
        pEmo = false;
        pNo = 0;
        double lastClear = 0; Track last = null;
        for (Track o : up) {
            if (pNo >= 6) break;
            int k = pNo * 6;
            double sp = spd(o, s);
            pOb[k] = o.x0; pOb[k + 1] = o.x1; pOb[k + 2] = sp;
            pOb[k + 3] = (o.gapTop + o.gapBottom) * 0.5; pOb[k + 4] = o.gapSize * 0.5; pOb[k + 5] = o.vcUse;
            pNo++;
            lastClear = Math.max(lastClear, (o.x1 - (bx - rr)) / sp);
            if (last == null || o.x0 > last.x0) last = o;
        }
        // the imagined next cactus
        double spc = spacingEst > 0.5 * w ? spacingEst : 0.81 * w;
        double vx0, vx1, vsp, vhalf;
        if (last != null) {
            double lw = last.x1 > last.x0 ? (last.width > 0 ? last.width : last.x1 - last.x0) : 0.26 * w;
            vx0 = last.x0 + spc; vx1 = vx0 + lw; vsp = spd(last, s); vhalf = Math.max(0.17 * h, last.gapSize) * 0.5;
        } else { vx0 = w + 0.05 * w; vx1 = vx0 + 0.26 * w; vsp = s; vhalf = 0.12 * h; }
        int NH = Math.max(1, Math.min(10, P3_NH));
        double[] hc = new double[NH];
        for (int k = 0; k < NH; k++) hc[k] = (NH == 1 ? 0.5 * (P3_LO + P3_HI) : P3_LO + (P3_HI - P3_LO) * k / (NH - 1)) * pb;
        double vClear = (vx1 - (bx - rr)) / vsp;
        double dt = P3_DT;
        double horizon = Math.min(P3_HMAX, Math.max(0.8, Math.max(lastClear, vClear) + 0.1));
        int N = (int) Math.ceil(horizon / dt);
        int K = N + 6;
        int YB = (int) (pb / YS) + 2, KS = K + 1;
        if (q3K != K || q3Y != YB) {
            q3K = K; q3Y = YB;
            q3A = new int[YB * KS]; q3B = new int[YB * KS]; q3LA = new int[YB * KS]; q3LB = new int[YB * KS];
            q3d = new double[K + 2];
        }
        for (int k = 0; k < K + 2; k++) { double u = k * dt; q3d[k] = -vj * u + 0.5 * g * u * u; }
        int kmin = (int) Math.ceil(block / dt);
        double sh = Math.max(0, P2_LATJ);
        int all = 0; for (int k = 0; k < NH; k++) all |= 7 << (3 * k);
        int wBits = 0, lBits = 0, eBits = 0;
        for (int k = 0; k < NH; k++) { wBits |= 1 << (3 * k); lBits |= 2 << (3 * k); eBits |= 4 << (3 * k); }
        // per step: allowed height range for the visible cactus, and per imagined height for the next one
        if (q3Lo == null || q3Lo.length < N + 2) { q3Lo = new double[N + 2]; q3Hi = new double[N + 2]; q3HL = new double[(N + 2) * NH]; q3HH = new double[(N + 2) * NH]; q3VO = new boolean[N + 2]; }
        for (int i = 0; i <= N; i++) {
            double tr = tE + sh + (i + 1) * dt; // note: tE is shifted below by sh, so use the shifted time
            bounds(tr, rr);
            q3Lo[i] = bLo; q3Hi[i] = bHi;
            double xl = vx0 - vsp * tr, xr = vx1 - vsp * tr; // positions are "now"; tr counts from now
            q3VO[i] = xr > bx - rr && xl < bx + rr;
            if (q3VO[i]) {
                double vr = ry(xl, xr, rr);
                for (int k = 0; k < NH; k++) { q3HL[i * NH + k] = hc[k] - vhalf + vr; q3HH[i * NH + k] = hc[k] + vhalf - vr; }
            }
        }
        int[] cur = q3A, nxt = q3B, cl = q3LA, nl = q3LB; int cn = 0, nn;
        // late/early flap (see plan2)
        double sh2 = sh;
        y0 = y0 + v0 * sh2 + 0.5 * g * sh2 * sh2; v0 = v0 + g * sh2; double tE0 = tE; tE = tE + sh2; tNow = tNow + sh2;
        if (okAt(0, y0 + q3d[1])) {
            int yb = clampYB((int) Math.round(y0 / YS), YB); int c = yb * KS + 1; cur[c] = lBits; cl[cn++] = c;
        }
        int es = (int) Math.round(2 * sh2 / dt);
        if (es > 0) {
            double ue = -es * dt, yf = y0 + v0 * ue + 0.5 * g * ue * ue;
            boolean okPath = true;
            for (int q = 0; q <= es && okPath; q++) okPath = pOk(yf + q3d[q], tE + ue + q * dt, rr);
            if (okPath && es + 1 <= K && okAt(0, yf + q3d[es + 1])) {
                int yb = clampYB((int) Math.round(yf / YS), YB); int c = yb * KS + es + 1;
                if (cur[c] == 0) cl[cn++] = c;
                cur[c] |= eBits;
            }
        }
        int freeLab = wBits;
        int i;
        for (i = 1; i < N; i++) {
            int si = i; // bounds index for time tE + (i+1)*dt
            double lo = q3Lo[si], hi = q3Hi[si];
            boolean vOver = q3VO[si]; int ho = si * NH;
            nn = 0;
            if (freeLab != 0) {
                double u = i * dt, yNow = y0 + v0 * u + 0.5 * g * u * u, un = u + dt, yN = y0 + v0 * un + 0.5 * g * un * un;
                if ((tNow + u) - lastTapT >= block) {
                    double yT = yNow + q3d[1];
                    if (yT >= lo && yT <= hi && tapRobust(i, yNow, v0 + g * u, vj, N)) {
                        int lab = freeLab & ~(vOver ? killAt(yT, ho, NH) : 0);
                        if (lab != 0) {
                            int c = clampYB((int) Math.round(yNow / YS), YB) * KS + 1;
                            if (nxt[c] == 0) nl[nn++] = c;
                            nxt[c] |= lab;
                        }
                    }
                }
                freeLab = (yN >= lo && yN <= hi) ? freeLab & ~(vOver ? killAt(yN, ho, NH) : 0) : 0;
            }
            for (int q = 0; q < cn; q++) {
                int c = cl[q]; int lab = cur[c]; cur[c] = 0;
                int yb = c / KS, k = c - yb * KS;
                double ytap = yb * YS;
                if (k + 1 <= K) {
                    double yN = ytap + q3d[k + 1];
                    if (yN >= lo && yN <= hi) {
                        int l2 = vOver ? lab & ~killAt(yN, ho, NH) : lab;
                        if (l2 != 0) { int c2 = c + 1; if (nxt[c2] == 0) nl[nn++] = c2; nxt[c2] |= l2; }
                    }
                }
                if (k >= kmin) {
                    double yNow = ytap + q3d[k], yT = yNow + q3d[1];
                    if (yT >= lo && yT <= hi && tapRobust(i, yNow, -vj + g * k * dt, vj, N)) {
                        int l2 = vOver ? lab & ~killAt(yT, ho, NH) : lab;
                        if (l2 != 0) { int c2 = clampYB((int) Math.round(yNow / YS), YB) * KS + 1; if (nxt[c2] == 0) nl[nn++] = c2; nxt[c2] |= l2; }
                    }
                }
            }
            int[] tb = cur; cur = nxt; nxt = tb; int[] ti = cl; cl = nl; nl = ti; cn = nn;
            if (cn == 0 && freeLab == 0) break;
        }
        int got = freeLab;
        for (int q = 0; q < cn; q++) { got |= cur[cl[q]]; cur[cl[q]] = 0; }
        planDepth = i;
        int cw = 0, ct = 0;
        for (int k = 0; k < NH; k++) {
            int b = (got >> (3 * k)) & 7;
            if ((b & 1) != 0) cw++;
            if ((b & 2) != 0 && ((b & 4) != 0 || sh <= 0)) ct++;
        }
        p3Cnt[0] = cw; p3Cnt[1] = ct;
        int mask = (cw > 0 ? 1 : 0) | (ct > 0 ? 2 : 0);
        return mask;
    }


    private double[] q3Lo, q3Hi, q3HL, q3HH; private boolean[] q3VO; private double bLo, bHi;
    static double YS = d("p3ys", 2.0);
    static double FUT_LATJ = d("futlatj", 0.0); static int FUT_STEPS = (int) d("futsteps", 6);
    /**
     * A flap that lands +-FUT_LATJ late/early shifts the whole following arc by (fall speed + jump speed) * FUT_LATJ.
     * Check that the next few steps (until the bot can correct with another flap) stay clear even with that shift.
     */
    private boolean tapRobust(int i, double yNow, double vBefore, double vj, int N) {
        if (FUT_LATJ <= 0) return true;
        double U = Math.abs(vBefore + vj) * FUT_LATJ;
        if (U < 1) return true;
        for (int q = 1; q <= FUT_STEPS; q++) {
            int si = i + q - 1; if (si > N) break;
            double y = yNow + q3d[q];
            if (y - U < q3Lo[si] || y + U > q3Hi[si]) return false;
        }
        return true;
    }
    private boolean okAt(int si, double y) { return y >= q3Lo[si] && y <= q3Hi[si] && true; }
    private int killAt(double y, int ho, int NH) {
        int k = 0;
        for (int j = 0; j < NH; j++) if (y < q3HL[ho + j] || y > q3HH[ho + j]) k |= 7 << (3 * j);
        return k;
    }
    /** allowed bird-centre heights at time tr for the visible cactus (round ball), into bLo/bHi */
    private void bounds(double tr, double rr) {
        double lo = rr, hi = pb - rr;
        for (int j = 0; j < pNo; j++) {
            int o = j * 6;
            double xl = pOb[o] - pOb[o + 2] * tr, xr = pOb[o + 1] - pOb[o + 2] * tr;
            if (xr > bx - rr && xl < bx + rr) {
                double vc = pOb[o + 5];
                double c = pOb[o + 3] + vc * Math.min(tr, 0.7);
                double half = pOb[o + 4] - 0.22 * Math.abs(vc) * Math.min(tr, 1.0);
                double r2 = ry(xl, xr, rr);
                lo = Math.max(lo, c - half + r2); hi = Math.min(hi, c + half - r2);
            }
        }
        bLo = lo; bHi = hi;
    }
    private static int clampYB(int v, int YB) { return v < 0 ? 0 : (v >= YB ? YB - 1 : v); }

    /** bits of the imagined heights that this bird height collides with */
    private int kill(double y, boolean over, double vry, double[] hc, double half, int NH) {
        if (!over) return 0;
        int k = 0;
        for (int j = 0; j < NH; j++) if (Math.abs(y - hc[j]) > half - vry) k |= 7 << (3 * j);
        return k;
    }

    /** Runs the planner at decreasing safety margins and returns the mask of the first (largest) margin that survives the whole horizon. */
    private int planMask(List<Track> up, double s, double y0, double v0, double tE, double rad, double g, double vj) {
        return planMask(up, s, y0, v0, tE, rad, g, vj, new double[]{0.30, 0.15, 0.0}, false, 0);
    }

    /** needFull: return -1 unless some plan survives the whole horizon (used for the optional emoji detour). */
    private int planMask(List<Track> up, double s, double y0, double v0, double tE, double rad, double g, double vj,
                         double[] lv, boolean needFull, double minHorizon) {
        pNo = 0;
        double lastClear = 0;
        for (Track o : up) {
            if (pNo >= 6) break;
            int k = pNo * 6;
            double sp = spd(o, s);
            pOb[k] = o.x0; pOb[k + 1] = o.x1; pOb[k + 2] = sp;
            pOb[k + 3] = (o.gapTop + o.gapBottom) * 0.5; pOb[k + 4] = o.gapSize * 0.5; pOb[k + 5] = o.vcUse;
            pNo++;
            lastClear = Math.max(lastClear, (o.x1 - (bx - rad)) / sp);
        }
        double horizon = Math.min(2.6, Math.max(Math.max(0.9, minHorizon), tE + lastClear + 0.15));
        int best = 0, bestDepth = -1;
        for (double e : lv) {
            int m = plan(y0, v0, tE, rad + e * brad, horizon, g, vj);
            int full = (int) Math.ceil(horizon / P_DT);
            if (planDepth >= Math.min(60, Math.max(3, full))) return m;
            if (planDepth > bestDepth) { bestDepth = planDepth; best = m; }
        }
        planDepth = bestDepth;
        return needFull ? -1 : best;
    }

    // ---- flight tracker: follows the bird with the known physics, INCLUDING flaps already sent but not yet visible,
    // so the bot can flap again before it has seen the previous flap (needed to climb fast enough for a high gap)
    static boolean ESTIM = !Boolean.getBoolean("noestim");
    static double TAP_GAP = d("tapgap", 0.16), EST_A = d("esta", 0.15), EST_B = d("estb", 0.04);
    private double eY, eV, eT = -1, prY, prV;
    private final double[] flapT = new double[8]; private int flapN;

    /** predicted bird height/speed at time tt from the tracker state, applying every flap that lands before tt */
    private void predict(double tt) {
        double g = gPx(), vj = Math.sqrt(2 * g * apexPx()), tau = tau();
        double y = eY, v = eV, now = eT;
        for (int i = 0; i < flapN; i++) {
            double te = flapT[i] + tau;
            if (te <= now || te > tt) continue;
            double u = te - now; y += v * u + 0.5 * g * u * u; now = te; v = -vj;
        }
        double u = tt - now; y += v * u + 0.5 * g * u * u; v += g * u;
        prY = y; prV = v;
    }

    private void estUpdate(double t, double ym) {
        if (eT < 0 || t - eT > 0.25) { eY = ym; eV = vyFast; eT = t; return; }
        predict(t);
        double e = ym - prY;
        eY = prY + EST_A * e; eV = prV + EST_B * e / Math.max(0.02, dtAvg); eT = t;
    }

    private void registerTap(double t) {
        if (flapN == flapT.length) { System.arraycopy(flapT, 1, flapT, 0, flapN - 1); flapN--; }
        flapT[flapN++] = t;
        fitGravity();
        lastTapT = t;
    }

    // ===================================================================
    private String describeDeath() {
        Snap s = snap;
        if (s == null || s.br <= 0) return "nosnap";
        Locale L = Locale.US;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(L, "y %.2f vy %.2f br %.3f tap %.2fs pb %.2f g %.2f flap %.3f lag %.0f lost %d/%.2fs", s.y / h, s.vy / h, s.br / w, s.tapAge, pb / h, P.gFrac, P.apexFrac, P.latency * 1000, lostFrames, lostMax));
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
        return dTop < dBot ? "TOP_PIPE" : "BOTTOM_PIPE";
    }

    private void learnFromDeath(String cause) {
        if (score > P.bestScore) P.bestScore = score;
        double lr = 0.5 * Math.max(0.25, 1.0 / (1.0 + 0.04 * P.attempts));
        if (cause.equals("TOP_PIPE") || cause.equals("CEILING")) { P.margin += 0.01 * lr; }  // aim learning removed: in real logs it drifted to -0.24 and made runs worse
        else if (cause.equals("BOTTOM_PIPE") || cause.equals("FLOOR")) { P.margin += 0.01 * lr; }
        P.margin -= 0.002; // slow relax so safety margins do not only grow
        P.clamp();
    }

    // ===================================================================
    String status(double t) {
        double sp = speed > 0 ? speed / w : 0;
        return (running ? "RUN " : "WAIT ") + (isDay ? "DAY" : "NIGHT") + "\n"
                + "score~" + score + " best~" + (int) P.bestScore + " tries " + P.attempts + "\n"
                + String.format("speed %.2f w/s  obs %d", sp, obstaclesSeen) + "\n"
                + String.format("g %.2f  flap %.2f  lag %.0fms", P.gFrac, P.apexFrac, P.latency * 1000) + "\n"
                + String.format("aim %+.2f  margin %.2f", P.aimBias, P.margin) + "\n"
                + "last: " + lastCause + " (" + lastScore + ")";
    }
}
