package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.netease.CoverCache;
import cn.zenoxs.yuisync.core.ui.ArgbImage;
import cn.zenoxs.yuisync.core.ui.AsyncTextureCache;
import cn.zenoxs.yuisync.core.ui.CoverHosts;
import cn.zenoxs.yuisync.core.ui.Images;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import java.io.UncheckedIOException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;

/**
 * 界面动态纹理：专辑封面（后台下载 + 解码，渲染线程上传，LRU 上限 32 张）与扫码二维码。
 * 淘汰 / 替换 / 关闭时立即从 {@code TextureManager} 释放显存。除构造外只在渲染线程使用。
 */
public final class UiTextures implements AutoCloseable {
    public static final int MAX_COVERS = 32;

    /** 已上传的纹理及其像素尺寸。 */
    public record Tex(Identifier id, int width, int height) {
    }

    private final AsyncTextureCache<Tex> covers;
    private Tex qr;
    private int seq;

    public UiTextures(CoverCache coverCache, ExecutorService imagePool, int px) {
        AsyncTextureCache.Uploader<Tex> uploader = new AsyncTextureCache.Uploader<>() {
            @Override
            public Tex upload(String key, ArgbImage image) {
                return UiTextures.this.upload("cover", image);
            }

            @Override
            public void release(String key, Tex handle) {
                UiTextures.release(handle);
            }
        };
        this.covers = new AsyncTextureCache<>(MAX_COVERS, 4, 30_000,
                url -> coverCache.fetchAsync(url, px).thenApplyAsync(path -> {
                    try {
                        return Images.decodeSquare(path, px);
                    } catch (java.io.IOException e) {
                        throw new CompletionException(new UncheckedIOException(e));
                    }
                }, imagePool),
                r -> Minecraft.getInstance().execute(r), uploader, System::currentTimeMillis);
    }

    /** 渲染线程：创建 NativeImage → DynamicTexture 并注册。 */
    private Tex upload(String kind, ArgbImage img) {
        NativeImage ni = new NativeImage(img.width(), img.height(), false);
        DynamicTexture tex = null;
        try {
            for (int y = 0; y < img.height(); y++) {
                for (int x = 0; x < img.width(); x++) ni.setPixel(x, y, img.pixel(x, y));
            }
            Identifier id = Identifier.fromNamespaceAndPath("yuisync", "dynamic/" + kind + "_" + (++seq));
            tex = new DynamicTexture(() -> "yuisync " + kind, ni);
            Minecraft.getInstance().getTextureManager().register(id, tex);
            return new Tex(id, img.width(), img.height());
        } catch (RuntimeException e) {
            // 注册成功前失败：本方法仍持有图像 / 纹理，必须自己释放，避免显存与本地内存泄漏。
            if (tex != null) tex.close();
            else ni.close();
            throw e;
        }
    }

    private static void release(Tex t) {
        if (t != null) Minecraft.getInstance().getTextureManager().release(t.id());
    }

    /** 封面纹理（未就绪返回 null 并在后台加载）。 */
    public Tex cover(String url) {
        if (!CoverHosts.allowed(url)) return null;
        return covers.get(url);
    }

    public Tex qr() {
        return qr;
    }

    public void setQr(ArgbImage img) {
        clearQr();
        try {
            qr = upload("qr", img);
        } catch (RuntimeException e) {
            qr = null;
        }
    }

    public void clearQr() {
        release(qr);
        qr = null;
    }

    public int coverCount() {
        return covers.size();
    }

    @Override
    public void close() {
        clearQr();
        covers.close();
    }
}
