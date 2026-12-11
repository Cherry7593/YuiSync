package cn.zenoxs.yuisync.core.ui;

import cn.zenoxs.yuisync.core.netease.QrMatrix;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;

/**
 * 后台线程的图片处理：JPEG / PNG 解码（JDK ImageIO）、居中裁成正方形并缩放到显示尺寸；二维码矩阵转黑白位图。
 * 刻意不用 {@code Graphics2D}（避免在 macOS 上初始化 AWT 图形环境），缩放用纯 Java 面积平均。
 */
public final class Images {
    /** 单边上限，防止异常大图占满内存。 */
    private static final int MAX_SOURCE_EDGE = 4096;

    private Images() {
    }

    public static ArgbImage decodeSquare(Path file, int size) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return decodeSquare(in, size);
        }
    }

    public static ArgbImage decodeSquare(byte[] data, int size) throws IOException {
        return decodeSquare(new ByteArrayInputStream(data), size);
    }

    /**
     * 先只读图片头拿到尺寸并校验（防止小文件解压出超大位图耗尽内存），再解码；大图按整数倍隔行采样后再缩放。
     */
    public static ArgbImage decodeSquare(InputStream in, int size) throws IOException {
        try (ImageInputStream iis = ImageIO.createImageInputStream(in)) {
            if (iis == null) throw new IOException("不支持的图片格式");
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) throw new IOException("不支持的图片格式");
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || w > MAX_SOURCE_EDGE || h > MAX_SOURCE_EDGE) throw new IOException("图片尺寸异常");
                ImageReadParam param = reader.getDefaultReadParam();
                int sub = Math.max(1, Math.min(w, h) / Math.max(1, size * 2));
                if (sub > 1) param.setSourceSubsampling(sub, sub, 0, 0);
                BufferedImage img = reader.read(0, param);
                int iw = img.getWidth();
                int ih = img.getHeight();
                int side = Math.min(iw, ih);
                int[] src = img.getRGB((iw - side) / 2, (ih - side) / 2, side, side, null, 0, side);
                return scaleSquare(src, side, size);
            } finally {
                reader.dispose();
            }
        }
    }

    /** 面积平均缩放（放大时为最近邻），输出不透明。 */
    static ArgbImage scaleSquare(int[] src, int side, int size) {
        int n = Math.max(1, size);
        int[] out = new int[n * n];
        for (int oy = 0; oy < n; oy++) {
            int y0 = oy * side / n;
            int y1 = Math.max(y0 + 1, (oy + 1) * side / n);
            for (int ox = 0; ox < n; ox++) {
                int x0 = ox * side / n;
                int x1 = Math.max(x0 + 1, (ox + 1) * side / n);
                long r = 0;
                long g = 0;
                long b = 0;
                int count = 0;
                for (int y = y0; y < y1; y++) {
                    for (int x = x0; x < x1; x++) {
                        int p = src[y * side + x];
                        r += (p >> 16) & 0xFF;
                        g += (p >> 8) & 0xFF;
                        b += p & 0xFF;
                        count++;
                    }
                }
                out[oy * n + ox] = 0xFF000000 | (int) (r / count) << 16 | (int) (g / count) << 8 | (int) (b / count);
            }
        }
        return new ArgbImage(n, n, out);
    }

    /**
     * 高对比度黑白二维码位图：每个模块 {@code scale}×{@code scale} 像素，四周 {@code quiet} 模块白色静区。
     * 预先放大到整数倍，显存采样无论线性还是最近邻都保持清晰边缘。
     */
    public static ArgbImage qr(QrMatrix m, int quiet, int scale) {
        int modules = m.size() + 2 * quiet;
        int side = modules * scale;
        int[] px = new int[side * side];
        for (int y = 0; y < side; y++) {
            int my = y / scale - quiet;
            for (int x = 0; x < side; x++) {
                px[y * side + x] = m.dark(x / scale - quiet, my) ? 0xFF000000 : 0xFFFFFFFF;
            }
        }
        return new ArgbImage(side, side, px);
    }
}
