package com.flaptester.bot;
import java.util.*;

/** Rough flappy-style simulator feeding Brain the same kind of data Vision produces. */
public class Sim {
  static final int W = 360, H = 772, PB = 727;
  static double SRAMP = Double.parseDouble(System.getProperty("sramp","0")), HW = Double.parseDouble(System.getProperty("hw","0.12")); static boolean SQUARE = Boolean.getBoolean("squaresim");
  static double RAMP = 0.0, LATJ = 0.0, EMO = 0.0; static double NY = 0.8, NG = 1.5, COLL = 0.85, SPD = 0.5, MOVE = 0.0, VARY = 0.0, AMPK = 1.0, FRQK = 1.0, FLK = 0.0; double lostUntil = -1;
  double G, APEX, LAT;          // physics of the "real" game (unknown to the bot)
  double SPEED = SPD * W, SPACING = 0.82 * W, GAP = 0.285 * H;
  Random rnd;
  double y, vy, t, nextFlapEff = -1;
  List<double[]> pipes = new ArrayList<>(); // xc, gapCenter
  List<Double> pendingTaps = new ArrayList<>();
  int passes, emos; boolean dead; List<double[]> emojis = new ArrayList<>(); String why = "?"; int idx = 0;

  Sim(double g, double apex, double lat, long seed) { G = g * H; APEX = apex * H; LAT = lat; rnd = new Random(seed); }

  void reset() {
    y = 0.5 * H; vy = 0; pipes.clear(); pendingTaps.clear(); passes = 0; emos = 0; emojis.clear(); dead = false;
    double x = 1.7 * W;
    for (int i = 0; i < 4; i++) { double[] np = newPipe(x + i * SPACING); if (i > 0) spawnEmoji(pipes.get(pipes.size() - 1), np); pipes.add(np); }
  }
  static double GCW = Double.parseDouble(System.getProperty("gcw","0.39")), GC0 = Double.parseDouble(System.getProperty("gc0","0.525")); double gc() { return (GC0 - GCW / 2 + rnd.nextDouble() * GCW) * H; }
  double[] newPipe(double x) {
    double size = GAP * (1 + VARY * (rnd.nextDouble() * 2 - 1)) * (RAMP > 0 ? 1.02 - 0.32 * Math.min(1.0, passes / 30.0) : 1.0);
    double amp = rnd.nextDouble() < MOVE ? (0.03 + rnd.nextDouble() * 0.07) * H * AMPK : 0;
    double base = gc(); double lo = size / 2 + amp + 0.05 * H, hi = PB - size / 2 - amp - 0.05 * H;
    base = Math.max(lo, Math.min(hi, base));
    return new double[]{x, base, size, amp, (0.4 + rnd.nextDouble() * 0.5) * FRQK, rnd.nextDouble() * 6.28};
  }
  boolean movingP(double[] p) { return p[3] > 0; }
  void spawnEmoji(double[] a, double[] b) {
    if (EMO <= 0 || rnd.nextDouble() > EMO) return;
    double ya = a[1], yb = b[1];
    double lo = Math.min(ya, yb) - 0.03 * H, hi = Math.max(ya, yb) + 0.03 * H;
    double ey = lo + rnd.nextDouble() * (hi - lo);
    ey = Math.max(0.2 * H, Math.min(0.8 * H, ey));
    emojis.add(new double[]{(a[0] + b[0]) / 2, ey, 0});
  }
  double cen(double[] p) { return p[1] + p[3] * Math.sin(6.2832 * p[4] * t + p[5]); }

  void step(double dt) {
    // exact flight: free-fall arcs between taps, each tap applied at its exact moment inside this frame
    double t0 = t; t += dt;
    double now = t0;
    while (true) {
      double nextTap = 1e18; int ni = -1;
      for (int i = 0; i < pendingTaps.size(); i++) if (pendingTaps.get(i) <= t && pendingTaps.get(i) < nextTap) { nextTap = pendingTaps.get(i); ni = i; }
      double until = ni >= 0 ? Math.max(now, nextTap) : t;
      double u = until - now;
      y += vy * u + 0.5 * G * u * u; vy += G * u; now = until;
      if (ni < 0) break;
      vy = -Math.sqrt(2 * G * APEX); pendingTaps.remove(ni);
    }
    double spNow = SPEED * (1 + SRAMP * Math.min(1.0, passes / 30.0));
    for (double[] p : pipes) p[0] -= spNow * dt;
    if (pipes.get(0)[0] < -0.2 * W) { double last = pipes.get(pipes.size() - 1)[0]; pipes.remove(0); double[] np = newPipe(last + SPACING); spawnEmoji(pipes.get(pipes.size() - 1), np); pipes.add(np); }
    for (double[] e : emojis) e[0] -= spNow * dt;
    for (int i = emojis.size() - 1; i >= 0; i--) if (emojis.get(i)[0] < -0.2 * W) emojis.remove(i);
    double bx = 0.25 * W, rad = COLL * 0.083 * W;
    if (y + rad > PB) { dead = true; why = "FLOOR"; } if (y - rad < 0) { dead = true; why = "CEIL"; }
    for (double[] e : emojis) { if (e[2] == 0 && Math.hypot(e[0] - bx, y - e[1]) < rad + 0.055 * W) { e[2] = 1; emos++; } }
    int sc = 0;
    for (double[] p : pipes) {
      double hw = HW * W;
      if (bx + rad > p[0] - hw && bx - rad < p[0] + hw) {
        double dxc = Math.max(0, Math.max(p[0] - hw - bx, bx - (p[0] + hw)));
        double ry = SQUARE ? rad : Math.sqrt(Math.max(0, rad * rad - dxc * dxc)); // the real ball is round
        if (y - ry < cen(p) - p[2] / 2) { dead = true; why = "TOP" + (movingP(p) ? "-mov" : "") + (p[2] < 0.25 * H ? "-small" : ""); } else if (y + ry > cen(p) + p[2] / 2) { dead = true; why = "BOT" + (movingP(p) ? "-mov" : "") + (p[2] < 0.25 * H ? "-small" : ""); }
      }
    }
  }
  int countPassed = 0; Set<double[]> counted = new HashSet<>();
  void score() { for (double[] p : pipes) if (!counted.contains(p) && p[0] + HW * W < 0.25 * W - 0.07 * W) { counted.add(p); passes++; } }

  Vision.Result view() {
    Vision.Result r = new Vision.Result();
    r.playBottom = PB; r.brightness = 220;
    r.birdFound = !(t < lostUntil); if (r.birdFound && rnd.nextDouble() < FLK) { lostUntil = t + 0.15 + rnd.nextDouble() * 0.2; r.birdFound = false; }
    r.bx = (float) (0.25 * W); r.by = (float) (y + rnd.nextGaussian() * NY); r.br = (float) (0.078 * W);
    for (double[] p : pipes) {
      double left = p[0] - HW * W, right = p[0] + HW * W;
      double SEE = Double.parseDouble(System.getProperty("see","1")) * W; if (right < 0 || left > SEE - 6) continue;
      double vr = Math.min(right, SEE - 1), vl = Math.max(left, 0);
      double over = 0;
      Vision.Obstacle o = new Vision.Obstacle();
      o.x0 = (float) (vl - over); o.x1 = (float) (vr + over);
      o.gapTop = (float) (cen(p) - p[2] / 2 + rnd.nextGaussian() * NG); o.gapBottom = (float) (cen(p) + p[2] / 2 + rnd.nextGaussian() * NG);
      o.hasTop = o.hasBottom = true;
      r.obstacles.add(o);
    }
    for (double[] e : emojis) { if (e[2] == 0 && e[0] > 0 && e[0] < W) { Vision.Pickup pk = new Vision.Pickup(); pk.x = (float) e[0]; pk.y = (float) (e[1] + rnd.nextGaussian() * NY); pk.r = (float) (0.063 * W); r.pickups.add(pk); } }
    return r;
  }

  static final Map<String,Integer> CAUSES = new TreeMap<>(); static final List<Integer> EMOS = new ArrayList<>(); static Brain B; static int TR = 0; static double JIT = 0.0; static double[][] PHYS = null;
  static double[] play(double g, double apex, double lat, long seed, int games, double fps, boolean quiet) {
    Sim s = new Sim(g, apex, lat, seed);
    Params P = new Params();
    final List<Integer> scores = new ArrayList<>();
    final Sim fs = s;
    Brain b = new Brain(P, W, H, new Brain.Listener() { public void onRunEnded(int a, int sc, String c, Params p) { if (System.getProperty("trace") != null && TR++ < 3) System.out.println("RUN " + a + " score " + sc + " " + c + "," + B.lastInfo + "," + B.lastTrace); } });
    B = b;
    double dt = 1.0 / fps, wall = 0; int g0 = 0; boolean playing = false; double deadAt = 0;
    s.reset(); playing = true; double tt = 0;
    int lastBrainScore = 0; double sumLast = 0; int n = 0; List<Integer> res = new ArrayList<>();
    while (g0 < games && wall < Double.parseDouble(System.getProperty("wallmax","3000"))) {
      double dtj = dt * (1 + JIT * (s.rnd.nextDouble() * 2 - 1));
      wall += dtj;
      Vision.Result r;
      if (playing) { s.t = wall - dtj; s.step(dtj); s.score(); r = s.view(); if (s.dead) { CAUSES.merge(s.why, 1, Integer::sum); playing = false; deadAt = wall; res.add(s.passes); EMOS.add(s.emos); g0++; s.counted.clear(); } }
      else { r = new Vision.Result(); r.playBottom = PB; r.brightness = 200; }
      // frame delay of ~1 frame is ignored; tap latency modelled in step()
      int act = b.onFrame(r, wall, false);
      if (act == Brain.TAP && playing) s.pendingTaps.add(wall + s.LAT + LATJ * (s.rnd.nextDouble() * 2 - 1));
      if (act == Brain.RESTART && !playing && wall - deadAt > 1.0) { s.reset(); s.counted.clear(); playing = true; }
      if (act == Brain.RESTART && playing && s.y > 0) { s.pendingTaps.add(wall + s.LAT); }
    }
    double[] out = new double[res.size()]; for (int i = 0; i < out.length; i++) out[i] = res.get(i);
    return out;
  }

  public static void main(String[] a) {
    double fps = a.length > 0 ? Double.parseDouble(a[0]) : 45; JIT = a.length > 1 ? Double.parseDouble(a[1]) : 0;
    if (a.length > 5) { NY = Double.parseDouble(a[2]); NG = Double.parseDouble(a[3]); COLL = Double.parseDouble(a[4]); SPD = Double.parseDouble(a[5]); }
    FLK = Double.parseDouble(System.getProperty("flk","0")); AMPK = Double.parseDouble(System.getProperty("ampk","1")); FRQK = Double.parseDouble(System.getProperty("frqk","1")); RAMP = Double.parseDouble(System.getProperty("ramp","0")); EMO = Double.parseDouble(System.getProperty("emo","0")); LATJ = Double.parseDouble(System.getProperty("latj","0"));
    if (a.length > 7) { MOVE = Double.parseDouble(a[6]); VARY = Double.parseDouble(a[7]); }
    if (a.length > 8) { double[][] one = {{Double.parseDouble(a[8]), Double.parseDouble(a[9]), Double.parseDouble(a[10])}}; PHYS = one; }
    double[][] phys = PHYS != null ? PHYS : new double[][]{{2.4,0.11,0.09},{3.0,0.13,0.07},{1.8,0.10,0.12},{3.5,0.09,0.08},{2.0,0.14,0.10},{4.5,0.12,0.06}};
    System.out.println("fps " + fps + " jitter " + JIT);
    for (double[] p : phys) {
      double[] r = play(p[0], p[1], p[2], Long.getLong("seed",1), Integer.getInteger("games",40), fps, true);
      int n = r.length; double first = 0, last = 0; int mx = 0;
      for (int i = 0; i < n; i++) { if (i < 20) first += r[i]; if (i >= n - 20) last += r[i]; mx = (int) Math.max(mx, r[i]); }
      System.out.println("   causes " + CAUSES); CAUSES.clear();
      if (Brain.planCalls > 0) System.out.printf("   planner: %.2f ms per call, %d calls, plan3 ok %d fail %d%n", Brain.planNs / 1e6 / Brain.planCalls, Brain.planCalls, Brain.p3ok, Brain.p3fail);
      double es = 0; for (int e : EMOS) es += e; double ps = 0; for (double q : r) ps += q;
      int over2k = 0; for (int i = 0; i < n && i < EMOS.size(); i++) if ((r[i] + EMOS.get(i)) * 10 >= 2000) over2k++;
      System.out.println("   runs>=2000pts " + over2k + " of " + n);
      System.out.printf("phys g=%.1f apex=%.2f lat=%.2f : runs=%d avg first20=%.1f last20=%.1f max=%d | cactus/run=%.1f emoji/run=%.1f total10=%.1f%n", p[0], p[1], p[2], n, first / Math.min(20, n), last / Math.min(20, n), mx, ps / Math.max(1, n), es / Math.max(1, n), (ps + es) / Math.max(1, n)); EMOS.clear();
    }
  }
}
