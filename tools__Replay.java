package com.flaptester.bot;
import java.awt.*; import java.awt.image.*; import javax.imageio.ImageIO; import java.io.*;
/** Feeds real video frames through Vision + Brain. args: frameDir ptsFile fromSec */
public class Replay { public static void main(String[] a) throws Exception {
  java.util.List<String> pts = new java.util.ArrayList<>(); try (BufferedReader r = new BufferedReader(new FileReader(a[1]))) { String l; while ((l = r.readLine()) != null) pts.add(l.trim()); }
  double from = Double.parseDouble(a[2]);
  Vision v = new Vision(); Brain b = new Brain(new Params(), 360, 773, null); float lby = -1; double lastT = -1;
  int taps = 0, restarts = 0;
  for (int i = 0; i < pts.size(); i++) {
    double t = Double.parseDouble(pts.get(i)); if (t < from || t - lastT < 0.033) continue; lastT = t; // ~30 fps like the phone
    BufferedImage src = ImageIO.read(new File(a[0], String.format("%06d.png", i + 1))); int w = 360, h = 773;
    BufferedImage s = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB); Graphics2D g = s.createGraphics(); g.drawImage(src.getScaledInstance(w, h, Image.SCALE_AREA_AVERAGING), 0, 0, null); g.dispose();
    Vision.Result res = v.analyze(s.getRGB(0, 0, w, h, null, 0, w), w, h, null, -1, lby); if (res.birdFound) lby = res.by;
    int act = b.onFrame(res, t, false);
    if (act == Brain.TAP) taps++; if (act == Brain.RESTART) restarts++;
    if (t > 38.9 || act != Brain.NONE) System.out.printf("t=%.2f bird=%b btn=%.0f running=%b act=%s%n", t, res.birdFound, res.btnY, b.running, act == 0 ? "-" : act == 1 ? "TAP" : "RESTART(press Play again)");
  }
}}
