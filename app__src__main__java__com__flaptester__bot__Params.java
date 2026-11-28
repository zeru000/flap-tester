package com.flaptester.bot;

/** Everything the tester has learned. Lives only in this app's own storage. */
final class Params {
    double gFrac = 2.4;       // gravity in screen-heights / s^2 (learned live)
    double apexFrac = 0.11;   // rise after one flap, fraction of screen height (learned live)
    double latency = 0.10;    // seconds from tap decision to visible effect (learned live)
    double latencyBias = 0.0; // extra reaction allowance learned from deaths
    double aimBias = 0.0;     // -1..1, positive = aim lower inside a gap
    double margin = 0.0;      // extra clearance, fraction of bird radius
    double deadband = 0.20;   // bird radii of slack before flapping
    double cooldown = 0.09;   // minimum seconds between flaps
    double coinGreed = 0.7;   // 0..1 how hard to chase emoji
    int attempts = 0;
    double bestScore = 0;

    Params copy() {
        Params p = new Params();
        p.gFrac = gFrac; p.apexFrac = apexFrac; p.latency = latency; p.latencyBias = latencyBias;
        p.aimBias = aimBias; p.margin = margin; p.deadband = deadband; p.cooldown = cooldown;
        p.coinGreed = coinGreed; p.attempts = attempts; p.bestScore = bestScore;
        return p;
    }

    void clamp() {
        gFrac = c(gFrac, 0.3, 12);
        apexFrac = c(apexFrac, 0.02, 0.45);
        latency = c(latency, 0.02, 0.35);
        latencyBias = c(latencyBias, -0.02, 0.04);
        aimBias = c(aimBias, -0.3, 0.3);
        margin = c(margin, -0.1, 0.4);
        deadband = c(deadband, 0.0, 1.0);
        cooldown = c(cooldown, 0.04, 0.35);
        coinGreed = c(coinGreed, 0.0, 1.0);
    }

    private static double c(double v, double lo, double hi) { return v < lo ? lo : (v > hi ? hi : v); }

    String serialize() {
        return gFrac + ";" + apexFrac + ";" + latency + ";" + latencyBias + ";" + aimBias + ";" + margin + ";"
                + deadband + ";" + cooldown + ";" + coinGreed + ";" + attempts + ";" + bestScore;
    }

    static Params parse(String s) {
        Params p = new Params();
        if (s == null) return p;
        try {
            String[] a = s.split(";");
            if (a.length < 11) return p;
            p.gFrac = Double.parseDouble(a[0]); p.apexFrac = Double.parseDouble(a[1]);
            p.latency = Double.parseDouble(a[2]); p.latencyBias = Double.parseDouble(a[3]);
            p.aimBias = Double.parseDouble(a[4]); p.margin = Double.parseDouble(a[5]);
            p.deadband = Double.parseDouble(a[6]); p.cooldown = Double.parseDouble(a[7]);
            p.coinGreed = Double.parseDouble(a[8]); p.attempts = Integer.parseInt(a[9]);
            p.bestScore = Double.parseDouble(a[10]);
            p.clamp();
        } catch (Exception e) {
            return new Params();
        }
        return p;
    }
}
