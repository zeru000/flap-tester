package com.flaptester.bot;
import java.awt.*; import java.awt.image.*; import javax.imageio.ImageIO; import java.io.File;
public class T {
  public static void main(String[] a) throws Exception {
    for (String f : a) {
      BufferedImage src = ImageIO.read(new File(f));
      int w = 360, h = Math.round(src.getHeight() * 360f / src.getWidth());
      BufferedImage s = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
      Graphics2D g = s.createGraphics();
      g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
      g.drawImage(src.getScaledInstance(w, h, Image.SCALE_AREA_AVERAGING), 0, 0, null); g.dispose();
      int[] px = s.getRGB(0, 0, w, h, null, 0, w);
      Vision v = new Vision(); Vision.RING_ONLY = Boolean.getBoolean("ring");
      Vision.Result r = v.analyze(px, w, h, null, -1, -1);
      System.out.printf("%s h=%d pb=%.0f bright=%.0f bird=%b (%.3f,%.3f r=%.3f) btn=%.0f%n", f.substring(f.length()-12), h, r.playBottom, r.brightness, r.birdFound, r.bx/w, r.by/h, r.br/w, r.btnY);
      for (Vision.Obstacle o : r.obstacles) System.out.printf("   obs x %.2f-%.2f  gap %.3f-%.3f (of h) top=%b bot=%b gold=%b%n", o.x0/w, o.x1/w, o.gapTop/h, o.gapBottom/h, o.hasTop, o.hasBottom, o.golden);
      for (Vision.Pickup p : r.pickups) System.out.printf("   pickup %.2f,%.2f r=%.3f%n", p.x/w, p.y/h, p.r/w);
    }
  }
}
