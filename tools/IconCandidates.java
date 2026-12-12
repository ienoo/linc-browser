import java.awt.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/**
 * 灵雀浏览器 · 应用图标改色（v2）
 *
 * 不复用新画的矢量（形状会崩），直接在已调好的翠鸟前景图上做色层重映射：
 *   现状  深紫黑底 #262239 + 原彩鸟
 *   A     青绿底 + 白色剪影（按原图亮度调制 alpha，嘴巴眼睛仍可辨）
 *   B     浅米白底 + 原彩鸟，仅把近黑的嘴/眼提亮成深青
 *   C     白底 + 深青单色（去黑，最安静）
 *
 * 运行：java tools/IconCandidates.java
 */
public class IconCandidates {

    private static final File SRC = new File("design/icon-out/archive/ic_launcher_bird.png.bak");
    private static final File DIR = new File("design/icon-out");
    private static final int OUT = 512;
    private static final int CONTENT = 300;   // 108 viewport 里的内容边长，安全区 72dp 内留边

    private static final Color TEAL      = new Color(0x12, 0xB8, 0xA6);
    private static final Color TEAL_DEEP = new Color(0x0B, 0x5C, 0x55);
    private static final Color INK       = new Color(0x10, 0x85, 0x7A);
    private static final Color PAPER     = new Color(0xF2, 0xF6, 0xF5);
    private static final Color MINT_BG   = new Color(0xE6, 0xF5, 0xF1);
    private static final Color NIGHT     = new Color(0x26, 0x22, 0x39);
    /** 橙腹让出后补的胸口浅青（比米白底更青一档，否则鸟的下缘会糊进背景） */
    private static final Color FILL_TEAL = new Color(0x18, 0xA3, 0x92);

    public static void main(String[] args) throws Exception {
        DIR.mkdirs();
        BufferedImage src = ImageIO.read(SRC);
        Rectangle box = alphaBounds(src);
        System.out.println("src=" + src.getWidth() + "x" + src.getHeight() + " bounds=" + box);

        BufferedImage current = compose(src, box, NIGHT, Style.RAW);
        BufferedImage a = compose(src, box, TEAL, Style.WHITE);
        BufferedImage b = compose(src, box, PAPER, Style.WARM);
        BufferedImage b2 = compose(src, box, MINT_BG, Style.WARM);

        ImageIO.write(current, "png", new File(DIR, "0-current.png"));
        ImageIO.write(a, "png", new File(DIR, "A-teal-white.png"));
        ImageIO.write(b, "png", new File(DIR, "B-paper-warm.png"));
        ImageIO.write(b2, "png", new File(DIR, "B2-mint-warm.png"));
        ImageIO.write(sheet(current, a, b, b2), "png", new File(DIR, "candidates.png"));
        ImageIO.write(desktop(current, a, b, b2), "png", new File(DIR, "desktop.png"));

        BufferedImage o85 = compose(src, box, PAPER, Style.WARM, 112);
        BufferedImage o70 = compose(src, box, PAPER, Style.WARM, 126);
        BufferedImage o58 = compose(src, box, PAPER, Style.WARM, 140);
        ImageIO.write(o85, "png", new File(DIR, "B-orange-85.png"));
        ImageIO.write(o70, "png", new File(DIR, "B-orange-70.png"));
        ImageIO.write(o58, "png", new File(DIR, "B-orange-60.png"));
        ImageIO.write(desktop(new String[]{"as-is", "112", "126", "140"}, b, o85, o70, o58),
            "png", new File(DIR, "desktop-orange.png"));
        ImageIO.write(zoom(o70, 1000), "png", new File(DIR, "check-big.png"));

        // 最终资源：前景层（透明底）+ monochrome 剪影，半径 126 为选定档
        BufferedImage fg = compose(src, box, null, Style.WARM, 126);
        ImageIO.write(fg, "png", new File(DIR, "fg.png"));
        BufferedImage mono = new BufferedImage(OUT, OUT, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < OUT; y++) {
            for (int x = 0; x < OUT; x++) {
                int al = (fg.getRGB(x, y) >>> 24) & 0xff;
                mono.setRGB(x, y, rgba(255, 255, 255, al));
            }
        }
        ImageIO.write(mono, "png", new File(DIR, "mono.png"));
        ImageIO.write(masked(current, o70), "png", new File(DIR, "final-preview.png"));
        System.out.println("done");
    }

    /** 最终预览：旧版 vs 新版，圆 / 圆角 / 方形 / 三个小尺寸 */
    private static BufferedImage masked(BufferedImage oldIcon, BufferedImage newIcon) {
        int big = 150, gap = 18, smallY = 268;
        int groupW = big * 3 + gap * 2;
        int w = 40 + groupW + 80 + groupW + 40, h = 400;
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setColor(new Color(0xEEF1F5));
        g.fillRect(0, 0, w, h);

        BufferedImage[] icons = {oldIcon, newIcon};
        String[] tags = {"before", "after"};
        for (int i = 0; i < 2; i++) {
            int x0 = 40 + i * (groupW + 80);
            g.setColor(new Color(0x475569));
            g.setFont(new Font("Segoe UI", Font.PLAIN, 15));
            g.drawString(tags[i], x0, 48);

            for (int m = 0; m < 3; m++) {
                int x = x0 + m * (big + gap);
                Shape mask;
                if (m == 0) {
                    mask = new Ellipse2D.Double(0, 0, big, big);
                } else {
                    double r = m == 1 ? big * 0.24 : big * 0.04;
                    mask = new RoundRectangle2D.Double(0, 0, big, big, r, r);
                }
                BufferedImage tile = new BufferedImage(big, big, BufferedImage.TYPE_INT_ARGB);
                Graphics2D tg = tile.createGraphics();
                tg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                tg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                tg.setClip(mask);
                tg.drawImage(icons[i], 0, 0, big, big, null);
                tg.dispose();
                g.drawImage(tile, x, 70, null);
            }

            int sx = x0;
            int[] small = {72, 48, 32};
            for (int sm : small) {
                BufferedImage t = new BufferedImage(sm, sm, BufferedImage.TYPE_INT_ARGB);
                Graphics2D tg = t.createGraphics();
                tg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                tg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                tg.setClip(new RoundRectangle2D.Double(0, 0, sm, sm, sm * 0.24, sm * 0.24));
                tg.drawImage(icons[i], 0, 0, sm, sm, null);
                tg.dispose();
                g.drawImage(t, sx, smallY, null);
                sx += sm + gap;
            }
        }
        g.dispose();
        return out;
    }

    private static BufferedImage zoom(BufferedImage img, int size) {
        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, size, size);
        g.drawImage(img, 0, 0, size, size, null);
        g.dispose();
        return out;
    }

    private enum Style { RAW, WHITE, WARM, MONO }

    private static BufferedImage compose(BufferedImage src, Rectangle box, Color bg, Style style) {
        return compose(src, box, bg, style, 0);
    }

    /** orangeScale: 橙腹区域相对原尺寸的缩放，1.0 为原样 */
    private static BufferedImage compose(BufferedImage src, Rectangle box, Color bg, Style style, double orangeScale) {
        BufferedImage out = new BufferedImage(OUT, OUT, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        if (bg != null) {
            g.setColor(bg);
            g.fillRect(0, 0, OUT, OUT);
        }

        double scale = (double) CONTENT / Math.max(box.width, box.height);
        int w = (int) Math.round(box.width * scale);
        int h = (int) Math.round(box.height * scale);
        BufferedImage bird = recolor(src.getSubimage(box.x, box.y, box.width, box.height), style);
        if (orangeScale > 1.0) bird = shrinkOrange(bird, orangeScale);
        g.drawImage(bird, (OUT - w) / 2, (OUT - h) / 2, w, h, null);
        g.dispose();
        return out;
    }

    /**
     * 橙腹收缩：从右下方用一块青绿圆压住橙块，圆的边界由 Java2D 抗锯齿绘制，
     * 再按鸟的 alpha 裁切，保证只落在鸟身上。radius 越大，橙色留得越少。
     */
    private static BufferedImage shrinkOrange(BufferedImage img, double radius) {
        int w = img.getWidth(), h = img.getHeight();

        double cx = 214, cy = 262;
        BufferedImage overlay = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D og = overlay.createGraphics();
        og.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        og.setPaint(new RadialGradientPaint(
            new Point2D.Double(cx, cy), (float) radius,
            new float[]{0f, 0.972f, 1f},
            new Color[]{new Color(0x10, 0x9B, 0x8C), new Color(0x10, 0x9B, 0x8C),
                new Color(0x10, 0x9B, 0x8C, 0)}));
        og.fill(new Ellipse2D.Double(cx - radius, cy - radius, radius * 2, radius * 2));
        og.setComposite(AlphaComposite.DstIn);
        og.drawImage(img, 0, 0, null);
        og.dispose();

        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.drawImage(img, 0, 0, null);
        g.drawImage(overlay, 0, 0, null);
        g.dispose();
        return out;
    }

    private static int mix(int from, int to, double t) {
        return clamp((int) Math.round(from + (to - from) * t));
    }

    private static BufferedImage recolor(BufferedImage in, Style style) {
        int w = in.getWidth(), h = in.getHeight();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = in.getRGB(x, y);
                int a = (p >>> 24) & 0xff;
                if (a == 0) continue;
                int r = (p >> 16) & 0xff, gg = (p >> 8) & 0xff, bb = p & 0xff;

                if (style != Style.RAW && a < 250 && a > 64) {
                    // 原图边缘与深底压在一起导出，直接搬到浅底会留一圈暗描边：按已知底色反混合
                    double af = a / 255.0;
                    r = clamp((int) Math.round((r - NIGHT.getRed() * (1 - af)) / af));
                    gg = clamp((int) Math.round((gg - NIGHT.getGreen() * (1 - af)) / af));
                    bb = clamp((int) Math.round((bb - NIGHT.getBlue() * (1 - af)) / af));
                }
                if (style != Style.RAW && a >= 96) a = 255;   // 胸口半透明像素，浅底会漏底色
                double luma = (0.299 * r + 0.587 * gg + 0.114 * bb) / 255.0;

                int outColor;
                if (style == Style.RAW) {
                    outColor = rgba(r, gg, bb, a);
                } else if (style == Style.WHITE) {
                    int alpha = (int) Math.round(a * (0.55 + 0.45 * luma));
                    outColor = rgba(255, 255, 255, alpha);
                } else if (style == Style.MONO) {
                    double t = Math.round(luma * 6) / 6.0;
                    int rr = (int) (TEAL_DEEP.getRed() + (0xA8 - TEAL_DEEP.getRed()) * t);
                    int g2 = (int) (TEAL_DEEP.getGreen() + (0xE6 - TEAL_DEEP.getGreen()) * t);
                    int b2 = (int) (TEAL_DEEP.getBlue() + (0xDC - TEAL_DEEP.getBlue()) * t);
                    outColor = rgba(rr, g2, b2, a);
                } else {
                    if (luma < 0.34) {
                        r = INK.getRed();
                        gg = INK.getGreen();
                        bb = INK.getBlue();
                    }
                    outColor = rgba(r, gg, bb, a);
                }
                out.setRGB(x, y, outColor);
            }
        }
        return out;
    }

    private static int rgba(int r, int g, int b, int a) {
        return (clamp(a) << 24) | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
    }

    private static int clamp(int v) { return v < 0 ? 0 : Math.min(v, 255); }

    private static Rectangle alphaBounds(BufferedImage img) {
        int minX = img.getWidth(), minY = img.getHeight(), maxX = -1, maxY = -1;
        for (int y = 0; y < img.getHeight(); y++) {
            for (int x = 0; x < img.getWidth(); x++) {
                if (((img.getRGB(x, y) >>> 24) & 0xff) > 8) {
                    if (x < minX) minX = x;
                    if (y < minY) minY = y;
                    if (x > maxX) maxX = x;
                    if (y > maxY) maxY = y;
                }
            }
        }
        return new Rectangle(minX, minY, maxX - minX + 1, maxY - minY + 1);
    }

    /** 模拟手机桌面：浅色壁纸上摆一排图标，看真实观感 */
    private static BufferedImage desktop(BufferedImage... icons) {
        String[] tags = {"current", "A", "B", "B2"};
        return desktop(tags, icons);
    }

    private static BufferedImage desktop(String[] tags, BufferedImage... icons) {
        int w = 820, h = 280, size = 108, gap = 62;
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setPaint(new GradientPaint(0, 0, new Color(0xF6F9FB), 0, h, new Color(0xDCE7F0)));
        g.fillRect(0, 0, w, h);

        int totalW = icons.length * size + (icons.length - 1) * gap;
        int x = (w - totalW) / 2;
        for (int i = 0; i < icons.length; i++) {
            BufferedImage tile = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
            Graphics2D tg = tile.createGraphics();
            tg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            tg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            tg.setClip(new RoundRectangle2D.Double(0, 0, size, size, size * 0.24, size * 0.24));
            tg.drawImage(icons[i], 0, 0, size, size, null);
            tg.dispose();
            g.drawImage(tile, x, 72, null);
            g.setColor(new Color(0x64748B));
            g.setFont(new Font("Segoe UI", Font.PLAIN, 13));
            int tw = g.getFontMetrics().stringWidth(tags[i]);
            g.drawString(tags[i], x + (size - tw) / 2, 72 + size + 24);
            x += size + gap;
        }
        g.dispose();
        return out;
    }

    private static BufferedImage sheet(BufferedImage... rows) {
        int big = 190, cell = 64, gap = 26, pad = 30;
        int rowH = big + 26;
        int w = pad * 2 + big + 40 + cell * 3 + gap * 2;
        int h = pad * 2 + rows.length * rowH;
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setColor(new Color(0xEEF1F5));
        g.fillRect(0, 0, w, h);

        String[] tags = {"00 current", "A teal + white", "B paper + warm", "B2 mint + warm"};
        for (int i = 0; i < rows.length; i++) {
            int y = pad + i * rowH;
            g.drawImage(rows[i], pad, y, big, big, null);
            int x = pad + big + 40;
            int[] sizes = {64, 44, 28};
            for (int s : sizes) {
                BufferedImage small = new BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB);
                Graphics2D sg = small.createGraphics();
                sg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                sg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                sg.setClip(new RoundRectangle2D.Double(0, 0, s, s, s * 0.24, s * 0.24));
                sg.drawImage(rows[i], 0, 0, s, s, null);
                sg.dispose();
                g.drawImage(small, x, y + big - s, null);
                x += s + gap;
            }
            g.setColor(new Color(0x475569));
            g.setFont(new Font("Segoe UI", Font.PLAIN, 14));
            g.drawString(tags[i], pad + big + 40, y + 18);
        }
        g.dispose();
        return out;
    }
}
