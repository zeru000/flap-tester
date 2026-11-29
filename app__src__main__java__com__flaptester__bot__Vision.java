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
    static final float CAP_H_PER_BODY_W = 0.50f;  // cap height below the green body / body width (measured)
    static final float CAP_OVERHANG = 0.14f;      // cap overhang per side / body width (measured)
    static final float GAP_FRAC = 0.26f;          // typical gap height / screen height (really varies 0.23-0.33)
    static final float CAP_H_FRAC_W = 0.092f;     // cap height / screen WIDTH (measured on 5 real screenshots: 110 px of 1201)
    static final float HUD_FRAC = 0.105f;         // score / buttons live above this line: ignore for cactus
    static final float BIRD_X = 0.25f;            // bird centre x / width (fixed in this game)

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
                    c = 4; // golden cap: not part of the green body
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
        int tol = Math.max(4, h / 64);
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

        findBird(res, rgb, w, h, pb);
        findPickups(res, pb);
        findPlayAgain(rgb, res, pb);
        return res;
    }


    // ---- emoji pickups (round face with a ring; worth +10): blobs of warm colours that are round and bird-sized ----
    private int[] blk; private boolean[] blkSeen; private int[] blkStack;
    private void findPickups(Result res, int pb) {
        final int B = 3;
        int gw = w / B, gh = pb / B;
        if (gw <= 0 || gh <= 0) return;
        if (blk == null || blk.length < gw * gh) { blk = new int[gw * gh]; blkSeen = new boolean[gw * gh]; blkStack = new int[gw * gh]; }
        java.util.Arrays.fill(blkSeen, 0, gw * gh, false);
        int hudB = (int) (HUD_FRAC * h) / B;
        int xminB = (int) ((BIRD_X + 0.10f) * w) / B;
        // a block is "warm" when enough of its pixels are fire / gold / yellow
        for (int gy = 0; gy < gh; gy++) {
            for (int gx = 0; gx < gw; gx++) {
                int n = 0;
                for (int dy = 0; dy < B; dy++) {
                    int row = (gy * B + dy) * w + gx * B;
                    for (int dx = 0; dx < B; dx++) { byte c = cls[row + dx]; if (c == 2 || c == 3 || c == 4) n++; }
                }
                blk[gy * gw + gx] = n >= 2 ? 1 : 0;
            }
        }
        for (int gy = hudB; gy < gh; gy++) {
            for (int gx = xminB; gx < gw; gx++) {
                int idx = gy * gw + gx;
                if (blk[idx] == 0 || blkSeen[idx]) continue;
                int sp = 0, cnt = 0, x0 = gx, x1 = gx, y0 = gy, y1 = gy;
                blkStack[sp++] = idx; blkSeen[idx] = true;
                while (sp > 0) {
                    int c = blkStack[--sp];
                    int cy = c / gw, cx = c - cy * gw;
                    cnt++;
                    if (cx < x0) x0 = cx; if (cx > x1) x1 = cx; if (cy < y0) y0 = cy; if (cy > y1) y1 = cy;
                    for (int ny = cy - 1; ny <= cy + 1; ny++) {
                        if (ny < hudB || ny >= gh) continue;
                        for (int nx = cx - 1; nx <= cx + 1; nx++) {
                            if (nx < xminB || nx >= gw) continue;
                            int ni = ny * gw + nx;
                            if (blk[ni] != 0 && !blkSeen[ni]) { blkSeen[ni] = true; blkStack[sp++] = ni; }
                        }
                    }
                }
                float bw = (x1 - x0 + 1) * B, bh = (y1 - y0 + 1) * B;
                float asp = bw / bh;
                float fill = cnt / (float) ((x1 - x0 + 1) * (y1 - y0 + 1));
                float pcy = (y0 + y1 + 1) * 0.5f * B;
                if (bw >= 0.10f * w && bw <= 0.19f * w && asp > 0.75f && asp < 1.33f && fill > 0.12f && fill < 0.75f
                        && pcy > 0.18f * h && pcy < 0.84f * pb) { // not the floor scenery
                    Pickup p = new Pickup();
                    p.x = (x0 + x1 + 1) * 0.5f * B; p.y = (y0 + y1 + 1) * 0.5f * B; p.r = (bw + bh) * 0.25f;
                    res.pickups.add(p);
                }
            }
        }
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
        int hud = (int) (HUD_FRAC * h);
        for (int y = hud; y < pb; y++) {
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
        int nt = 0, nb = 0;
        for (int i = 0; i < n; i++) {
            int tr = topRun[a + i], br = botRun[a + i];
            if (tr >= minRun) t[nt++] = tr;
            if (br >= minRun) bt[nb++] = br;
        }
        boolean hasTop = nt >= n * 0.4f, hasBot = nb >= n * 0.4f;
        float medTop = 0, medBot = 0;
        if (hasTop) { Arrays.sort(t, 0, nt); medTop = t[nt / 2]; }
        if (hasBot) { Arrays.sort(bt, 0, nb); medBot = bt[nb / 2]; }

        Obstacle o = new Obstacle();
        float bodyW = Math.min(width, 0.20f * w);
        float capH = CAP_H_FRAC_W * w;
        float over = CAP_OVERHANG * bodyW;
        o.x0 = x0 - over;
        o.x1 = x1 + over;
        o.hasTop = hasTop;
        o.hasBottom = hasBot;
        float gTop = hasTop ? medTop + capH : -1;
        float gBot = hasBot ? (pb - medBot) - capH : -1;
        float prior = GAP_FRAC * h;
        // gaps are 0.23-0.33 h in the real game: accept anything plausible, only fall back when one edge is missing/garbage
        boolean consistent = hasTop && hasBot && (gBot - gTop) > 0.17f * h && (gBot - gTop) < 0.42f * h;
        if (!consistent) {
            // the gap is the same size every time: trust the edge that is easier to see (bottom) and derive the other
            if (hasBot) gTop = gBot - prior;
            else if (hasTop) gBot = gTop + prior;
            else { gTop = 0; gBot = pb; }
        }
        o.gapTop = gTop;
        o.gapBottom = gBot;
        o.golden = false;
        return o;
    }

    // ---- bird: the orange ball always sits at the same x, so look at a thin vertical strip there ----
    // (a strip ignores the "+10" popup, the white wing and the white ring around the ball)
    private void findBird(Result res, int[] pix, int w, int h, int pb) {
        int xa = Math.round((BIRD_X - 0.055f) * w), xb = Math.round((BIRD_X + 0.015f) * w);
        int sw = xb - xa;
        int bestS = -1, bestE = -1, bestLen = 0;
        int start = -1, end = -1, gap = 0;
        for (int y = 0; y <= pb; y++) {
            int fire = 0;
            if (y < pb) for (int x = xa; x < xb; x++) { byte c = cls[y * w + x]; if (c == 2 || c == 3 || c == 4) fire++; }
            boolean on = fire >= sw * 0.6f;
            if (on) {
                if (start < 0) start = y;
                end = y; gap = 0;
            } else if (start >= 0) {
                gap++;
                if (gap > 3 || y == pb) {
                    int len = end - start + 1;
                    if (len > bestLen) { bestLen = len; bestS = start; bestE = end; }
                    start = -1; gap = 0;
                }
            }
        }
        if (bestLen < 0.09f * w || bestLen > 0.23f * w) return;
        float r = bestLen * 0.5f + 1f;
        float cy = (bestS + bestE) * 0.5f;
        // the ball always has a white wing on its left: reject orange things (ground, emoji faces) without one
        int wx0 = Math.round(0.07f * w), wx1 = Math.round((BIRD_X - 0.075f) * w);
        int wy0 = Math.max(0, Math.round(cy - 0.06f * w)), wy1 = Math.min(pb, Math.round(cy + 0.06f * w));
        int white = 0, area = Math.max(1, (wx1 - wx0) * (wy1 - wy0));
        for (int y = wy0; y < wy1; y++) {
            for (int x = wx0; x < wx1; x++) {
                int p = pix[y * w + x];
                if (((p >> 16) & 255) > 225 && ((p >> 8) & 255) > 225 && (p & 255) > 215) white++;
            }
        }
        if (white < area * 0.06f) return;
        int xl = -1;
        for (int y = Math.round(cy - 0.35f * r); y <= Math.round(cy + 0.35f * r); y++) {
            if (y < 0 || y >= pb) continue;
            for (int x = Math.round(0.08f * w); x < xb; x++) {
                byte c = cls[y * w + x];
                if (c == 2 || c == 4) { if (xl < 0 || x < xl) xl = x; break; }
            }
        }
        res.birdFound = true;
        res.bx = xl >= 0 ? xl + r : BIRD_X * w;
        res.by = cy;
        res.br = r;
    }
}
