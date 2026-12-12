import java.awt.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/**
 * Builds the adaptive-icon foreground and a three-shape preview from the
 * selected 1080px artwork. Run with: java tools/IconBuilder.java
 */
public class IconBuilder {
    private static final File SRC = new File("design/icon-source.png");
    private static final File FG_SRC = new File("design/icon-foreground.png");
    private static final File OUT_FG = new File(
        "app/src/main/res/drawable-nodpi/ic_launcher_bird.png");
    private static final File OUT_PREVIEW = new File("design/icon-adaptive-preview.png");

    private static final int LAYER = 432;
    private static final int CONTENT = 260;

    public static void main(String[] args) throws Exception {
        BufferedImage src = ImageIO.read(SRC);
        BufferedImage fgSrc = ImageIO.read(FG_SRC);
        System.out.println("source=" + src.getWidth() + "x" + src.getHeight());
        System.out.println("foreground=" + fgSrc.getWidth() + "x" + fgSrc.getHeight());
        System.out.println("bg_center_top=" + hex(src.getRGB(540, 80)));
        System.out.println("bg_left=" + hex(src.getRGB(90, 540)));
        System.out.println("fg_corner_alpha=" + ((fgSrc.getRGB(5, 5) >>> 24) & 0xff));

        Rectangle box = alphaBounds(fgSrc);
        System.out.println("fg_alpha_bounds=" + box.x + "," + box.y + " "
            + box.width + "x" + box.height);

        BufferedImage layer = new BufferedImage(LAYER, LAYER, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = layer.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
            RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING,
            RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
            RenderingHints.VALUE_ANTIALIAS_ON);

        double scale = Math.min((double) CONTENT / box.width, (double) CONTENT / box.height);
        int drawW = (int) Math.round(box.width * scale);
        int drawH = (int) Math.round(box.height * scale);
        int drawX = (LAYER - drawW) / 2;
        int drawY = (LAYER - drawH) / 2;
        g.drawImage(fgSrc, drawX, drawY, drawX + drawW, drawY + drawH,
            box.x, box.y, box.x + box.width, box.y + box.height, null);
        g.dispose();

        OUT_FG.getParentFile().mkdirs();
        ImageIO.write(layer, "png", OUT_FG);
        System.out.println("wrote " + OUT_FG.getPath());

        writePreview(layer, new Color(0x262239), OUT_PREVIEW);
        System.out.println("wrote " + OUT_PREVIEW.getPath());
    }

    private static Rectangle alphaBounds(BufferedImage image) {
        int minX = image.getWidth();
        int minY = image.getHeight();
        int maxX = -1;
        int maxY = -1;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if (((image.getRGB(x, y) >>> 24) & 0xff) > 8) {
                    minX = Math.min(minX, x);
                    minY = Math.min(minY, y);
                    maxX = Math.max(maxX, x);
                    maxY = Math.max(maxY, y);
                }
            }
        }
        if (maxX < minX || maxY < minY) {
            return new Rectangle(0, 0, image.getWidth(), image.getHeight());
        }
        return new Rectangle(minX, minY, maxX - minX + 1, maxY - minY + 1);
    }

    private static String hex(int argb) {
        return String.format("#%06X alpha=%d", argb & 0xffffff, (argb >>> 24) & 0xff);
    }

    private static void writePreview(BufferedImage layer, Color background, File out)
            throws Exception {
        int tile = 300;
        int gap = 36;
        int pad = 36;
        BufferedImage preview = new BufferedImage(
            pad * 2 + tile * 3 + gap * 2, pad * 2 + tile,
            BufferedImage.TYPE_INT_RGB);
        Graphics2D g = preview.createGraphics();
        g.setColor(new Color(0xF3F4F6));
        g.fillRect(0, 0, preview.getWidth(), preview.getHeight());
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
            RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
            RenderingHints.VALUE_INTERPOLATION_BICUBIC);

        for (int i = 0; i < 3; i++) {
            BufferedImage composed = new BufferedImage(LAYER, LAYER, BufferedImage.TYPE_INT_ARGB);
            Graphics2D cg = composed.createGraphics();
            cg.setColor(background);
            cg.fillRect(0, 0, LAYER, LAYER);
            cg.drawImage(layer, 0, 0, null);
            cg.dispose();

            BufferedImage masked = new BufferedImage(LAYER, LAYER, BufferedImage.TYPE_INT_ARGB);
            Graphics2D mg = masked.createGraphics();
            mg.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                RenderingHints.VALUE_ANTIALIAS_ON);
            Shape shape = switch (i) {
                case 0 -> new Ellipse2D.Float(0, 0, LAYER, LAYER);
                case 1 -> new RoundRectangle2D.Float(0, 0, LAYER, LAYER, 118, 118);
                default -> new RoundRectangle2D.Float(0, 0, LAYER, LAYER, 210, 210);
            };
            mg.setClip(shape);
            mg.drawImage(composed, 0, 0, null);
            mg.dispose();

            int x = pad + i * (tile + gap);
            g.drawImage(masked, x, pad, tile, tile, null);
        }
        g.dispose();
        ImageIO.write(preview, "png", out);
    }
}
