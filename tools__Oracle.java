package com.flaptester.bot;
import java.util.*;

/**
 * Perfect player: tries EVERY tap sequence (exhaustive reachability, taps allowed every 1/60 s) on the same kind of
 * random cactus course as Sim, knowing the whole course in advance. Prints how many cactus it can pass.
 * If even this dies early, the course model itself is impossible; if it never dies, the bot is the limit.
 * args: courses maxCactus   (-Dgc0 -Dgcw -Dhw -Dgap -Dgapmin -Dsramp -Dcoll -Dvspeed)
 */
public class Oracle {
  static final int W = 360, H = 772, PB = 727; static int MINK = Integer.getInteger("mink", 1);
  static double prop(String k, double d) { String v = System.getProperty(k); return v == null ? d : Double.parseDouble(v); }
  public static void main(String[] a) {
    int courses = Integer.parseInt(a[0]), maxC = Integer.parseInt(a[1]);
    double GC0 = prop("gc0", 0.49), GCW = prop("gcw", 0.40), HW = prop("hw", 0.13) * W, GAP0 = prop("gap", 0.29), GAPMIN = prop("gapmin", 0.20);
    double SP0 = prop("speed", 0.47) * W, SRAMP = prop("sramp", 0.32), R = prop("coll", 0.90) * 0.083 * W;
    double G = prop("g", 1.09) * H, VJ = Math.sqrt(2 * G * prop("apex", 0.084) * H), DT = 1.0 / 60, SPACING = 0.82 * W, BX = 0.25 * W;
    int K = 200;
    double[] d = new double[K + 1]; // displacement k steps after a tap (exact parabola)
    for (int k = 0; k <= K; k++) { double t = k * DT; d[k] = -VJ * t + 0.5 * G * t * t; }
    Random rnd = new Random(Long.getLong("seed", 7));
    List<Integer> res = new ArrayList<>();
    for (int c = 0; c < courses; c++) {
      // course: pipe centre x positions in "distance travelled" units, gap centre, gap size
      int n = maxC + 5;
      double[] px = new double[n], gcy = new double[n], gs = new double[n];
      for (int i = 0; i < n; i++) {
        px[i] = 1.7 * W + i * SPACING;
        double size = GAP0 * H * (1 - (1 - GAPMIN / GAP0) * Math.min(1.0, i / 30.0));
        double base = (GC0 - GCW / 2 + rnd.nextDouble() * GCW) * H;
        base = Math.max(size / 2 + 0.05 * H, Math.min(PB - size / 2 - 0.05 * H, base));
        gcy[i] = base; gs[i] = size;
      }
      boolean[] cur = new boolean[PB * (K + 1)], nxt = new boolean[PB * (K + 1)];
      int k0 = (int) Math.round(VJ / (G * DT));
      int y0 = (int) Math.round(0.5 * H - d[k0]);
      cur[y0 * (K + 1) + k0] = true;
      double dist = 0; int passed = 0; int first = 0;
      while (passed < maxC) {
        double sp = SP0 * (1 + SRAMP * Math.min(1.0, passed / 30.0));
        dist += sp * DT;
        while (first < n && px[first] - dist + HW < BX - R) { first++; passed++; }
        Arrays.fill(nxt, false);
        boolean any = false;
        for (int yt = 0; yt < PB; yt++) {
          int base = yt * (K + 1);
          for (int k = 0; k <= K; k++) {
            if (!cur[base + k]) continue;
            // no tap
            if (k < K) { double y = yt + d[k + 1]; if (ok(y, dist, px, gcy, gs, first, HW, R, BX)) { nxt[base + k + 1] = true; any = true; } }
            // tap now (effect immediately; latency only shifts time and the perfect player knows the future)
            if (k >= MINK) {
              int ny = (int) Math.round(yt + d[k]);
              if (ny >= 0 && ny < PB && ok(ny + d[1], dist, px, gcy, gs, first, HW, R, BX)) { nxt[ny * (K + 1) + 1] = true; any = true; }
            }
          }
        }
        boolean[] tmp = cur; cur = nxt; nxt = tmp;
        if (!any) break;
      }
      res.add(passed);
      System.out.println("course " + c + ": perfect player passed " + passed + (passed >= maxC ? " (cap reached)" : ""));
    }
    double s = 0; for (int r : res) s += r;
    System.out.printf("AVERAGE %.1f cactus (cap %d)%n", s / res.size(), maxC);
  }
  static boolean ok(double y, double dist, double[] px, double[] gcy, double[] gs, int first, double HW, double R, double BX) {
    if (y < R || y > PB - R) return false;
    for (int i = first; i < Math.min(px.length, first + 3); i++) {
      double x = px[i] - dist;
      if (BX + R > x - HW && BX - R < x + HW) {
        double dx = Math.max(0, Math.max(x - HW - BX, BX - (x + HW)));
        double ry = Math.sqrt(Math.max(0, R * R - dx * dx));
        if (y - ry < gcy[i] - gs[i] / 2 || y + ry > gcy[i] + gs[i] / 2) return false;
      }
    }
    return true;
  }
}
