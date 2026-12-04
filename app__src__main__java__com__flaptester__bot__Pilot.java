package com.flaptester.bot;

import java.util.ArrayList;
import java.util.List;

/**
 * Controller v2 ("Pilot"). Drop-in alternative to Brain: same onFrame(Vision.Result, t, static) -> NONE/TAP/RESTART.
 *
 * 1. Bird state: after each flap the path is a known parabola (flap sets the speed to -V, gravity g), so the
 *    bird is fitted with a 2-parameter least-squares line (height + speed offset) with a prior, not a 3-point diff.
 * 2. Cactus: tracked by x; each gap's centre is fitted as  m + a*sin(2 pi f t) + b*cos(2 pi f t)  over a frequency
 *    grid (moving gaps in the real game oscillate ~0.4 Hz, +-0.04 h). Static gaps collapse to a = b = 0.
 * 3. Planner: dynamic programming over "flap at step k" (1/30 s steps) up to ~2.4 s ahead. Cost per step is
 *    -log P(no hit) with a Gaussian error that grows with look-ahead time, so near danger is weighed more than far.
 *    The tap-now option is also checked with the flap landing +-latJit early/late.
 * 4. Physics (g, V, latency) learned slowly from the gap between consecutive fitted parabolas.
 */
final class Pilot {
    static final int NONE = Brain.NONE, TAP = Brain.TAP, RESTART = Brain.RESTART;
    private static double d(String k, double def) { try { String v = System.getProperty(k); return v == null ? def : Double.parseDouble(v); } catch (Exception e) { return def; } }

    // ---- tunables (harness can override with -D) ----
    static double DT = d("p.dt", 1.0 / 30), HOR = d("p.hor", 2.4), HOR_TAIL = d("p.tail", 0.25);
    static double SIG0 = d("p.sig0", 0.006), SIG1 = d("p.sig1", 0.018);   // h, h/s : error model of clearance
    static double TERM_W = d("p.termw", 2.0), TERM_MID = d("p.mid", 0.52); // terminal pull toward mid screen
    static double LATJ = d("p.latj", 0.0);                               // s, tap delay spread to be robust against
    static double MIN_FLAP_GAP = d("p.mingap", 0.03);                       // s between planned flaps
    static double YSTEP = d("p.ystep", 2);                                  // px grid
    static double FLAP_COST = d("p.flapcost", 0.002);
    static double AMP_MAX = d("p.ampmax", 0.06), F_LO = d("p.flo", 0.25), F_HI = d("p.fhi", 0.65);
    static double MOVE_SIG = d("p.movesig", 0.004), UNSURE_SIG = d("p.unsure", 0.005);                         // h, extra error per second ahead on moving gaps
    static double LEARN = d("p.learn", 0.05);
    static boolean LEARN_ON = !Boolean.getBoolean("p.nolearn"), LEARN_MOVE = Boolean.getBoolean("p.learnmove") /* off: drifts under noise (126.6 vs ~75 cactus/run) */, LEARN_LAT = !Boolean.getBoolean("p.nolearnlat"), LEARN_PHYS = !Boolean.getBoolean("p.nolearnphys");
    static double BALL_R = d("p.ballr", -1);                                // collision radius (fraction of w); <0 = from vision

    final Params P; final int w, h;
    Pilot(Params p, int w, int h) {
        this.P = p; this.w = w; this.h = h;
        // test switches: start from given physics (e.g. the video's true values)
        if (System.getProperty("p.g0") != null) P.gFrac = d("p.g0", P.gFrac);
        if (System.getProperty("p.apex0") != null) P.apexFrac = d("p.apex0", P.apexFrac);
        if (System.getProperty("p.lat0") != null) P.latency = d("p.lat0", P.latency);
    }

    // physics in px / s
    double g() { return P.gFrac * h; }
    double V() { return Math.sqrt(2 * P.gFrac * P.apexFrac) * h; }
    // the phone coach's knobs (Coach.swift); neutral values leave the planner unchanged
    double padTop = 0, padBot = 0, sigScale = 1, tapShift = 0, moveScale = 1;
    double L() { return P.latency + tapShift; }

    // ---- run state ----
    boolean running; double lastSeen = -1, runStart; int score;
    final List<Double> taps = new ArrayList<>();          // decision times of taps this run
    final List<double[]> birdS = new ArrayList<>();       // (t, y) samples since last applied flap
    double segT0;                                          // effect time of last flap (nominal), or -1 = no flap yet
    double fitA, fitB; boolean fitOk;                      // y = A + B s + g/2 s^2, s = t - segT0
    double prevA, prevB, prevT0; boolean prevOk;           // previous segment, for physics learning
    double ballR = -1;
    double lastBtn = -10; double lastFrameT = -1, frameDt = 1 / 28.0;
    /** Update 6: when the plan is to wait, the moment it means to tap next (absolute time, NaN = none). The phone fires it
     *  from a timer if no new frame has arrived by then, so a late frame no longer delays the tap. */
    double nextTapAt = Double.NaN; int kSched = -1;
    /** Update 6: share of late frames (phone hiccups) and their typical length; waiting a frame can mean waiting this long */
    double stallFrac = 0, stallDt = 0.08; static double STALL_W = d("p.stallw", 1.0);

    static final class Track {
        double xc, xt, vx, t, t0fit; int id; double hw; boolean wOk;
        double lastT() { return t; }
        final List<double[]> s = new ArrayList<>();        // t, top, bottom
        double m, a, b, f, size, resid, ph, wMov, mStat; double[] pm, pw; boolean moving, unsure, learned; int rej; double lastFit = -1;
        boolean passed;
    }
    final List<Track> tracks = new ArrayList<>();
    double speed = -1; int nextId; double gapSizeL = -1;
    double hwEst = -1;

    // diagnostics
    long planNs, planCalls; String lastInfo = "";

    int onFrame(Vision.Result r, double t, boolean frameStatic) {
        if (r.btnY >= 0) { // game over screen
            if (running) endRun();
            if (t - lastBtn > 0.7) { lastBtn = t; return RESTART; }
            return NONE;
        }
        if (!r.birdFound) {
            if (running && t - lastSeen > 0.6) endRun();
            return NONE;
        }
        if (!running) startRun(t);
        if (lastFrameT > 0 && t - lastFrameT < 0.2) frameDt += 0.05 * ((t - lastFrameT) - frameDt);
        if (lastFrameT > 0 && t - lastFrameT < 1.0) { double dd = t - lastFrameT; boolean st = dd > Math.max(0.05, 1.5 * frameDt); stallFrac += 0.02 * ((st ? 1 : 0) - stallFrac); if (st) stallDt += 0.1 * (Math.min(0.3, dd) - stallDt); }
        lastFrameT = t;
        lastSeen = t;
        if (r.br > 0) ballR = ballR < 0 ? r.br : ballR * 0.95 + r.br * 0.05;
        updateTracks(r, t);
        updateBird(t, r.by);
        return decide(t);
    }

    void startRun(double t) {
        running = true; runStart = t; taps.clear(); unconfirmed.clear(); flapsSeen.clear(); gapSizeL = -1; lastFrameT = -1; birdS.clear(); segT0 = -1; fitOk = false; prevOk = false; tracks.clear(); score = 0;
    }
    void endRun() { running = false; }

    // ------------------------------------------------------------------ bird
    /** effect times (nominal) of taps that have not shown yet */
    // taps sent but whose flap has not been seen yet (decision times); the flap moment is detected from the frames
    final List<Double> unconfirmed = new ArrayList<>();
    static double FLAP_DET = d("p.flapdet", 5.0), LOST_TAP = d("p.losttap", 0.30); static boolean CLEAN_SEG = !Boolean.getBoolean("p.noclean");   // px above the free-fall curve that confirms a flap
    void updateBird(double t, double y) {
        double V = V(), g = g();
        while (!unconfirmed.isEmpty()) {
            double tp = unconfirmed.get(0);
            if (t - tp > LOST_TAP) { unconfirmed.remove(0); continue; }    // never showed (lost tap)
            if (!fitOk || t - tp < 0.015) break;
            double yOld = yFit(t);
            if (y > yOld - FLAP_DET) break;                                   // still on the old curve
            // frames already after the flap must not bend the old fall curve: keep only samples up to the tap, refit
            if (CLEAN_SEG) {
                final double cut = tp + 0.01;
                int before = birdS.size();
                birdS.removeIf(q -> q[0] > cut);
                if (birdS.isEmpty() && before > 0) { /* nothing clean left: keep the old fit as is */ } else if (birdS.size() < before) refit();
            }
            // solve the flap moment te in [tp, t]: yOld(te) - V (t-te) + g/2 (t-te)^2 = y
            double lo = Math.max(tp, segT0), hi = t;
            for (int it = 0; it < 30; it++) {
                double te = 0.5 * (lo + hi), u = t - te, f = yFit(te) - V * u + 0.5 * g * u * u - y;
                if (f > 0) hi = te; else lo = te;   // f > 0: flap placed too late
            }
            double te = 0.5 * (lo + hi);
            unconfirmed.remove(0);
            if (LEARN_ON && LEARN_LAT && (!MEET || nMeet < 5)) { double lat = te - tp; if (lat > 0.01 && lat < 0.25) { nLat++; double lr = nLat < 10 ? 0.3 : 0.08; P.latency += lr * (lat - P.latency); latDev += (Math.abs(lat - P.latency) - latDev) * 0.1; } }
            if (fitOk && birdS.size() >= 6 && segT0 > 0) { prevA = fitA; prevB = fitB; prevT0 = segT0; prevOk = true; learnFromSegments(te); } else { prevOk = false; pfOk = false; }
            pfTap = tp;
            double y0 = yFit(te);
            segT0 = te; birdS.clear(); fitA = y0; fitB = -V; fitC = 0.5 * g; fitOk = true; priorA = y0; priorB = -V; flapsSeen.add(te);
            break;
        }
        birdS.add(new double[]{t, y});
        refit();
    }
    int nLat; double latDev = 0.02; final List<Double> flapsSeen = new ArrayList<>();
    double priorA, priorB; int nSeg;
    double yFit(double t) { double s = t - (segT0 < 0 ? 0 : segT0); return fitA + fitB * s + fitC * s * s; }
    double vFit(double t) { double s = t - (segT0 < 0 ? 0 : segT0); return fitB + 2 * fitC * s; }

    void refit() {
        // weighted LSQ for y = A + B s + C s^2 with priors: C = g/2 (sigma 8%), B = -V after a flap (sigma g*0.035 s)
        double g = g(), base = segT0 < 0 ? birdS.get(0)[0] : segT0;
        if (segT0 < 0) segT0 = base;
        double sy = NY_PX; double wy = 1 / (sy * sy);
        boolean pr = priorSet();
        double sb = g * 0.035, wb = pr ? 1 / (sb * sb) : 0;
        double sa = 20, wa = pr ? 1 / (sa * sa) : 0;
        double sc = 0.5 * g * 0.08, wc = 1 / (sc * sc);
        double[][] A = new double[3][3]; double[] R = new double[3];
        A[0][0] += wa; R[0] += wa * priorA; A[1][1] += wb; R[1] += wb * priorB; A[2][2] += wc; R[2] += wc * 0.5 * g;
        int n0 = Math.max(0, birdS.size() - 40);
        for (int i = n0; i < birdS.size(); i++) {
            double s = birdS.get(i)[0] - segT0, z = birdS.get(i)[1];
            double[] row = {1, s, s * s};
            for (int a = 0; a < 3; a++) { R[a] += wy * row[a] * z; for (int b = 0; b < 3; b++) A[a][b] += wy * row[a] * row[b]; }
        }
        if (!pr && birdS.size() < 3) { fitA = birdS.get(birdS.size() - 1)[1]; fitB = 0; fitC = 0.5 * g; fitOk = true; return; }
        double[] c = solve3(A, R);
        if (c == null) return;
        fitA = c[0]; fitB = c[1]; fitC = c[2]; fitOk = true;
    }
    static double NY_PX = d("p.ny", 1.5);
    double fitC;
    boolean priorSet() { return taps.size() > 0 && segT0 > 0 && priorB != 0; }

    /** physics learning: true flap moment = where previous and current parabolas meet */
    void learnFromSegments(double teNom) {
        if (!LEARN_ON || !LEARN_PHYS || birdS.size() < 6) return;
        // full 3-parameter fit of the segment just closed (birdS still holds it)
        int n = birdS.size(); if (n < 8) return;
        double t0 = birdS.get(0)[0];
        double[][] A = new double[3][3]; double[] B = new double[3];
        for (double[] p : birdS) { double s = p[0] - t0; double[] row = {1, s, s * s}; for (int i = 0; i < 3; i++) { B[i] += row[i] * p[1]; for (int j = 0; j < 3; j++) A[i][j] += row[i] * row[j]; } }
        double[] c = solve3(A, B); if (c == null) return;
        double span = birdS.get(n - 1)[0] - t0;
        nSeg++;
        double lr = nSeg < 15 ? 0.25 : (nSeg < 40 ? 0.1 : LEARN);
        if (span > 0.35) {
            double gm = 2 * c[2] / h; // h/s^2
            if (gm > 0.3 && gm < 4) P.gFrac += lr * (gm - P.gFrac);
        }
        // velocity at the segment start (just after previous flap) => V (only when segment started with a flap)
        if (MEET) { learnMeet(teNom, lr); return; }
        if (prevOk) {
            double v0 = c[1] / h; // h/s at t0 (first sample after the flap)
            double vAtFlap = v0 - P.gFrac * (t0 - prevT0);
            double Vm = -vAtFlap;
            if (Vm > 0.1 && Vm < 1.5) { double apex = Vm * Vm / (2 * P.gFrac); P.apexFrac += lr * (apex - P.apexFrac); }
        }
    }
    /** Update 6: flap moment = where the fall before a flap and the rise after it meet (both fitted with the learned g).
     *  The old way placed the flap using the assumed flap speed, then learned the flap speed from that place: a loop that
     *  drifted (rise learned 0.079 h when the true value was 0.068 h in the phone-matched simulator). */
    static boolean MEET = !Boolean.getBoolean("p.nomeet");
    double pfA, pfB, pfEnd, pfTap = -1; boolean pfOk; int nMeet;
    void learnMeet(double teNom, double lr) {
        // 2-parameter fit of the segment just closed, curvature fixed to the learned g: y = A + B (t - segT0) + g/2 (t - segT0)^2
        double gC = 0.5 * g(), T0 = segT0; double sw = 0, ss = 0, sss = 0, sy = 0, ssy = 0;
        for (double[] q : birdS) { double u = q[0] - T0, z = q[1] - gC * u * u; sw++; ss += u; sss += u * u; sy += z; ssy += u * z; }
        double det = sw * sss - ss * ss; if (sw < 6 || Math.abs(det) < 1e-12) { pfOk = false; return; }
        double B1 = (sw * ssy - ss * sy) / det, A1 = (sy - B1 * ss) / sw;
        double tapPrev = pfTap;
        if (pfOk && Math.abs(pfEnd - T0) < 1e-9) {
            // previous segment in the same time origin T0: y = pfA + pfB (t - P0) + gC (t - P0)^2, P0 = its start; written around T0
            double d = T0 - pfP0, A0 = pfA + pfB * d + gC * d * d, B0 = pfB + 2 * gC * d;
            if (Math.abs(B1 - B0) > 1e-6) {
                double u = (A0 - A1) / (B1 - B0);              // same curvature: the difference is a straight line
                if (Math.abs(u) < 0.12) {
                    double Vm = -(B1 + 2 * gC * u) / h, vBefore = (B0 + 2 * gC * u) / h;
                    if (Vm > 0.1 && Vm < 1.5 && vBefore > -0.2) {
                        nMeet++;
                        double apex = Vm * Vm / (2 * P.gFrac); P.apexFrac += lr * (apex - P.apexFrac);
                        if (LEARN_LAT && tapPrev > 0) { double lat = T0 + u - tapPrev; if (lat > 0.01 && lat < 0.25) { nLat++; double l2 = nMeet < 10 ? 0.3 : 0.08; P.latency += l2 * (lat - P.latency); latDev += (Math.abs(lat - P.latency) - latDev) * 0.1; } }
                    }
                }
            }
        }
        pfA = A1; pfB = B1; pfP0 = T0; pfEnd = teNom; pfOk = true;
    }
    double pfP0;
    static double[] solve3(double[][] A, double[] b) {
        double[][] m = new double[3][4];
        for (int i = 0; i < 3; i++) { System.arraycopy(A[i], 0, m[i], 0, 3); m[i][3] = b[i]; }
        for (int c = 0; c < 3; c++) {
            int p = c; for (int r = c + 1; r < 3; r++) if (Math.abs(m[r][c]) > Math.abs(m[p][c])) p = r;
            double[] tmp = m[c]; m[c] = m[p]; m[p] = tmp;
            if (Math.abs(m[c][c]) < 1e-12) return null;
            for (int r = 0; r < 3; r++) if (r != c) { double f = m[r][c] / m[c][c]; for (int k = c; k < 4; k++) m[r][k] -= f * m[c][k]; }
        }
        return new double[]{m[0][3] / m[0][0], m[1][3] / m[1][1], m[2][3] / m[2][2]};
    }

    // ------------------------------------------------------------------ cactus
    void updateTracks(Vision.Result r, double t) {
        // half width from fully visible obstacles
        for (Vision.Obstacle o : r.obstacles) {
            if (o.x0 > 2 && o.x1 < w - 3) { double hw = (o.x1 - o.x0) / 2; hwEst = hwEst < 0 ? hw : hwEst * 0.95 + hw * 0.05; }
        }
        double hw = hwEst > 0 ? hwEst : 0.1275 * w;
        double sp = speed > 0 ? speed : 0.5 * w;
        for (Track tr : tracks) tr.xt = tr.xc - sp * (t - tr.lastT());
        List<Track> seen = new ArrayList<>();
        for (Vision.Obstacle o : r.obstacles) {
            double xc;
            if (o.x0 > 2 && o.x1 < w - 3) xc = (o.x0 + o.x1) / 2;
            else if (o.x1 >= w - 3) xc = o.x0 + hw;
            else xc = o.x1 - hw;
            Track best = null; double bd = 0.12 * w;
            for (Track tr : tracks) { if (seen.contains(tr)) continue; double dd = Math.abs(tr.xt - xc); if (dd < bd) { bd = dd; best = tr; } }
            if (best == null) { best = new Track(); best.id = nextId++; tracks.add(best); best.xc = xc; best.t = t; }
            else {
                double dtt = t - best.t;
                if (dtt > 0.01 && o.x0 > 2 && o.x1 < w - 3) { double v = (best.xc - xc) / dtt; if (v > 0.1 * w && v < 1.5 * w) speed = speed < 0 ? v : speed * 0.97 + v * 0.03; }
                best.xc = xc; best.t = t;
            }
            seen.add(best);
            double top = o.gapTop, bot = o.gapBottom;
            boolean ok = o.hasTop && o.hasBottom && bot > top;
            if (ok) {
                double sz = bot - top;
                if (best.s.size() >= 3 && Math.abs(sz - best.size) > 0.05 * h) {   // one edge is off: keep the one closer to the track
                    ok = false;
                    double[] q = best.s.get(best.s.size() - 1); if (Math.abs(top - q[1]) < Math.abs(bot - q[2])) bot = top + best.size; else top = bot - best.size; ok = true;
                } else gapSizeL = gapSizeL < 0 ? sz : gapSizeL * 0.7 + sz * 0.3;
            } else if (gapSizeL > 0 && (o.hasTop || o.hasBottom)) {             // single edge: rebuild from the learned gap size
                double gsz = best.s.size() >= 3 ? best.size : gapSizeL;
                if (o.hasTop) bot = top + gsz; else top = bot - gsz;
                ok = true;
            }
            if (ok) {
                // reject gross outliers against the track's own prediction
                if (best.s.size() >= 6) { double cPred = gapCentre(best, t), c = (top + bot) / 2; if (Math.abs(c - cPred) > 0.04 * h) { best.rej++; if (best.rej < 3) ok = false; } else best.rej = 0; }
            }
            if (ok) {
                best.s.add(new double[]{t, top, bot});
                if (best.s.size() > 90) best.s.remove(0);
                fitGap(best);
            }
        }
        // spacing between neighbouring cacti (constant in this game)
        for (Track a1 : seen) for (Track b1 : seen) if (a1 != b1) { double dx = b1.xc - a1.xc; if (dx > 0.5 * w && dx < 1.2 * w && Math.abs(b1.t - a1.t) < 1e-6) spacing = spacing < 0 ? dx : spacing * 0.98 + dx * 0.02; }
        // drop tracks that left the screen
        for (int i = tracks.size() - 1; i >= 0; i--) {
            Track tr = tracks.get(i);
            double xNow = tr.xc - sp * (t - tr.t);
            if (xNow + hw < -0.3 * w || t - tr.t > 1.0 && !seen.contains(tr) && xNow > 0.3 * w) tracks.remove(i);
        }
    }

    // moving gaps in the real game: c(t) = m + A sin(2 pi f t + phase), f = 0.315 Hz, A = 0.048 h (27 video tracks, rms < 1 px)
    double moveF = d("p.movef", 0.315), moveA = d("p.movea", 0.048); // learned slowly from long tracks
    static final int NPH = 72; static double MIX_PEN = d("p.mixpen", 2.0), S2_MIN = d("p.s2min", 3.0), MOVE_PRIOR = d("p.movprior", 0.4), MOVE_K = d("p.movek", 12), UNSURE_SPAN = d("p.unspan", 0.5);

    void fitGap(Track tr) {
        int n = tr.s.size();
        double[] sz = new double[n]; for (int i = 0; i < n; i++) sz[i] = tr.s.get(i)[2] - tr.s.get(i)[1];
        double[] cp = sz.clone(); java.util.Arrays.sort(cp); tr.size = cp[n / 2];
        double mean = 0; for (double[] q : tr.s) mean += (q[1] + q[2]) / 2; mean /= n;
        double ss0 = 0; for (double[] q : tr.s) { double e = (q[1] + q[2]) / 2 - mean; ss0 += e * e; }
        tr.m = mean; tr.mStat = mean; tr.wMov = 0; tr.a = 0; tr.b = 0; tr.f = 0; tr.moving = false; tr.resid = Math.sqrt(ss0 / n);
        tr.unsure = n < 4;
        if (n < 3) return;
        double om = 2 * Math.PI * moveF, A = moveA * h, bestSS = Double.MAX_VALUE, bm = 0, bph = 0;
        if (tr.pm == null) { tr.pm = new double[NPH]; tr.pw = new double[NPH]; }
        double[] pss = new double[NPH];
        for (int k = 0; k < NPH; k++) {
            double ph = 2 * Math.PI * k / NPH, m = 0;
            for (double[] q : tr.s) m += (q[1] + q[2]) / 2 - A * Math.sin(om * q[0] + ph);
            m /= n;
            double ss = 0; for (double[] q : tr.s) { double e = (q[1] + q[2]) / 2 - m - A * Math.sin(om * q[0] + ph); ss += e * e; }
            tr.pm[k] = m; pss[k] = ss;
            if (ss < bestSS) { bestSS = ss; bm = m; bph = ph; }
        }
        // centre noise from the data: var(size) = 2 var(edge), var(centre) = var(edge)/2  ->  var(centre) = var(size)/4
        double ms = 0; for (double v : sz) ms += v; ms /= n; double vs = 0; for (double v : sz) vs += (v - ms) * (v - ms); vs /= Math.max(1, n - 1);
        double sig2 = Math.max(0.5, Math.min(25, n >= 6 ? vs / 4 : 4.0));
        double span0 = tr.s.get(n - 1)[0] - tr.s.get(0)[0];
        // static vs moving as a weighted mixture (no hard switch): log-likelihood ratio with Gaussian noise
        double s2 = Math.max(S2_MIN, Math.min(ss0, bestSS) / Math.max(1, n - 2));
        // posterior over phases (uniform prior) and static-vs-moving weight (marginal likelihoods)
        double z = 0; for (int k = 0; k < NPH; k++) { tr.pw[k] = Math.exp(-(pss[k] - bestSS) / (2 * s2)); z += tr.pw[k]; }
        for (int k = 0; k < NPH; k++) tr.pw[k] /= z;
        double logMov = -bestSS / (2 * s2) + Math.log(z / NPH), logStat = -ss0 / (2 * s2);
        double llr = logMov - logStat + Math.log(MOVE_PRIOR / (1 - MOVE_PRIOR));
        tr.wMov = n < 3 ? 0 : 1 / (1 + Math.exp(-Math.max(-30, Math.min(30, llr))));
        tr.mStat = mean; tr.m = bm; tr.ph = bph; tr.f = moveF;
        tr.moving = tr.wMov > 0.02;
        if (span0 < UNSURE_SPAN) tr.unsure = true;
        // learn A and f from long moving tracks (free 3-parameter fit over a frequency grid)
        double span = tr.s.get(n - 1)[0] - tr.s.get(0)[0];
        if (LEARN_ON && LEARN_MOVE && tr.moving && span > 1.5 && !tr.learned) {
            tr.learned = true;
            double bss = Double.MAX_VALUE, bf = moveF, ba = moveA;
            for (double f = 0.2; f <= 0.5; f += 0.005) {
                double w0 = 2 * Math.PI * f; double[][] M = new double[3][3]; double[] B = new double[3];
                for (double[] q : tr.s) { double c = (q[1] + q[2]) / 2; double[] row = {1, Math.sin(w0 * q[0]), Math.cos(w0 * q[0])}; for (int i = 0; i < 3; i++) { B[i] += row[i] * c; for (int j = 0; j < 3; j++) M[i][j] += row[i] * row[j]; } }
                double[] c3 = solve3(M, B); if (c3 == null) continue;
                double ss = 0; for (double[] q : tr.s) { double e = (q[1] + q[2]) / 2 - c3[0] - c3[1] * Math.sin(w0 * q[0]) - c3[2] * Math.cos(w0 * q[0]); ss += e * e; }
                if (ss < bss) { bss = ss; bf = f; ba = Math.hypot(c3[1], c3[2]) / h; }
            }
            if (ba > 0.01 && ba < 0.12) { moveF += 0.2 * (bf - moveF); moveA += 0.2 * (ba - moveA); }
        }
    }

    /** posterior mean of the moving hypothesis over the phase grid */
    double cMov(Track tr, double t) {
        if (tr.pw == null) return tr.m + moveA * h * Math.sin(2 * Math.PI * moveF * t + tr.ph);
        double om = 2 * Math.PI * moveF, A = moveA * h, c = 0;
        for (int k = 0; k < NPH; k++) if (tr.pw[k] > 1e-4) c += tr.pw[k] * (tr.pm[k] + A * Math.sin(om * t + 2 * Math.PI * k / NPH));
        return c;
    }
    double cMovVar(Track tr, double t, double mean) {
        if (tr.pw == null) return 0;
        double om = 2 * Math.PI * moveF, A = moveA * h, v = 0;
        for (int k = 0; k < NPH; k++) if (tr.pw[k] > 1e-4) { double e = tr.pm[k] + A * Math.sin(om * t + 2 * Math.PI * k / NPH) - mean; v += tr.pw[k] * e * e; }
        return v;
    }
    double gapCentre(Track tr, double t) {
        if (tr.wMov <= 0.01) return tr.mStat;
        double cm = cMov(tr, t);
        if (tr.wMov >= 0.99) return cm;
        return tr.wMov * cm + (1 - tr.wMov) * tr.mStat;
    }
    /** 1-sigma spread of the predicted centre (phase uncertainty + static/moving uncertainty), px */
    double mixSpread(Track tr, double t) {
        if (tr.wMov <= 0.01) return 0;
        double cm = cMov(tr, t), vm = cMovVar(tr, t, cm), c = gapCentre(tr, t);
        double v = tr.wMov * (vm + (cm - c) * (cm - c)) + (1 - tr.wMov) * (tr.mStat - c) * (tr.mStat - c);
        return Math.sqrt(Math.max(0, v));
    }

    /** prediction of the gap centre at time tq for the track nearest x (now t), or NaN */
    double predictAt(double xTrue, double t, double tq) {
        for (Track tr : tracks) { double x = tr.xc - (speed > 0 ? speed : 0) * (t - tr.t); if (Math.abs(x - xTrue) < 30 && tr.s.size() >= 2) return gapCentre(tr, tq); }
        return Double.NaN;
    }
    String trackInfo(double xTrue, double t, double cTrue) {
        for (Track tr : tracks) { double x = tr.xc - (speed > 0 ? speed : 0) * (t - tr.t); if (Math.abs(x - xTrue) < 30 && !tr.s.isEmpty())
            return String.format(java.util.Locale.US, " | trk c=%.0f (true %.0f) mov=%b unsure=%b n=%d A=%.4f f=%.3f", gapCentre(tr, t), cTrue, tr.moving, tr.unsure, tr.s.size(), moveA, moveF); }
        return " | no track";
    }
    // ------------------------------------------------------------------ planner
    double[] Cst; float[] Vf; int NY, NS; double[] arc; double[] cumArc;

    /** a tap fired by the phone's timer (nextTapAt reached with no newer frame): book it like a planned tap */
    void timerTap(double t) { taps.add(t); unconfirmed.add(t); nextTapAt = Double.NaN; }
    int decide(double t) {
        long t0n = System.nanoTime();
        int act = plan(t);
        planNs += System.nanoTime() - t0n; planCalls++;
        if (act == TAP) { taps.add(t); unconfirmed.add(t); }
        return act;
    }

    // imagined next cactus (beyond the right edge): known arrival time (constant spacing), unknown height
    static int NIMG = (int) d("p.nimg", 0); static double IMG_CAP = d("p.imgcap", 40), HOR2 = d("p.hor2", 3.3);
    double spacing = -1, gcLo = d("p.gclo", 0.287), gcHi = d("p.gchi", 0.765);
    double[] Wk; double ySt, vSt, t1St, lastFlapSt, RSt; int NSt;

    int plan(double tNow) {
        double g = g(), V = V(), L = L();
        double sp = speed > 0 ? speed : 0.5 * w;
        double hw = hwEst > 0 ? hwEst : 0.1275 * w;
        double R = BALL_R > 0 ? BALL_R * w : (ballR > 0 ? ballR * 1.08 : 0.07 * w);
        double bx = Vision.BIRD_X * w;
        double floorY = 0.94 * h;
        double t1 = tNow + L;
        double y = yFit(tNow), v = vFit(tNow), tc = tNow;
        double lastFlap = flapsSeen.isEmpty() ? -1 : flapsSeen.get(flapsSeen.size() - 1);
        for (double tp : unconfirmed) { double te = Math.max(tp + L, tNow + 0.004); lastFlap = Math.max(lastFlap, te); if (te < t1) { double u = te - tc; y += v * u + 0.5 * g * u * u; v = -V; tc = te; } }
        { double u = t1 - tc; if (u > 0) { y += v * u + 0.5 * g * u * u; v += g * u; } tc = t1; }
        // last visible cactus and the imagined one after it
        double xLast = -1e9, sizeLast = -1; Track last = null;
        for (Track tr : tracks) { if (tr.s.isEmpty()) continue; double x = tr.xc - sp * (t1 - tr.t); if (x > xLast) { xLast = x; last = tr; } }
        double spc = spacing > 0 ? spacing : 0.816 * w;
        boolean img = NIMG > 0 && last != null;
        double xImg = xLast + spc;
        maybeBuildImg(tNow);
        double tEnd = 0.8;
        useImg = false;
        if (last != null && termTab != null && (xLast + hw + R - bx) / sp > 0.15) { useImg = true; img = false; tEnd = (xLast + hw + R - bx) / sp; }
        else {
            if (last != null) tEnd = Math.max(tEnd, (xLast + hw + R - bx) / sp + HOR_TAIL);
            if (img) tEnd = Math.max(tEnd, (xImg + hw + R - bx) / sp + HOR_TAIL);
            tEnd = Math.min(tEnd, img ? HOR2 : HOR);
        }
        int N = (int) Math.ceil(tEnd / DT);
        NY = (int) Math.ceil(h / YSTEP) + 1; NS = N + 1;
        if (Cst == null || Cst.length < 3 * NS * NY) { Cst = new double[3 * NS * NY]; Wk = new double[3 * NS * NY]; Vf = new float[NS * NY]; }
        PL = NS * NY;
        if (arc == null || arc.length < NS + 1) arc = new double[NS + 1];
        for (int m = 0; m <= N; m++) { double s = m * DT; arc[m] = -V * s + 0.5 * g * s * s; }
        if (bk == null || bk.length < NS + 1) bk = new int[NS + 1];
        for (int m = 0; m <= N; m++) bk[m] = bucket(-V + g * m * DT);
        double sig0 = SIG0 * h * sigScale, sig1 = SIG1 * h * sigScale;
        int nT = tracks.size();
        double[] tops = new double[nT + 1], bots = new double[nT + 1], sg = new double[nT + 1];
        for (int i = 0; i <= N; i++) {
            double ti = t1 + i * DT, ahead = ti - tNow, sig = sig0 + sig1 * ahead;
            double lo = R, hi = floorY - R; int k = 0;
            for (Track tr : tracks) {
                if (tr.s.isEmpty()) continue;
                double x = tr.xc - sp * (ti - tr.t), dx = Math.abs(bx - x) - hw;
                if (dx >= R) continue;
                double ry = dx <= 0 ? R : Math.sqrt(Math.max(0, R * R - dx * dx)), c = gapCentre(tr, ti);
                tops[k] = c - tr.size / 2 + ry + padTop * h; bots[k] = c + tr.size / 2 - ry - padBot * h;
                sg[k] = Math.sqrt(sig * sig + (tr.moving ? sq(MOVE_SIG * moveScale * h * ahead) : 0) + (tr.unsure ? sq(UNSURE_SIG * h) : 0) + sq(mixSpread(tr, ti)));
                k++;
            }
            fillRow(Cst, i, lo, hi, sig, tops, bots, sg, k);
        }
        ySt = y; vSt = v; t1St = t1; lastFlapSt = lastFlap; RSt = R; NSt = N;
        double cTap, cWait;
        if (!img) {
            double[] r = evalOptions(Cst, N);
            cTap = r[0]; cWait = r[1];
        } else {
            cTap = 0; cWait = 0;
            double gs = last.size, sigI = sig0 + sig1 * 1.5;
            for (int q = 0; q < NIMG; q++) {
                double cI = (gcLo + (q + 0.5) / NIMG * (gcHi - gcLo)) * h;
                System.arraycopy(Cst, 0, Wk, 0, 3 * PL);
                for (int i = 0; i <= N; i++) {
                    double ti = t1 + i * DT, x = xImg - sp * (ti - t1), dx = Math.abs(bx - x) - hw;
                    if (dx >= R) continue;
                    double ry = dx <= 0 ? R : Math.sqrt(Math.max(0, R * R - dx * dx));
                    tops[0] = cI - gs / 2 + ry; bots[0] = cI + gs / 2 - ry; sg[0] = sigI;
                    addRow(Wk, i, tops[0], bots[0], sigI);
                }
                double[] r = evalOptions(Wk, N);
                cTap += Math.min(r[0], IMG_CAP); cWait += Math.min(r[1], IMG_CAP);
            }
            cTap /= NIMG; cWait /= NIMG;
        }
        lastInfo = String.format(java.util.Locale.US, "y=%.0f v=%.0f N=%d tap=%.3f wait=%.3f", y, v, N, cTap, cWait);
        int act = cTap < cWait ? TAP : NONE;
        nextTapAt = (!img && act == NONE && kSched > 0) ? tNow + kSched * DT : Double.NaN;
        if (VIZ) computeViz(tNow, act == TAP, N, sp, hw, R, bx);
        return act;
    }

    void fillRow(double[] C, int i, double lo, double hi, double sig, double[] tops, double[] bots, double[] sg, int k) {
        int row = i * NY;
        for (int bkt = 0; bkt < 3; bkt++) {
            double ex = VJ * VREP[bkt] * h, sigB = Math.sqrt(sig * sig + ex * ex);
            double[] sgB = new double[k]; for (int q = 0; q < k; q++) sgB[q] = Math.sqrt(sg[q] * sg[q] + ex * ex);
            int off = bkt * PL + row;
            for (int j = 0; j < NY; j++) {
                double yy = j * YSTEP, cost = riskCost(yy - lo, sigB) + riskCost(hi - yy, sigB);
                for (int q = 0; q < k; q++) cost += riskCost(yy - tops[q], sgB[q]) + riskCost(bots[q] - yy, sgB[q]);
                C[off + j] = cost;
            }
        }
    }
    void addRow(double[] C, int i, double top, double bot, double sig) {
        int row = i * NY;
        for (int bkt = 0; bkt < 3; bkt++) {
            double ex = VJ * VREP[bkt] * h, sB = Math.sqrt(sig * sig + ex * ex);
            int off = bkt * PL + row;
            for (int j = 0; j < NY; j++) { double yy = j * YSTEP; C[off + j] += riskCost(yy - top, sB) + riskCost(bot - yy, sB); }
        }
    }

    // ---------------------------------------------------------------- debug / visual overlay data (sim px, absolute time)
    static boolean VIZ = Boolean.getBoolean("viz");
    double vizT0, vizSp, vizBx, vizR; double[] vizPathT, vizPathY; double[][] vizCorr; boolean vizTap; int vizN;
    final List<double[]> vizFlaps = new ArrayList<>();   // planned flap moments (t, y)

    void computeViz(double tNow, boolean tapNow, int N, double sp, double hw, double R, double bx) {
        double g = g(), V = V();
        vizT0 = tNow; vizSp = sp; vizBx = bx; vizR = R; vizTap = tapNow; vizN = N; vizFlaps.clear();
        // planned path: re-run the DP policy greedily from the exact state at t1
        double[] pt = new double[N + 1], py = new double[N + 1];
        double y = ySt, v = vSt; int i = 0; boolean flapNow = tapNow;
        for (int m = 0; m <= N; m++) { pt[m] = t1St + m * DT; py[m] = Double.NaN; }
        py[0] = y;
        while (i < N) {
            if (flapNow) { v = -V; vizFlaps.add(new double[]{t1St + i * DT, y}); flapNow = false; }
            int bestK = -1; double best = Double.MAX_VALUE, acc = 0;
            for (int k = 1; i + k <= N; k++) {
                double s = k * DT, yk = y + v * s + 0.5 * g * s * s;
                acc += cAt(i + k, yk, v + g * s);
                double val = acc + FLAP_COST + vfAt(i + k, yk);
                if (val < best) { best = val; bestK = k; }
            }
            double mid = TERM_MID * h, sN = (N - i) * DT;
            if (acc + term(y + v * sN + 0.5 * g * sN * sN, v + g * sN, mid) <= best) bestK = -1;
            int end = bestK < 0 ? N : i + bestK;
            for (int m = i + 1; m <= end; m++) { double s = (m - i) * DT; py[m] = y + v * s + 0.5 * g * s * s; }
            if (bestK < 0) break;
            y = py[end]; i = end; flapNow = true;
        }
        vizPathT = pt; vizPathY = py;
        // predicted corridor at the bird's x for each future step (mean limits and 1-sigma spread)
        vizCorr = new double[N + 1][];
        for (int m = 0; m <= N; m++) {
            double ti = t1St + m * DT, lo = -1, hi = 1e9, sp2 = 0;
            for (Track tr : tracks) {
                if (tr.s.isEmpty()) continue;
                double x = tr.xc - sp * (ti - tr.t), dx = Math.abs(bx - x) - hw;
                if (dx >= R) continue;
                double c = gapCentre(tr, ti);
                lo = Math.max(lo, c - tr.size / 2); hi = Math.min(hi, c + tr.size / 2); sp2 = Math.max(sp2, mixSpread(tr, ti));
            }
            vizCorr[m] = lo < 0 ? null : new double[]{ti, lo, hi, sp2};
        }
    }

    /** Debug overlay snapshot in capture pixels (pure Java; drawn by DebugOverlay on the phone, by tests on the PC). */
    static final class Viz {
        float birdX, birdY, birdR; boolean bird;
        float[] gaps = new float[0];      // per cactus: x0, x1, top, bottom, hasTop, hasBottom
        float[] corridor = new float[0];  // per step: x, predicted top, predicted bottom, 1-sigma spread
        float[] path = new float[0];      // planned flight: x, y pairs
        float[] flaps = new float[0];     // planned flaps: x, y pairs
        String text = "";
    }

    static Viz snapshot(Vision.Result r, Pilot p, double tNow) {
        Viz v = new Viz();
        if (r != null && r.birdFound) { v.bird = true; v.birdX = r.bx; v.birdY = r.by; v.birdR = r.br; }
        if (r != null) {
            v.gaps = new float[r.obstacles.size() * 6]; int i = 0;
            for (Vision.Obstacle o : r.obstacles) { v.gaps[i++] = o.x0; v.gaps[i++] = o.x1; v.gaps[i++] = o.gapTop; v.gaps[i++] = o.gapBottom; v.gaps[i++] = o.hasTop ? 1 : 0; v.gaps[i++] = o.hasBottom ? 1 : 0; }
        }
        if (p == null || !p.running) return v;
        if (p.vizCorr != null) {
            java.util.ArrayList<Float> c = new java.util.ArrayList<>();
            for (double[] a : p.vizCorr) if (a != null) { c.add((float) (p.vizBx + p.vizSp * (a[0] - tNow))); c.add((float) a[1]); c.add((float) a[2]); c.add((float) a[3]); }
            v.corridor = new float[c.size()]; for (int k = 0; k < v.corridor.length; k++) v.corridor[k] = c.get(k);
        }
        if (p.vizPathT != null) {
            java.util.ArrayList<Float> c = new java.util.ArrayList<>();
            for (int m = 0; m < p.vizPathT.length && !Double.isNaN(p.vizPathY[m]); m++) { c.add((float) (p.vizBx + p.vizSp * (p.vizPathT[m] - tNow))); c.add((float) p.vizPathY[m]); }
            v.path = new float[c.size()]; for (int k = 0; k < v.path.length; k++) v.path[k] = c.get(k);
            v.flaps = new float[p.vizFlaps.size() * 2]; int k = 0;
            for (double[] f : p.vizFlaps) { v.flaps[k++] = (float) (p.vizBx + p.vizSp * (f[0] - tNow)); v.flaps[k++] = (float) f[1]; }
        }
        v.text = String.format(java.util.Locale.US, "%s  g=%.2f rise=%.3f delay=%.0fms", p.vizTap ? "TAP" : "wait", p.P.gFrac, p.P.apexFrac, p.P.latency * 1000);
        return v;
    }

    double[] curC;
    /** backward DP on cost table C, then {cost of tapping now, best cost of not tapping now} from the current state */
    double[] evalOptions(double[] C, int N) {
        dpFill(C, N);
        return options(N);
    }
    void dpFill(double[] C, int N) {
        curC = C;
        double g = g(), V = V(), mid = TERM_MID * h, R = RSt;
        int kmin = Math.max(1, (int) Math.round(MIN_FLAP_GAP / DT));
        for (int i = N; i >= 0; i--) {
            int row = i * NY;
            for (int j = 0; j < NY; j++) {
                double y0 = j * YSTEP, acc = 0, best = Double.MAX_VALUE; boolean cut = false;
                for (int m = 1; i + m <= N; m++) {
                    double yy = y0 + arc[m];
                    int jj = (int) Math.round(yy / YSTEP); if (jj < 0) jj = 0; if (jj >= NY) jj = NY - 1;
                    double c = C[bk[m] * PL + (i + m) * NY + jj];
                    if (yy < -R || yy > h + R) c += 50;
                    acc += c;
                    if (acc >= best) { cut = true; break; }
                    if (m >= kmin) { double vv = acc + FLAP_COST + Vf[(i + m) * NY + jj]; if (vv < best) best = vv; }
                }
                if (!cut) { double yE = y0 + arc[N - i], vE = -V + g * (N - i) * DT; best = Math.min(best, acc + term(yE, vE, mid)); }
                Vf[row + j] = (float) best;
            }
        }
    }
    double[] options(int N) {
        double g = g(), V = V(), mid = TERM_MID * h, R = RSt;
        int kWait = Math.max(1, (int) Math.ceil(frameDt / DT - 0.15));
        int kStall = Math.max(kWait, (int) Math.ceil(stallDt / DT - 0.15)); double q = Math.min(0.5, STALL_W * stallFrac), bestStall = Double.MAX_VALUE; double bestSched = Double.MAX_VALUE; kSched = -1;
        double y = ySt, v = vSt;
        double bestWait = Double.MAX_VALUE, tap = Double.MAX_VALUE, acc = 0;
        for (int k = 0; k <= N; k++) {
            double s = k * DT, yk = y + v * s + 0.5 * g * s * s;
            if (k > 0) acc += cAt(k, yk, v + g * s);
            if (k > 0 && acc >= bestWait && acc >= bestStall) break;
            boolean flapAllowed = lastFlapSt < 0 || t1St + s - lastFlapSt >= MIN_FLAP_GAP - 1e-6;
            if (!flapAllowed) continue;
            double val = acc + FLAP_COST + vfAt(k, yk);
            if (k == 0) { if (LATJ > 0) val = Math.max(val, Math.max(flapShifted(y, v, -LATJ, N, R), flapShifted(y, v, LATJ, N, R))); tap = val; }
            else if (k >= kWait && val < bestWait) bestWait = val;   // a flap before the next frame can't happen
            if (k >= kStall && val < bestStall) bestStall = val;     // ... or before a late frame
            if (k >= kWait && val <= bestWait && val < bestSched) { bestSched = val; kSched = k; }
        }
        { double tot = 0; for (int k = 1; k <= N; k++) { double sk = k * DT; tot += cAt(k, y + v * sk + 0.5 * g * sk * sk, v + g * sk); if (tot >= bestWait && tot >= bestStall) break; }
          double s = N * DT; tot += term(y + v * s + 0.5 * g * s * s, v + g * s, mid); if (tot < bestWait) { bestWait = tot; kSched = -1; } if (tot < bestStall) bestStall = tot; }
        if (q > 0 && bestStall < Double.MAX_VALUE) bestWait = (1 - q) * bestWait + q * bestStall;
        return new double[]{tap, bestWait};
    }
    double term(double yE, double vE, double mid) {
        if (useImg && termTab != null) return termLookup(yE, vE);
        return TERM_W * sq((yE - mid) / (0.25 * h)) + TERM_W * 0.5 * sq(vE / (0.6 * h));
    }

    // ---- value of the state at the moment the bird leaves the last visible cactus, averaged over the unseen next
    //      cactus height (its arrival time is known: constant spacing). Aggregated as -log(mean survival).
    static int IMG_K = (int) d("p.imgk", 7); static double IMG_YS = 4, IMG_TAIL = 0.3;
    static boolean IMG_ON = Boolean.getBoolean("p.img");
    boolean useImg; float[] termTab; int tNY, tNV; double tV0, tVS; double tabG, tabV, tabSp, tabGap, tabT = -1;

    double termLookup(double y, double v) {
        double fy = y / IMG_YS, fv = (v - tV0) / tVS;
        if (fy < 0) fy = 0; if (fy > tNY - 1.001) fy = tNY - 1.001; if (fv < 0) fv = 0; if (fv > tNV - 1.001) fv = tNV - 1.001;
        int iy = (int) fy, iv = (int) fv; double uy = fy - iy, uv = fv - iv;
        int b = iy * tNV + iv;
        double a0 = termTab[b] + (termTab[b + 1] - termTab[b]) * uv, a1 = termTab[b + tNV] + (termTab[b + tNV + 1] - termTab[b + tNV]) * uv;
        return a0 + (a1 - a0) * uy;
    }

    void maybeBuildImg(double t) {
        if (!IMG_ON || speed <= 0 || gapSizeL <= 0) return;
        double g = g(), V = V(), sp = speed, gs = gapSizeL;
        boolean stale = termTab == null || Math.abs(g - tabG) > 0.03 * g || Math.abs(V - tabV) > 0.03 * V || Math.abs(sp - tabSp) > 0.03 * sp
                || Math.abs(gs - tabGap) > 0.02 * h;
        if (!stale || (tabT > 0 && t - tabT < 2.0)) return;
        tabT = t; tabG = g; tabV = V; tabSp = sp; tabGap = gs;
        buildImg();
    }

    void buildImg() {
        Pilot a = new Pilot(P, w, h);
        a.speed = speed; a.hwEst = hwEst; a.spacing = spacing; a.gapSizeL = gapSizeL; a.ballR = ballR;
        double g = g(), V = V(), sp = speed, hw = hwEst > 0 ? hwEst : 0.1275 * w;
        double R = BALL_R > 0 ? BALL_R * w : (ballR > 0 ? ballR * 1.08 : 0.07 * w);
        double spc = spacing > 0 ? spacing : 0.816 * w, bx = Vision.BIRD_X * w, floorY = 0.94 * h;
        double tFree = (spc - 2 * hw - 2 * R) / sp, tOver = (2 * hw + 2 * R) / sp;
        int N = (int) Math.ceil((tFree + tOver + IMG_TAIL) / DT);
        a.NY = (int) Math.ceil(h / YSTEP) + 1; a.NS = N + 1; a.PL = a.NS * a.NY;
        a.Cst = new double[3 * a.PL]; a.Vf = new float[a.PL]; a.arc = new double[N + 2]; a.bk = new int[N + 2];
        for (int m = 0; m <= N; m++) { double s = m * DT; a.arc[m] = -V * s + 0.5 * g * s * s; a.bk[m] = a.bucket(-V + g * m * DT); }
        a.RSt = R; a.lastFlapSt = -1; a.t1St = 0; a.useImg = false;
        tNY = (int) Math.ceil(h / IMG_YS) + 1; tV0 = -V; double vMax = 1.3 * h; tNV = 18; tVS = (vMax - tV0) / (tNV - 1);
        double[] acc = new double[tNY * tNV];
        double[] tops = new double[1], bots = new double[1], sg = new double[1];
        double sig0 = SIG0 * h, sig1 = SIG1 * h;
        for (int q = 0; q < IMG_K; q++) {
            double c = (gcLo + (q + 0.5) / IMG_K * (gcHi - gcLo)) * h;
            for (int i = 0; i <= N; i++) {
                double ti = i * DT, sig = sig0 + sig1 * (ti + 0.4);
                double x = (bx - R - hw) + spc - sp * ti, dx = Math.abs(bx - x) - hw; int k = 0;
                if (dx < R) { double ry = dx <= 0 ? R : Math.sqrt(Math.max(0, R * R - dx * dx)); tops[0] = c - gs2() / 2 + ry; bots[0] = c + gs2() / 2 - ry; sg[0] = sig; k = 1; }
                a.fillRow(a.Cst, i, R, floorY - R, sig, tops, bots, sg, k);
            }
            a.dpFill(a.Cst, N);
            for (int iy = 0; iy < tNY; iy++) for (int iv = 0; iv < tNV; iv++) {
                a.ySt = iy * IMG_YS; a.vSt = tV0 + iv * tVS;
                double[] o = a.options(N);
                double cst = Math.min(o[0], o[1]);
                acc[iy * tNV + iv] += Math.exp(-Math.min(cst, 30));
            }
        }
        float[] tab = new float[tNY * tNV];
        for (int i = 0; i < tab.length; i++) tab[i] = (float) -Math.log(Math.max(1e-13, acc[i] / IMG_K));
        termTab = tab;
    }
    double gs2() { return gapSizeL; }

    /** cost of flapping at t1+dt0 (dt0 small, +-) then following the best plan on the grid */
    double flapShifted(double y, double v, double dt0, int N, double R) {
        double g = g(), V = V();
        double yf, cost = 0;
        if (dt0 >= 0) { yf = y + v * dt0 + 0.5 * g * dt0 * dt0; }
        else { double u = -dt0; yf = y - (-V) * u - 0.5 * g * u * u; } // flap happened earlier: back-propagate the post-flap arc so that at t1 the bird is on the arc
        // after flap at time dt0, position at grid step m (time m*DT): arc of length m*DT - dt0
        double acc = 0, best = Double.MAX_VALUE;
        int kmin = Math.max(1, (int) Math.round(MIN_FLAP_GAP / DT));
        for (int m = 1; m <= N; m++) {
            double s = m * DT - dt0, yy = yf - V * s + 0.5 * g * s * s;
            acc += cAt(m, yy, -V + g * s);
            if (acc >= best) break;
            if (m >= kmin) { double vv = acc + FLAP_COST + vfAt(m, yy); if (vv < best) best = vv; }
        }
        double s = N * DT - dt0, yE = yf - V * s + 0.5 * g * s * s, vE = -V + g * s;
        double mid = TERM_MID * h;
        double noMore = acc + term(yE, vE, mid);
        return Math.min(best, noMore) + FLAP_COST;
    }

    double cAt(int i, double y, double vel) {
        int j = (int) Math.round(y / YSTEP); double extra = 0;
        if (j < 0) { extra = 50; j = 0; } if (j >= NY) { extra = 50; j = NY - 1; }
        return curC[bucket(vel) * PL + i * NY + j] + extra;
    }
    int bucket(double vel) { double a = Math.abs(vel) / h; return a < 0.25 ? 0 : (a < 0.55 ? 1 : 2); }
    static final double[] VREP = {0.12, 0.4, 0.75};
    static double VJ = d("p.vj", 0.025);
    int PL; int[] bk;
    double vfAt(int i, double y) { int j = (int) Math.round(y / YSTEP); if (j < 0) j = 0; if (j >= NY) j = NY - 1; return Vf[i * NY + j]; }

    static double sq(double x) { return x * x; }

    /** -log P(clearance > 0) for clearance c with Gaussian error sig, approximated cheaply. */
    static final double RZ0 = -12, RZ1 = 4, RZS = 0.005; static final double[] RTAB = new double[(int) ((RZ1 - RZ0) / RZS) + 2];
    static { for (int i = 0; i < RTAB.length; i++) RTAB[i] = riskExact(RZ0 + i * RZS); }
    static double riskCost(double c, double sig) {
        double z = c / sig;
        if (z >= RZ1) return 0;
        if (z <= RZ0) return riskExact(z);
        double f = (z - RZ0) / RZS; int i = (int) f; double u = f - i;
        return RTAB[i] + (RTAB[i + 1] - RTAB[i]) * u;
    }
    static double riskExact(double z) {
        if (z > 4) return 0;
        if (z > 0) { // log of Gaussian tail ~ exp(-z^2/2)/(z sqrt(2pi)) for large z; smooth fit for small z
            double q = 0.5 * Math.exp(-0.5 * z * z - 0.716 * z * 0.0) * (1.0 / (1 + 0.33 * z));
            return q < 1e-12 ? 0 : -Math.log1p(-Math.min(q, 0.5));
        }
        return 0.693 + 0.5 * z * z + 0.8 * (-z); // z <= 0: -log(Phi(z)) grows ~z^2/2
    }
}
