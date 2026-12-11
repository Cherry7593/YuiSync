package cn.zenoxs.yuisync.core.audio;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.LongConsumer;

/**
 * 音频容器策略：同一条 HTTP 流式 / 缓存链路下，按容器格式创建 {@link AudioStreamDecoder}。
 * 阶段四提供 {@link WavContainer}（测试音频）与 {@link Mp3Container}（网易云主力格式）。
 */
public interface AudioContainer {
    String name();

    /**
     * 从文件开头的字节流顺序解码并定位到 {@code startMs}。
     *
     * @param expectedLength 容器自身声明的完整长度（如 WAV RIFF 长度）回调，用于服务端未给 Content-Length 时校验完整性
     */
    AudioStreamDecoder openSequential(InputStream in, long startMs, LongConsumer expectedLength) throws IOException;

    /**
     * 通过 HTTP Range 从中途开始解码；返回 null 表示该文件无法精确按字节定位，应改用顺序拉流。
     */
    AudioStreamDecoder openRange(RangeFetcher fetcher, ProbeCache cache, long startMs) throws IOException, InterruptedException;

    /** 打开已完整缓存的本地文件。 */
    default AudioStreamDecoder openFile(Path file, long startMs) throws IOException {
        InputStream in = new BufferedInputStream(Files.newInputStream(file), 64 * 1024);
        try {
            return openSequential(in, startMs, x -> {
            });
        } catch (IOException | RuntimeException e) {
            in.close();
            throw e;
        }
    }

    /** 预缓存时从流开头读出容器声明的完整长度（未知返回 -1）。实现可以消费少量头部字节。 */
    default long probeLength(InputStream in) throws IOException {
        return -1;
    }

    /** 按字节区间拉取数据。 */
    interface RangeFetcher {
        /** 读取 [from, from+len) 的字节（文件尾可能更短）。 */
        byte[] bytes(long from, int len) throws IOException, InterruptedException;

        /** 从 {@code from} 开始流式读取到文件尾；服务端忽略 Range 时返回 null。 */
        InputStream streamFrom(long from) throws IOException, InterruptedException;
    }

    /** 每首曲目的头部探测结果缓存（避免重复请求文件头）。 */
    interface ProbeCache {
        Object get();

        void put(Object probe);
    }
}
