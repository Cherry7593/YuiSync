package cn.zenoxs.yuisync.core.netease;

import com.google.zxing.WriterException;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.google.zxing.qrcode.encoder.ByteMatrix;
import com.google.zxing.qrcode.encoder.Encoder;

import java.util.ArrayList;
import java.util.List;

/**
 * 轻量二维码矩阵（不含静区），供 UI 用方块直接绘制。基于 ZXing core（Apache-2.0）编码。
 */
public final class QrMatrix {
    private final int size;
    private final boolean[] dark;

    private QrMatrix(int size, boolean[] dark) {
        this.size = size;
        this.dark = dark;
    }

    public static QrMatrix encode(String text) {
        try {
            ByteMatrix m = Encoder.encode(text, ErrorCorrectionLevel.M).getMatrix();
            int n = m.getWidth();
            boolean[] d = new boolean[n * n];
            for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) d[y * n + x] = m.get(x, y) == 1;
            return new QrMatrix(n, d);
        } catch (WriterException e) {
            throw new IllegalArgumentException("二维码编码失败", e);
        }
    }

    /** 边长（模块数，不含静区）。 */
    public int size() {
        return size;
    }

    public boolean dark(int x, int y) {
        return x >= 0 && y >= 0 && x < size && y < size && dark[y * size + x];
    }

    /** 文本行表示（含 {@code quiet} 模块静区），{@code on} / {@code off} 为深 / 浅模块字符。 */
    public List<String> rows(int quiet, String on, String off) {
        List<String> out = new ArrayList<>();
        for (int y = -quiet; y < size + quiet; y++) {
            StringBuilder sb = new StringBuilder();
            for (int x = -quiet; x < size + quiet; x++) sb.append(dark(x, y) ? on : off);
            out.add(sb.toString());
        }
        return out;
    }
}
