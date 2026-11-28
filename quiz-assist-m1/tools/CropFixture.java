import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.zip.GZIPOutputStream;

/** 裁剪图片区域为 .argb.gz 测试夹具：java CropFixture.java <in> <x> <y> <w> <h> <out.argb.gz> */
public class CropFixture {
    public static void main(String[] args) throws Exception {
        BufferedImage img = ImageIO.read(new File(args[0]));
        int x = Integer.parseInt(args[1]), y = Integer.parseInt(args[2]);
        int w = Integer.parseInt(args[3]), h = Integer.parseInt(args[4]);
        BufferedImage crop = img.getSubimage(x, y, w, h);
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(new FileOutputStream(args[5])))) {
            out.writeBytes("QAF1");
            out.writeInt(crop.getWidth());
            out.writeInt(crop.getHeight());
            for (int j = 0; j < crop.getHeight(); j++)
                for (int i = 0; i < crop.getWidth(); i++)
                    out.writeInt(crop.getRGB(i, j));
        }
        System.out.println("cropped " + crop.getWidth() + "x" + crop.getHeight());
    }
}
