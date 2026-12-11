package cn.zenoxs.yuisync.core.ui;

/** 后台线程解码好的位图（行优先 ARGB），渲染线程据此创建 NativeImage 上传显存。 */
public record ArgbImage(int width, int height, int[] argb) {
    public ArgbImage {
        if (width <= 0 || height <= 0 || argb.length != width * height) {
            throw new IllegalArgumentException("位图尺寸与像素数不符");
        }
    }

    public int pixel(int x, int y) {
        return argb[y * width + x];
    }
}
