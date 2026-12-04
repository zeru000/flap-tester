package com.flaptester.bot;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.view.View;

/**
 * Optional debug drawing over the game (toggle on the app screen): what the bot sees and plans.
 *   cyan box      bird as detected
 *   red lines     cactus gap edges detected this frame (dashed = edge not seen, filled in by the bot)
 *   blue lines    predicted gap where the bird will be (shaded = how unsure the prediction still is)
 *   magenta line  the flight path the bot intends, dots = planned flaps
 * Colours are ones the bot's own vision ignores (no green, yellow, orange or white), because the screen
 * capture also records this drawing.
 */
final class DebugOverlay extends View {
    private volatile Pilot.Viz viz;
    private volatile float sx = 1, sy = 1;
    private final Paint bird = stroke(0xFF00FFFF), gap = stroke(0xFFFF0000), gapMiss = stroke(0xFFFF0000),
            corr = stroke(0xFF2878FF), band = new Paint(), path = stroke(0xFFFF00FF), dot = new Paint(), text = new Paint(), bg = new Paint();

    DebugOverlay(Context c) {
        super(c);
        gapMiss.setPathEffect(new DashPathEffect(new float[]{14, 10}, 0));
        band.setColor(0x402878FF); band.setStyle(Paint.Style.FILL);
        dot.setColor(0xFFFF00FF); dot.setStyle(Paint.Style.FILL); dot.setAntiAlias(true);
        text.setColor(Color.WHITE); text.setTextSize(26f); text.setAntiAlias(true);
        bg.setColor(0xAA000000);
    }

    private static Paint stroke(int color) {
        Paint p = new Paint(); p.setColor(color); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3f); p.setAntiAlias(true);
        return p;
    }

    void set(Pilot.Viz v, float scaleX, float scaleY) { viz = v; sx = scaleX; sy = scaleY; postInvalidate(); }

    @Override
    protected void onDraw(Canvas c) {
        Pilot.Viz v = viz;
        if (v == null) return;
        float sx = this.sx, sy = this.sy;
        // predicted corridor (blue) with its uncertainty band
        for (int i = 0; i + 7 < v.corridor.length; i += 4) {
            float x0 = v.corridor[i] * sx, x1 = v.corridor[i + 4] * sx, s = v.corridor[i + 3] * sy;
            if (s > 1) { c.drawRect(x0, v.corridor[i + 1] * sy - s, x1, v.corridor[i + 1] * sy + s, band); c.drawRect(x0, v.corridor[i + 2] * sy - s, x1, v.corridor[i + 2] * sy + s, band); }
            c.drawLine(x0, v.corridor[i + 1] * sy, x1, v.corridor[i + 5] * sy, corr);
            c.drawLine(x0, v.corridor[i + 2] * sy, x1, v.corridor[i + 6] * sy, corr);
        }
        // detected gap edges (red)
        for (int i = 0; i + 5 < v.gaps.length; i += 6) {
            float x0 = v.gaps[i] * sx, x1 = v.gaps[i + 1] * sx;
            c.drawLine(x0, v.gaps[i + 2] * sy, x1, v.gaps[i + 2] * sy, v.gaps[i + 4] > 0 ? gap : gapMiss);
            c.drawLine(x0, v.gaps[i + 3] * sy, x1, v.gaps[i + 3] * sy, v.gaps[i + 5] > 0 ? gap : gapMiss);
        }
        // planned flight (magenta) and flaps
        for (int i = 0; i + 3 < v.path.length; i += 2) c.drawLine(v.path[i] * sx, v.path[i + 1] * sy, v.path[i + 2] * sx, v.path[i + 3] * sy, path);
        for (int i = 0; i + 1 < v.flaps.length; i += 2) c.drawCircle(v.flaps[i] * sx, v.flaps[i + 1] * sy, 7f, dot);
        // bird box (cyan), drawn well outside the white ring the bird finder looks at
        if (v.bird) { float r = v.birdR * 1.6f; c.drawRect((v.birdX - r) * sx, (v.birdY - r) * sy, (v.birdX + r) * sx, (v.birdY + r) * sy, bird); }
        if (!v.text.isEmpty()) {
            float tw = text.measureText(v.text), x = getWidth() - tw - 16, y = getHeight() * 0.16f;
            c.drawRect(x - 8, y - 30, x + tw + 8, y + 10, bg);
            c.drawText(v.text, x, y, text);
        }
    }
}
