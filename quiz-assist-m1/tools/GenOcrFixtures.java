import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.awt.image.ConvolveOp;
import java.awt.image.Kernel;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.zip.GZIPOutputStream;

/**
 * OCR 全场景测试夹具生成器（独立工具，JDK 单文件直接运行）：
 *   java tools/GenOcrFixtures.java app/src/test/resources/ocr_fixtures
 *
 * 用 AWT 渲染中文答题页（常规/模糊/倾斜/小字/整页 1080x2400），
 * 输出自定义 .argb.gz 格式（magic QAF1 + w + h + w*h 个 ARGB int），
 * 供 JVM 单测在 android.jar 编译限制下（无 java.desktop）直接读取。
 */
public class GenOcrFixtures {

    static final String[] TEXTS = {
        "单选题",
        "1.在心肺复苏急救中推荐的每次吹气时间为[  ]。",
        "A.小于1秒",
        "B.1-2秒",
        "C.超过2秒",
        "上一题",
        "下一题",
        "提交试卷"
    };
    static final int[] XS = {40, 40, 60, 60, 60, 200, 420, 620};
    static final int[] YS = {120, 200, 300, 380, 460, 600, 600, 600};

    public static void main(String[] args) throws Exception {
        File dir = new File(args.length > 0 ? args[0] : "app/src/test/resources/ocr_fixtures");
        dir.mkdirs();

        write(new File(dir, "normal_800x700.argb.gz"), page(800, 700, 34, 0, false));
        write(new File(dir, "blur_800x700.argb.gz"), page(800, 700, 34, 0, true));
        write(new File(dir, "tilt_900x800.argb.gz"), page(900, 800, 34, 8.0, false));
        write(new File(dir, "small_800x700.argb.gz"), page(800, 700, 22, 0, false));
        write(new File(dir, "full_1080x2400.argb.gz"), pageOffset(1080, 2400, 40, 600));

        // 真机探针用 PNG（同内容）
        File pngDir = new File(dir, "png");
        pngDir.mkdirs();
        javax.imageio.ImageIO.write(page(800, 700, 34, 0, false), "png", new File(pngDir, "normal.png"));
        javax.imageio.ImageIO.write(page(800, 700, 34, 0, true), "png", new File(pngDir, "blur.png"));
        javax.imageio.ImageIO.write(page(900, 800, 34, 8.0, false), "png", new File(pngDir, "tilt.png"));
        javax.imageio.ImageIO.write(page(800, 700, 22, 0, false), "png", new File(pngDir, "small.png"));
        javax.imageio.ImageIO.write(pageOffset(1080, 2400, 40, 600), "png", new File(pngDir, "full.png"));

        for (File f : dir.listFiles()) System.out.println(f.getName() + " = " + f.length() + " bytes");
    }

    static Font cjk(int size) {
        String[] names = {"Microsoft YaHei", "SimSun", "SimHei", "NSimSun", "Noto Sans CJK SC"};
        String found = null;
        for (String n : names) {
            for (String fam : GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()) {
                if (fam.equalsIgnoreCase(n)) { found = n; break; }
            }
            if (found != null) break;
        }
        return new Font(found == null ? Font.SANS_SERIF : found, Font.PLAIN, size);
    }

    static BufferedImage page(int w, int h, int fontSize, double tiltDeg, boolean blur) {
        return render(w, h, fontSize, tiltDeg, blur, 0);
    }

    static BufferedImage pageOffset(int w, int h, int fontSize, int dy) {
        return render(w, h, fontSize, 0, false, dy);
    }

    static BufferedImage render(int w, int h, int fontSize, double tiltDeg, boolean blur, int dy) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        if (tiltDeg != 0) {
            AffineTransform at = new AffineTransform();
            at.rotate(Math.toRadians(tiltDeg), w / 2.0, h / 2.0);
            g.setTransform(at);
        }
        g.setColor(Color.BLACK);
        g.setFont(cjk(fontSize));
        for (int i = 0; i < TEXTS.length; i++) g.drawString(TEXTS[i], XS[i], YS[i] + dy);
        g.dispose();
        if (blur) {
            int size = 5;
            float[] k = new float[size * size];
            java.util.Arrays.fill(k, 1f / (size * size));
            img = new ConvolveOp(new Kernel(size, size, k), ConvolveOp.EDGE_NO_OP, null).filter(img, null);
        }
        return img;
    }

    static void write(File f, BufferedImage img) throws Exception {
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(new FileOutputStream(f)))) {
            out.writeBytes("QAF1");
            out.writeInt(img.getWidth());
            out.writeInt(img.getHeight());
            for (int y = 0; y < img.getHeight(); y++)
                for (int x = 0; x < img.getWidth(); x++)
                    out.writeInt(img.getRGB(x, y));
        }
    }
}
