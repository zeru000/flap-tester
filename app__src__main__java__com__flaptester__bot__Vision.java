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
    static boolean RING_ONLY = false; // desktop tests: skip the orange detector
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
        // min(r,b) < 190: pale mint daytime sky (235,248,222) is not cactus (cactus 99th pct min(r,b) = 154)
        if (g > 38 && b * 100 < g * 92 && g - b > 16 && g * 100 > r * 104 && g - r > 8 && Math.min(r, b) < 190) return true;
        // shaded bands on the cactus at night / dusk, e.g. (28,39,25): dark but clearly green-dominant
        return g >= 24 && g < 100 && g * 100 > r * 118 && g * 100 > b * 122 && g - Math.max(r, b) >= 6;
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

        // Once the ball has proved to be a ringed ball (ring size locked), the ring detector goes first: the orange test
        // also fires on the yellow "+10" pop-ups and on-screen buttons, which made the ball jump 200 px between frames.
        if (ringRLocked > 0 && !RING_ONLY) {
            findBirdRing(res, rgb, pb, lastBy);
            if (!res.birdFound) findBirdTemplate(res, rgb, pb, lastBy);
            if (!res.birdFound) {   // fallback, but not something far smaller than the known ball (gold coins on cactus caps)
                findBird(res, rgb, w, h, pb);
                if (res.birdFound && res.br < 0.8f * ringRLocked) { res.birdFound = false; res.bx = 0; res.by = 0; res.br = 0; }
            }
        }
        else {
            findBird(res, rgb, w, h, pb);
            // other ball skins (blue, purple, black ...): the orange test above fails, so find the ball by its white outline ring
            if (RING_ONLY) res.birdFound = false; // test switch
            if (!res.birdFound) findBirdRing(res, rgb, pb, lastBy);
        }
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
                        && pcy > 0.18f * h && pcy < 0.70f * h) { // not the floor scenery
                    Pickup p = new Pickup();
                    p.x = (x0 + x1 + 1) * 0.5f * B; p.y = (y0 + y1 + 1) * 0.5f * B; p.r = (bw + bh) * 0.25f;
                    res.pickups.add(p);
                }
            }
        }
    }

    /**
     * Looks for the wide black rounded 'Play again' button in the lower half of the game-over screen.
     * Rows through its white label (bigger on newer versions of the screen) or its rounded corners can be only
     * ~70 % dark, so single rows only need to be half dark; short light gaps are bridged and the whole band is
     * then checked: 0.03-0.12 h tall, >= 70 % dark on average, near-pure black, light rows above and below.
     */
    /** ORIGINAL app version (kept for regression tests, -Dbtnv1=true). Looks for a wide black rounded button in the lower half (the game-over 'Play again' button). */
    private void findPlayAgainV1(int[] rgb, Result res, int pb) {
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

    static boolean BTN_V1 = Boolean.getBoolean("btnv1");
    static float BTN_ROW = 0.5f, BTN_MEAN = 0.7f;
    private void findPlayAgain(int[] rgb, Result res, int pb) {
        if (BTN_V1) { findPlayAgainV1(rgb, res, pb); return; }
        int y0 = (int) (h * 0.50f);
        int xa = (int) (w * 0.15f), xb = (int) (w * 0.85f);
        int n = 0; for (int x = xa; x < xb; x += 3) n++;
        float[] frac = new float[pb + 1];
        for (int y = y0; y < pb; y++) {
            int dark = 0;
            for (int x = xa; x < xb; x += 3) {
                int p = rgb[y * w + x];
                if (((p >> 16) & 255) < 40 && ((p >> 8) & 255) < 40 && (p & 255) < 40) dark++;
            }
            frac[y] = dark / (float) n;
        }
        int runStart = -1, lastOn = -1;
        for (int y = y0; y <= pb; y++) {
            boolean on = y < pb && frac[y] >= BTN_ROW;
            if (on) { if (runStart < 0) runStart = y; lastOn = y; continue; }
            if (runStart >= 0 && (y - lastOn > 3 || y == pb)) {
                int len = lastOn - runStart + 1;
                float mean = 0; for (int k = runStart; k <= lastOn; k++) mean += frac[k]; mean /= len;
                boolean lightAbove = runStart - 3 >= y0 && frac[runStart - 3] < 0.2f, lightBelow = lastOn + 3 >= pb || frac[lastOn + 3] < 0.2f;
                if (len >= 0.03f * h && len <= 0.12f * h && mean >= BTN_MEAN && lightAbove && lightBelow) {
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

    static float TEXT_TOL = 0.09f; // fraction of h: overlays (score banner, 'world record' text) crossing the top cactus
    private int runFromTop(int x, int pb, int tol) {
        tol = Math.max(tol, (int) (TEXT_TOL * h));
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
        tol = Math.max(tol, (int) (TEXT_TOL * h)); // shadow bands / watermarks crossing the bottom cactus
        int first = -1, miss = 0;
        for (int y = pb - 1; y >= 0; y--) {
            byte c = cls[y * w + x];
            if (c == 1) { first = y; miss = 0; }
            else if (c == 9) { }
            else { miss++; if (miss > tol) break; }
        }
        return first < 0 ? 0 : pb - first;
    }

    static final float TILT_FRAC = 0.05f;
    /** median of the valid runs in one third (k = 0 left, 2 right) of columns a..b; NaN when that third has none */
    private static float thirdMedian(int[] run, int a, int b, int k, float minRun) {
        int n = b - a + 1, s = a + k * n / 3, e = a + (k + 1) * n / 3; int[] v = new int[Math.max(1, e - s)]; int m = 0;
        for (int x = s; x < e; x++) if (run[x] >= minRun) v[m++] = run[x];
        if (m == 0) return Float.NaN;   // NaN never counts as a lean
        Arrays.sort(v, 0, m); return v[m / 2];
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
        if (DEBUG_TPL) { StringBuilder sb = new StringBuilder("cols " + x0 + "-" + x1 + " top:"); for (int i = a; i <= b; i++) sb.append(' ').append(topRun[i]); sb.append(" bot:"); for (int i = a; i <= b; i++) sb.append(' ').append(botRun[i]); System.err.println(sb); }
        float medTop = 0, medBot = 0;
        if (hasTop) { Arrays.sort(t, 0, nt); medTop = t[nt / 2]; }
        if (hasBot) { Arrays.sort(bt, 0, nb); medBot = bt[nb / 2]; }
        // tilted cactus (later in the game): its edge differs a lot from column to column. Measure it over the full
        // width and take its far end (90th percentile), not the median, or the gap looks far bigger than it is.
        // a real lean: fully on screen, and the median edge of the left third differs from the right third's
        boolean tiltTop = !edge && hasTop && Math.abs(thirdMedian(topRun, a, b, 0, minRun) - thirdMedian(topRun, a, b, 2, minRun)) > TILT_FRAC * h;
        boolean tiltBot = !edge && hasBot && Math.abs(thirdMedian(botRun, a, b, 0, minRun) - thirdMedian(botRun, a, b, 2, minRun)) > TILT_FRAC * h;
        if (tiltTop || tiltBot) {
            int[] ft = new int[width], fb = new int[width]; int mt = 0, mb = 0;
            for (int x = x0; x <= x1; x++) { if (topRun[x] >= minRun) ft[mt++] = topRun[x]; if (botRun[x] >= minRun) fb[mb++] = botRun[x]; }
            if (tiltTop && mt > 0) { Arrays.sort(ft, 0, mt); medTop = ft[(int) (mt * 0.9f)]; }
            if (tiltBot && mb > 0) { Arrays.sort(fb, 0, mb); medBot = fb[(int) (mb * 0.9f)]; }
        }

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
        if ((tiltTop || tiltBot) && hasTop && hasBot && gBot - gTop > 0.05f * h) consistent = true;   // a tilted edge narrows the gap: keep it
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

    // ---- bird, any colour: every ball skin has a thin WHITE ring around a coloured (non-white) ball ----
    // For a candidate centre we sample the circle where the ring should be: the ring pixel must be near-white and
    // the pixel just inside it clearly darker / more colourful. The left side is skipped (the white wing covers it).
    static final float RING_R = 0.083f;   // ring radius / width (measured: 30 px at 360)
    static final float RING_MIN_SCORE = 0.62f;
    private static final int RING_ANG = 32;
    private int[] minCh;                   // min(r,g,b) per pixel of the search strip
    private int stripX0, stripW;
    private int ringRadCache = -1;
    private int[][] ringDx, ringDy;        // [radius variant][angle]
    private int ringAngles;

    private void ringTables(int R) {
        if (ringRadCache == R) return;
        ringRadCache = R;
        // variants: offsets for radii R-5 (inside sample), R-1, R, R+1, R+2
        int[] radii = {R - 5, R - 1, R, R + 1, R + 2, R + 5};
        int n = 0;
        for (int k = 0; k < RING_ANG; k++) if (Math.cos(2 * Math.PI * k / RING_ANG) >= -0.55) n++;
        ringAngles = n;
        ringDx = new int[radii.length][n];
        ringDy = new int[radii.length][n];
        for (int v = 0; v < radii.length; v++) {
            int i = 0;
            for (int k = 0; k < RING_ANG; k++) {
                double th = 2 * Math.PI * k / RING_ANG, c = Math.cos(th), s = Math.sin(th);
                if (c < -0.55) continue; // wing side
                ringDx[v][i] = (int) Math.round(c * radii[v]);
                ringDy[v][i] = (int) Math.round(s * radii[v]);
                i++;
            }
        }
    }

    /** fraction of ring samples that look like "white ring around a non-white ball" for centre (cx,cy) and radius set rv (1..3 = R-1..R+1 base) */
    static boolean RING_V2 = !Boolean.getBoolean("ringv1");
    private int[] satCh;
    /** saturation (max-min) at the whitest of the ring samples for angle i */
    private int satAt(int cx, int cy, int i) {
        int best = -1, sat = 255;
        for (int v = 1; v <= 4; v++) {
            int x = cx + ringDx[v][i] - stripX0, y = cy + ringDy[v][i];
            if (x < 0 || x >= stripW || y < 0 || y >= h) continue;
            int m = minCh[y * stripW + x]; if (m > best) { best = m; sat = satCh[y * stripW + x]; }
        }
        return sat;
    }
    private float ringScore(int cx, int cy, int pb, int giveUpBelow) {
        int n = ringAngles, hits = 0, miss = 0, maxMiss = n - giveUpBelow;
        for (int i = 0; i < n; i++) {
            int ring = 0;
            for (int v = 1; v <= 4; v++) {
                int x = cx + ringDx[v][i] - stripX0, y = cy + ringDy[v][i];
                if (x < 0 || x >= stripW || y < 0 || y >= pb) continue;
                int m = minCh[y * stripW + x];
                if (m > ring) ring = m;
            }
            int xi = cx + ringDx[0][i] - stripX0, yi = cy + ringDy[0][i];
            boolean hit = false;
            if (xi >= 0 && xi < stripW && yi >= 0 && yi < pb) {
                int inner = minCh[yi * stripW + xi];
                if (RING_V2) {
                    int xo = cx + ringDx[5][i] - stripX0, yo = cy + ringDy[5][i];
                    int ringSat = satAt(cx, cy, i);
                    boolean white = ring >= 175 && ringSat <= 45;
                    boolean outerC = false;
                    if (xo >= 0 && xo < stripW && yo >= 0 && yo < pb) { int om = minCh[yo * stripW + xo], os = satCh[yo * stripW + xo]; outerC = ring - om >= 60 || os >= 60; }
                    hit = white && (ring - inner >= 45 || outerC);
                } else hit = ring >= 170 && ring - inner >= 70;
            }
            if (hit) hits++;
            else if (++miss > maxMiss) return 0;
        }
        return hits / (float) n;
    }

    // ---- learned picture of the ball: averaged from confident ring detections, used when the ring test fails
    // (pale avatar on a pale sky, ball touching a button or a "+10"). Grey levels, every 2nd pixel inside the disc.
    static final int TPL_MIN = 10; static final float TPL_MAX_MAD = 0.9f;
    private float[] tpl; private int[] tplDx, tplDy; private int tplN, tplCount, tplR = -1;
    private void tplOffsets(int R) {
        int n = 0; for (int dy = -R; dy <= R; dy += 2) for (int dx = -R; dx <= R; dx += 2) if (dx * dx + dy * dy <= R * R) n++;
        tplDx = new int[n]; tplDy = new int[n]; n = 0;
        for (int dy = -R; dy <= R; dy += 2) for (int dx = -R; dx <= R; dx += 2) if (dx * dx + dy * dy <= R * R) { tplDx[n] = dx; tplDy[n] = dy; n++; }
        tplN = n; tpl = new float[n]; tplCount = 0; tplR = R;
    }
    private static int grey(int p) { return (((p >> 16) & 255) + ((p >> 8) & 255) + (p & 255)) / 3; }
    private void learnTemplate(int[] pix, int cx, int cy) {
        int R = Math.round(ringRLocked) - 2;
        if (R != tplR) tplOffsets(R);
        if (cx - R < 0 || cx + R >= w || cy - R < 0 || cy + R >= h) return;
        float a = tplCount == 0 ? 1f : (tplCount < 20 ? 1f / (tplCount + 1) : 0.05f);
        for (int i = 0; i < tplN; i++) tpl[i] += a * (grey(pix[(cy + tplDy[i]) * w + cx + tplDx[i]]) - tpl[i]);
        tplCount++;
    }
    private void findBirdTemplate(Result res, int[] pix, int pb, float lastBy) {
        if (tplCount < TPL_MIN || lastBy < 0) return;
        int R = tplR, cxa = Math.round(0.20f * w), cxb = Math.round(0.29f * w);
        int ya = Math.max(R, Math.round(lastBy - 0.12f * h)), yb = Math.min(pb - R / 2, Math.round(lastBy + 0.12f * h));
        ya = Math.max(ya, Math.round(HUD_FRAC * h));
        float tm = 0; for (int i = 0; i < tplN; i++) tm += tpl[i]; tm /= tplN;
        float best = Float.MAX_VALUE; int bx = -1, by = -1;
        for (int pass = 0; pass < 2; pass++) {
            int x0 = pass == 0 ? cxa : bx - 2, x1 = pass == 0 ? cxb : bx + 2, y0 = pass == 0 ? ya : by - 2, y1 = pass == 0 ? yb : by + 2, st = pass == 0 ? 2 : 1;
            for (int cy = y0; cy <= y1; cy += st) for (int cx = x0; cx <= x1; cx += st) {
                if (cx - R < 0 || cx + R >= w || cy - R < 0 || cy + R >= h || inCactus(res, cx, cy)) continue;
                float pm = 0; for (int i = 0; i < tplN; i++) pm += grey(pix[(cy + tplDy[i]) * w + cx + tplDx[i]]); pm /= tplN;
                float mad = 0; for (int i = 0; i < tplN; i++) mad += Math.abs(grey(pix[(cy + tplDy[i]) * w + cx + tplDx[i]]) - pm - (tpl[i] - tm));
                mad /= tplN;
                float pd = 0; for (int i = 0; i < tplN; i++) pd += Math.abs(grey(pix[(cy + tplDy[i]) * w + cx + tplDx[i]]) - pm); pd /= tplN;
                mad = mad / tplDev() + (pd < 0.6f * tplDev() ? 1f : 0f);   // flat sky / plain areas cannot pass
                if (mad < best) { best = mad; bx = cx; by = cy; }
            }
            if (bx < 0) return;
        }
        lastTplMad = best;
        if (DEBUG_TPL) System.err.printf("tpl %.3f%n", best);
        if (best > TPL_MAX_MAD) return;
        res.birdFound = true; res.bx = bx; res.by = by; res.br = R;
    }
    /** a live ball's centre is never inside a cactus: the round cracked caps otherwise pass for a pale ball */
    static boolean inCactus(Result res, int cx, int cy) {
        for (Obstacle o : res.obstacles)
            if (cx >= o.x0 && cx <= o.x1 && ((o.hasTop && cy < o.gapTop) || (o.hasBottom && cy > o.gapBottom))) return true;
        return false;
    }
    float lastTplMad = -1; static boolean DEBUG_TPL = Boolean.getBoolean("tpl.debug");
    private float tplDev() { float tm = 0; for (int i = 0; i < tplN; i++) tm += tpl[i]; tm /= tplN; float d = 0; for (int i = 0; i < tplN; i++) d += Math.abs(tpl[i] - tm); return Math.max(1f, d / tplN); }

    // ring radius differs between skins / devices (phone 0.083 w, 30 Nov video 0.072 w): try several, then lock on
    static final float[] RING_RS = {0.068f, 0.072f, 0.077f, 0.083f, 0.089f};
    private float ringRLocked = -1; private int ringLockHits;
    private void findBirdRing(Result res, int[] pix, int pb, float lastBy) {
        int Rmax = Math.round(0.095f * w);
        int cxa = Math.round(0.20f * w), cxb = Math.round(0.29f * w);
        stripX0 = Math.max(0, cxa - Rmax - 7);
        int sx1 = Math.min(w, cxb + Rmax + 8);
        stripW = sx1 - stripX0;
        if (minCh == null || minCh.length < stripW * h) { minCh = new int[stripW * h]; satCh = new int[stripW * h]; }
        for (int y = 0; y < pb; y++) {
            int o = y * w, so = y * stripW;
            for (int x = stripX0; x < sx1; x++) {
                int p = pix[o + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                int mn = Math.min(r, Math.min(g, b)); minCh[so + x - stripX0] = mn; satCh[so + x - stripX0] = Math.max(r, Math.max(g, b)) - mn;
            }
        }
        int[] cand;
        if (ringRLocked > 0) { int R0 = Math.round(ringRLocked); cand = new int[]{R0 - 1, R0, R0 + 1}; }
        else { cand = new int[RING_RS.length]; for (int i = 0; i < cand.length; i++) cand[i] = Math.round(RING_RS[i] * w); }
        float best = 0; int bcx = -1, bcy = -1, bR = -1;
        for (int R : cand) {
            ringTables(R);
            int cya = Math.round(HUD_FRAC * h), cyb = pb - R / 2;
            int need = (int) Math.ceil(RING_MIN_SCORE * ringAngles);
            float bs = 0; int sx = -1, sy = -1;
            for (int pass = 0; pass < 2 && bs < RING_MIN_SCORE; pass++) {
                int ya = cya, yb = cyb;
                if (pass == 0) {
                    if (lastBy < 0) continue;
                    ya = Math.max(cya, Math.round(lastBy - 0.12f * h)); yb = Math.min(cyb, Math.round(lastBy + 0.12f * h));
                }
                for (int cy = ya; cy <= yb; cy += 2)
                    for (int cx = cxa; cx <= cxb; cx += 2) {
                        if (inCactus(res, cx, cy)) continue;
                        float sc = ringScore(cx, cy, pb, need - 4);
                        if (sc > bs) { bs = sc; sx = cx; sy = cy; }
                    }
            }
            if (sx < 0) continue;
            for (int cy = sy - 2; cy <= sy + 2; cy++)
                for (int cx = sx - 2; cx <= sx + 2; cx++) { if (inCactus(res, cx, cy)) continue; float sc = ringScore(cx, cy, pb, 0); if (sc > bs) { bs = sc; sx = cx; sy = cy; } }
            if (bs > best + 0.02f || (Math.abs(bs - best) <= 0.02f && R > bR)) { best = bs; bcx = sx; bcy = sy; bR = R; }
        }
        if (bcx < 0 || best < RING_MIN_SCORE) return;
        if (best > 0.8f) { // confident: lock the radius after a few agreeing frames
            if (ringRLocked < 0) { if (++ringLockHits >= 5) ringRLocked = bR; } else ringRLocked = 0.9f * ringRLocked + 0.1f * bR;
        }
        if (best > 0.8f && ringRLocked > 0) learnTemplate(pix, bcx, bcy);
        res.birdFound = true;
        res.bx = bcx;
        res.by = bcy;
        res.br = bR - 2; // same scale as the orange detector (radius of the coloured ball)
    }
}
