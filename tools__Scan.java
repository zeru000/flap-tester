package com.flaptester.bot;
import java.awt.*; import java.awt.image.*; import javax.imageio.ImageIO; import java.io.*; import java.util.*;
/** Runs Vision over video frames. args: frameDir ptsFile step  -> CSV on stdout */
public class Scan { public static void main(String[] a) throws Exception {
  java.util.List<String> pts = new ArrayList<>(); try (BufferedReader r = new BufferedReader(new FileReader(a[1]))) { String l; while ((l = r.readLine()) != null) pts.add(l.trim()); }
  int step = Integer.parseInt(a[2]); Vision v = new Vision(); float lby = -1; int[] prev = null;
  for (int i = 0; i < pts.size(); i += step) {
    File f = new File(a[0], String.format("%06d.png", i + 1)); if (!f.exists()) continue;
    BufferedImage src = ImageIO.read(f); int w = 360, h = Math.round(src.getHeight() * 360f / src.getWidth());
    BufferedImage s = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB); Graphics2D g = s.createGraphics(); g.drawImage(src.getScaledInstance(w, h, Image.SCALE_AREA_AVERAGING), 0, 0, null); g.dispose();
    int[] px = s.getRGB(0, 0, w, h, null, 0, w);
    if (prev != null) { int d = 0; for (int k = 0; k < px.length; k += 7) if (px[k] != prev[k]) d++; if (d < px.length / 7 / 200) continue; } // duplicate frame
    prev = px;
    Vision.Result res = v.analyze(px, w, h, null, -1, lby); if (res.birdFound) lby = res.by;
    StringBuilder sb = new StringBuilder();
    sb.append(String.format(Locale.US, "%s,%d,%d,%.1f,%.1f,%.1f,%.0f,%.0f,%.0f", pts.get(i), i + 1, res.birdFound ? 1 : 0, res.bx, res.by, res.br, res.playBottom, res.btnX, res.btnY));
    for (Vision.Obstacle o : res.obstacles) sb.append(String.format(Locale.US, ",O:%.1f:%.1f:%.1f:%.1f:%d:%d", o.x0, o.x1, o.gapTop, o.gapBottom, o.hasTop ? 1 : 0, o.hasBottom ? 1 : 0));
    for (Vision.Pickup p : res.pickups) sb.append(String.format(Locale.US, ",P:%.1f:%.1f", p.x, p.y));
    System.out.println(sb);
  }
}}
