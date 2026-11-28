package com.flaptester.bot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pure pixel analysis of one captured frame. Knows nothing about the game's code:
 * it only looks for green/gold vertical columns (cactus), an orange ball (bird)
 * and yellow round faces (emoji pickups).
 */
final class Vision {

    static final class Obstacle {
        float x0, x1;            // horizontal extent incl. cap overhang
        float gapTop, gapBottom; // free corridor
        boolean golden;
        boolean hasTop, hasBottom;
        float gapSize() { return gapBottom - gapTop; }
        float gapCenter() { return (gapTop + gapBottom) * 0.5f; }
    }

    static final class Pickup { float x, y, r; }

    static final class Result {
        boolean birdFound;
        float bx, by, br;
        float playBottom;
        float btnX = -1, btnY = -1; // centre of the big black 'Play again' button, -1 if not seen
        float brightness;        // 0..255 mean luminance of non-obstacle pixels (day/night)
        final List<Obstacle> obstacles = new ArrayList<>();
        final List<Pickup> pickups = new ArrayList<>();
    }

    // ---- tunables (fractions of capture width unless noted) ----
    static final float CAP_H_PER_BODY_W = 0.476f; // cap height / pipe body width
    static final float CAP_OVERHANG = 0.12f;      // cap overhang per side / pipe body width

    static boolean DEBUG = false;
    private int w, h;
    private byte[] cls;       // 1 = obstacle colour (green/gold), 2 = fire, 3 = yellow
    private byte[] goldFlag;
    private int[] topRun, botRun;
    private boolean[] obsCol;
    private int[] stack;
    private boolean[] seen;

    private void ensure(int w, int h) {
        if (this.w == w && this.h == h && cls != null) return;
        this.w = w; this.h = h;
        cls = new byte[w * h];
        goldFlag = new byte[w * h];
        topRun = new int[w];
        botRun = new int[w];
        obsCol = new boolean[w];
        stack = new int[w * h];
        seen = new boolean[w * h];
    }

    static boolean isGreen(int r, int g, int b) {
        // b must be clearly below g: otherwise the light-blue / pale-green daytime sky counts as 'cactus'
        return g > 38 && b * 100 < g * 92 && g - b > 16 && g * 100 > r * 104 && g - r > 8;
    }

    static boolean isGold(int r, int g, int b) {
        return r > 200 && g > 150 && b < 75 && g - b > 90 && r - b > 110 && g * 100 < r * 96;
    }

    static boolean isFire(int r, int g, int b) {
        return r > 140 && b < 100 && r - b > 90 && g * 100 < r * 80 && g * 100 > r * 12;
    }

    static boolean isYellow(int r, int g, int b) {
        return r > 215 && g > 165 && b < 150 && g * 100 >= r * 80 && r - b > 80;
    }

    /**
     * @param rgb packed 0xRRGGBB, row-major
     * @param ignore optional {x0,y0,x1,y1} rectangle (our own overlay) to treat as unknown
     */
    Result analyze(int[] rgb, int w, int h, int[] ignore, float lastBx, float lastBy) {
        ensure(w, h);
        Result res = new Result();

        // ---- play area bottom (skip a black system navigation bar) ----
        int pb = h;
        int maxBar = (int) (h * 0.12f);
        while (pb > h - maxBar && rowIsBlack(rgb, pb - 1)) pb--;
        res.playBottom = pb;

        int ix0 = -1, iy0 = -1, ix1 = -1, iy1 = -1;
        if (ignore != null) { ix0 = ignore[0]; iy0 = ignore[1]; ix1 = ignore[2]; iy1 = ignore[3]; }

        // ---- classify pixels ----
        long lumSum = 0; int lumN = 0;
        for (int y = 0; y < pb; y++) {
            int row = y * w;
            boolean inIgnoreRow = ignore != null && y >= iy0 && y < iy1;
            for (int x = 0; x < w; x++) {
                int p = rgb[row + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                byte c = 0;
                goldFlag[row + x] = 0;
                if (inIgnoreRow && x >= ix0 && x < ix1) {
                    c = 9; // unknown
                } else if (isGreen(r, g, b)) {
                    c = 1;
                } else if (isGold(r, g, b)) {
                    c = 1; goldFlag[row + x] = 1;
                } else if (isFire(r, g, b)) {
                    c = 2;
                } else if (isYellow(r, g, b)) {
                    c = 3;
                }
                cls[row + x] = c;
                if (c == 0 && ((x + y) & 7) == 0) { lumSum += (r * 3 + g * 6 + b) / 10; lumN++; }
            }
        }
        res.brightness = lumN > 0 ? (float) lumSum / lumN : 0;

        // ---- column runs anchored to top / bottom ----
        int tol = Math.max(3, h / 190);
        for (int x = 0; x < w; x++) {
            topRun[x] = runFromTop(x, pb, tol);
            botRun[x] = runFromBottom(x, pb, tol);
        }
        float minRun = 0.03f * h;
        int flagged = flagColumns(minRun);
        if (flagged > w * 0.5f) { // something wide (ground band, big scenery): demand long runs
            minRun = 0.15f * h;
            flagColumns(minRun);
        }

        // ---- cluster obstacle columns ----
        int x = 0;
        while (x < w) {
            if (!obsCol[x]) { x++; continue; }
            int start = x, last = x;
            while (x < w && (obsCol[x] || x - last <= 5)) { if (obsCol[x]) last = x; x++; }
            int end = last;
            int width = end - start + 1;
            boolean touchesEdge = start == 0 || end >= w - 1;
            if (width < w * (touchesEdge ? 0.02f : 0.06f) || width > w * 0.34f) continue;
            res.obstacles.add(buildObstacle(start, end, pb, minRun, touchesEdge));
        }

        findBlobs(res, w, h, lastBx, lastBy);
        findPlayAgain(rgb, res, pb);
        return res;
    }

    /** Looks for a wide black rounded button in the lower half (the game-over 'Play again' button). */
    private void findPlayAgain(int[] rgb, Result res, int pb) {
        int y0 = (int) (h * 0.50f), runStart = -1;
        int xa = (int) (w * 0.15f), xb = (int) (w * 0.85f);
        for (int y = y0; y <= pb; y++) {
            boolean blk = false;
            if (y < pb) {
                int dark = 0, n = 0;
                for (int x = xa; x < xb; x += 3) {
                    int p = rgb[y * w + x];
                    if (((p >> 16) & 255) < 40 && ((p >> 8) & 255) < 40 && (p & 255) < 40) dark++;
                    n++;
                }
                blk = dark > n * 0.75f; // the white button label must not split the button
            }
            if (blk) { if (runStart < 0) runStart = y; }
            else if (runStart >= 0) {
                int len = y - runStart;
                if (len >= 0.03f * h && len <= 0.12f * h) {
                    res.btnX = w * 0.5f;
                    res.btnY = runStart + len * 0.5f;
                    return;
                }
                runStart = -1;
            }
        }
    }

    private int flagColumns(float minRun) {
        int n = 0;
        for (int x = 0; x < w; x++) {
            obsCol[x] = topRun[x] >= minRun || botRun[x] >= minRun;
            if (obsCol[x]) n++;
        }
        return n;
    }

    private boolean rowIsBlack(int[] rgb, int y) {
        int dark = 0, n = 0;
        for (int x = 0; x < w; x += 3) {
            int p = rgb[y * w + x];
            if (((p >> 16) & 255) < 24 && ((p >> 8) & 255) < 24 && (p & 255) < 24) dark++;
            n++;
        }
        return dark > n * 0.85f;
    }

    private int runFromTop(int x, int pb, int tol) {
        int last = -1, miss = 0;
        for (int y = 0; y < pb; y++) {
            byte c = cls[y * w + x];
            if (c == 1) { last = y; miss = 0; }
            else if (c == 9) { /* unknown: neither extends nor breaks */ }
            else { miss++; if (miss > tol) break; }
        }
        return last + 1;
    }

    private int runFromBottom(int x, int pb, int tol) {
        int first = -1, miss = 0;
        for (int y = pb - 1; y >= 0; y--) {
            byte c = cls[y * w + x];
            if (c == 1) { first = y; miss = 0; }
            else if (c == 9) { }
            else { miss++; if (miss > tol) break; }
        }
        return first < 0 ? 0 : pb - first;
    }

    private Obstacle buildObstacle(int x0, int x1, int pb, float minRun, boolean edge) {
        int width = x1 - x0 + 1;
        int a = x0 + width / 5, b = x1 - width / 5;
        if (b < a) { a = x0; b = x1; }
        int n = b - a + 1;
        int[] t = new int[n], bt = new int[n];
        for (int i = 0; i < n; i++) { t[i] = topRun[a + i]; bt[i] = botRun[a + i]; }
        Arrays.sort(t); Arrays.sort(bt);
        int medTop = t[n / 2], medBot = bt[n / 2];

        Obstacle o = new Obstacle();
        float bodyW = width;
        float capH = CAP_H_PER_BODY_W * bodyW;
        float over = CAP_OVERHANG * bodyW;
        o.x0 = x0 - over;
        o.x1 = x1 + over;
        o.hasTop = medTop >= minRun * 0.5f;
        o.hasBottom = medBot >= minRun * 0.5f;
        o.gapTop = o.hasTop ? medTop + capH : 0;
        o.gapBottom = o.hasBottom ? (pb - medBot) - capH : pb;

        int gold = 0, tot = 0;
        for (int xx = x0; xx <= x1; xx += 2) {
            for (int y = 0; y < pb; y += 3) {
                if (cls[y * w + xx] == 1) { tot++; if (goldFlag[y * w + xx] == 1) gold++; }
            }
        }
        o.golden = tot > 0 && gold > tot * 0.5f;
        return o;
    }

    // ---- bird and pickups: connected components of warm (fire / yellow) pixels ----
    private void findBlobs(Result res, int w, int h, float lastBx, float lastBy) {
        Arrays.fill(seen, false);
        float bestScore = -1;
        for (int y0 = 0; y0 < h; y0++) {
            for (int x0 = 0; x0 < w; x0++) {
                int idx0 = y0 * w + x0;
                byte c0 = cls[idx0];
                if ((c0 != 2 && c0 != 3) || seen[idx0]) continue;
                int sp = 0;
                stack[sp++] = idx0; seen[idx0] = true;
                int minx = x0, maxx = x0, miny = y0, maxy = y0, count = 0, fire = 0;
                while (sp > 0) {
                    int idx = stack[--sp];
                    int cx = idx % w, cy = idx / w;
                    count++;
                    if (cls[idx] == 2) fire++;
                    if (cx < minx) minx = cx;
                    if (cx > maxx) maxx = cx;
                    if (cy < miny) miny = cy;
                    if (cy > maxy) maxy = cy;
                    for (int dy = -5; dy <= 5; dy++) {
                        int ny = cy + dy;
                        if (ny < 0 || ny >= h) continue;
                        for (int dx = -5; dx <= 5; dx++) {
                            int nx = cx + dx;
                            if (nx < 0 || nx >= w) continue;
                            int ni = ny * w + nx;
                            byte cn = cls[ni];
                            if (!seen[ni] && (cn == 2 || cn == 3)) { seen[ni] = true; stack[sp++] = ni; }
                        }
                    }
                }
                int bw = maxx - minx + 1, bh = maxy - miny + 1;
                float aspect = bw / (float) bh;
                float fill = count / (0.785f * bw * bh);
                float fireFrac = fire / (float) count;
                if (DEBUG) System.out.printf("blob bw=%d bh=%d count=%d fill=%.2f fireFrac=%.2f at (%d,%d)%n", bw, bh, count, fill, fireFrac, minx, miny);
                if (aspect < 0.7f || aspect > 1.4f) continue;
                float cx = (minx + maxx) * 0.5f, cy = (miny + maxy) * 0.5f;
                if (fireFrac >= 0.8f) { // orange ball = bird
                    if (bw < 0.06f * w || bw > 0.20f * w || fill < 0.30f) continue;
                    float score = count;
                    if (lastBx >= 0) score -= (float) Math.hypot(cx - lastBx, cy - lastBy) * 2f;
                    if (score > bestScore) {
                        bestScore = score;
                        res.birdFound = true;
                        res.bx = cx; res.by = cy; res.br = Math.max(bw, bh) * 0.5f;
                    }
                } else if (fireFrac <= 0.7f && aspect >= 0.8f && aspect <= 1.25f) { // yellow face = emoji pickup
                    if (bw < 0.06f * w || bw > 0.16f * w || fill < 0.25f) continue;
                    Pickup p = new Pickup();
                    p.x = cx; p.y = cy; p.r = Math.max(bw, bh) * 0.5f;
                    res.pickups.add(p);
                }
            }
        }
        if (res.birdFound) {
            for (int i = res.pickups.size() - 1; i >= 0; i--) {
                Pickup p = res.pickups.get(i);
                if (Math.hypot(p.x - res.bx, p.y - res.by) < res.br * 0.9f) res.pickups.remove(i);
            }
        }
    }
}
