package cn.zenoxs.yuisync.core.ui;

import cn.zenoxs.yuisync.core.netease.QrMatrix;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 后台解码封面（PNG / JPEG → 居中裁方 → 缩放）与二维码位图。 */
class ImagesTest {
    private static byte[] encode(BufferedImage img, String fmt) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, fmt, out);
        return out.toByteArray();
    }

    @Test
    void decodesCenterCropsAndScales() throws Exception {
        // 300×200：左 50 列红、中间 200 列绿、右 50 列蓝 → 居中裁成 200×200 后应全绿。
        BufferedImage img = new BufferedImage(300, 200, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 200; y++) {
            for (int x = 0; x < 300; x++) img.setRGB(x, y, x < 50 ? 0xFF0000 : x >= 250 ? 0x0000FF : 0x00FF00);
        }
        ArgbImage png = Images.decodeSquare(encode(img, "png"), 64);
        assertEquals(64, png.width());
        assertEquals(64, png.height());
        assertEquals(0xFF00FF00, png.pixel(0, 0));
        assertEquals(0xFF00FF00, png.pixel(63, 63));

        ArgbImage jpg = Images.decodeSquare(encode(img, "jpg"), 32);
        int p = jpg.pixel(16, 16);
        assertEquals(0xFF, p >>> 24, "输出不透明");
        assertEquals(true, ((p >> 8) & 0xFF) > 200 && ((p >> 16) & 0xFF) < 60, "JPEG 解码后中心为绿色");
    }

    @Test
    void oversizedDimensionsAreRejectedBeforeDecodingAndLargeImagesAreSubsampled() throws Exception {
        // 文件很小但声明尺寸超限：读图片头即拒绝，不分配完整位图
        BufferedImage wide = new BufferedImage(4097, 1, BufferedImage.TYPE_INT_RGB);
        IOException e = assertThrows(IOException.class, () -> Images.decodeSquare(encode(wide, "png"), 32));
        assertEquals("图片尺寸异常", e.getMessage());
        // 大图隔行采样后仍得到正确颜色
        BufferedImage big = new BufferedImage(2000, 2000, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 2000; y++) for (int x = 0; x < 2000; x++) big.setRGB(x, y, 0x3366CC);
        ArgbImage out = Images.decodeSquare(encode(big, "png"), 64);
        assertEquals(64, out.width());
        assertEquals(0xFF3366CC, out.pixel(10, 10));
    }

    @Test
    void rejectsNonImages() {
        assertThrows(IOException.class, () -> Images.decodeSquare(new byte[]{1, 2, 3, 4}, 32));
    }

    @Test
    void qrBitmapIsHighContrastWithQuietZone() {
        QrMatrix m = QrMatrix.encode("https://music.163.com/login?codekey=test");
        ArgbImage q = Images.qr(m, 2, 4);
        assertEquals((m.size() + 4) * 4, q.width());
        assertEquals(0xFFFFFFFF, q.pixel(0, 0), "静区为白");
        // 左上定位图形外框必为深色模块
        assertEquals(0xFF000000, q.pixel(2 * 4, 2 * 4));
        for (int v : q.argb()) assertEquals(true, v == 0xFF000000 || v == 0xFFFFFFFF, "只有纯黑白");
    }
}
