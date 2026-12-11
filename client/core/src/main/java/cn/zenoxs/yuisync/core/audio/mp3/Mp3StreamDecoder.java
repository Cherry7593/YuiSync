package cn.zenoxs.yuisync.core.audio.mp3;

import cn.zenoxs.yuisync.core.audio.AudioStreamDecoder;
import cn.zenoxs.yuisync.core.audio.PcmFormat;
import fr.delthas.javamp3.Sound;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;

/**
 * 纯 Java MP3 流式解码（底层解码器：MIT 许可的 {@code fr.delthas:javamp3}，零原生库）。
 * <p>
 * 由 {@link Mp3FrameReader} 逐帧喂给解码器，保证：
 * <ul>
 *   <li>ID3 / Xing 等非音频数据不会进入解码器；</li>
 *   <li>Seek 时按位库回溯量自适应地从目标帧之前若干帧开始解码并丢弃预滚输出，以重建 Layer III bit reservoir；
 *       位库不足的帧把 {@code main_data_begin} 修正为现有水位，避免原解码器越界并让位库尽快恢复；</li>
 *   <li>位置按「帧序号 × 1152 + 帧内采样」精确换算；只有读到真正的流结尾才返回 EOF。</li>
 * </ul>
 */
public final class Mp3StreamDecoder implements AudioStreamDecoder {
    /** Layer III main_data_begin 最大回溯字节数。 */
    static final int MAX_RESERVOIR = 511;
    static final int OVERLAP_FRAMES = 2;
    /** 顺序跳帧时最多保留的历史帧（足够覆盖 32kbps 下的位库回溯）。 */
    static final int RING_FRAMES = 24;

    private final Mp3FrameReader reader;
    private final PcmFormat format;
    private final long totalFrames;
    private Sound sound;
    private long position;
    private boolean eof;

    private Mp3StreamDecoder(Mp3FrameReader reader, long startMs) throws IOException {
        this.reader = reader;
        Mp3FrameReader.PcmShape shape = reader.shape();
        this.format = new PcmFormat(shape.sampleRate(), shape.channels());
        Mp3Probe p = reader.probe();
        this.totalFrames = p.totalFrames() > 0 ? p.totalFrames() * Mp3Header.SAMPLES_PER_FRAME : -1;
        long target = format.msToFrames(Math.max(0, startMs));
        long targetMp3Frame = target / Mp3Header.SAMPLES_PER_FRAME;
        // 不解码地跳到目标帧，同时保留最近若干帧用于重建 bit reservoir。
        ArrayDeque<Mp3FrameReader.Frame> ring = new ArrayDeque<>();
        while (reader.nextIndex() < targetMp3Frame) {
            Mp3FrameReader.Frame f = reader.next();
            if (f == null) break;
            ring.addLast(f);
            if (ring.size() > RING_FRAMES) ring.removeFirst();
        }
        ArrayDeque<Mp3FrameReader.Frame> preroll = choosePreroll(ring);
        FrameFeeder feeder = new FrameFeeder(reader, preroll);
        position = (preroll.isEmpty() ? reader.nextIndex() : preroll.peekFirst().index()) * Mp3Header.SAMPLES_PER_FRAME;
        if (!feeder.load()) {
            // 流里已没有音频帧（例如 Seek 到结尾）。
            eof = true;
            return;
        }
        try {
            sound = new Sound(feeder);
        } catch (RuntimeException e) {
            throw new IOException("MP3 解码失败", e);
        }
        if (target > position) skipFrames(target - position);
    }

    /**
     * 预滚帧选择：从目标帧往前累计 main data，直到覆盖最大位库回溯（511 字节），再多取
     * {@value #OVERLAP_FRAMES} 帧让 IMDCT 重叠与合成滤波器状态收敛。
     */
    private static ArrayDeque<Mp3FrameReader.Frame> choosePreroll(ArrayDeque<Mp3FrameReader.Frame> ring) {
        ArrayDeque<Mp3FrameReader.Frame> out = new ArrayDeque<>();
        int acc = 0;
        int extra = -1;
        var it = ring.descendingIterator();
        while (it.hasNext()) {
            Mp3FrameReader.Frame f = it.next();
            out.addFirst(f);
            if (extra >= 0) {
                if (++extra >= OVERLAP_FRAMES) break;
                continue;
            }
            acc += f.header().decoderMainDataBytes();
            if (acc >= MAX_RESERVOIR) extra = 0;
        }
        return out;
    }

    /** 从文件 / 流开头解码并定位到 {@code startMs}。 */
    public static Mp3StreamDecoder fromStart(InputStream in, long startMs) throws IOException {
        Mp3FrameReader r = Mp3FrameReader.fromStart(in);
        try {
            return new Mp3StreamDecoder(r, startMs);
        } catch (IOException | RuntimeException e) {
            r.close();
            throw e;
        }
    }

    /** 从 Range 响应（自 {@code byteOffset} 起的字节流）解码并定位到 {@code startMs}。 */
    public static Mp3StreamDecoder fromOffset(InputStream in, long byteOffset, Mp3Probe probe, long startMs) throws IOException {
        Mp3FrameReader r = Mp3FrameReader.fromOffset(in, byteOffset, probe);
        try {
            return new Mp3StreamDecoder(r, startMs);
        } catch (IOException | RuntimeException e) {
            r.close();
            throw e;
        }
    }

    @Override
    public PcmFormat format() {
        return format;
    }

    @Override
    public long positionFrames() {
        return position;
    }

    @Override
    public long totalFrames() {
        return totalFrames;
    }

    @Override
    public int read(byte[] buf, int off, int len) throws IOException {
        if (eof) return -1;
        int fb = format.frameBytes();
        int want = len - len % fb;
        if (want <= 0) return 0;
        int n;
        try {
            n = sound.read(buf, off, want);
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("MP3 数据损坏，无法解码", e);
        }
        if (n < 0) {
            eof = true;
            return -1;
        }
        int partial = n % fb;
        if (partial != 0) {
            int rest = fb - partial;
            int got = readFully(buf, off + n, rest);
            n += got;
            if (got < rest) n -= n % fb;
        }
        position += n / fb;
        return n;
    }

    private int readFully(byte[] b, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int r;
            try {
                r = sound.read(b, off + total, len - total);
            } catch (RuntimeException e) {
                throw new IOException("MP3 数据损坏，无法解码", e);
            }
            if (r < 0) break;
            total += r;
        }
        return total;
    }

    @Override
    public long skipFrames(long frames) throws IOException {
        long left = frames;
        byte[] tmp = new byte[8192];
        while (left > 0) {
            int want = (int) Math.min(tmp.length / format.frameBytes(), left) * format.frameBytes();
            int n = read(tmp, 0, want);
            if (n < 0) break;
            left -= n / format.frameBytes();
        }
        return frames - left;
    }

    @Override
    public void close() {
        reader.close();
    }

    /**
     * 把帧逐个喂给 JavaMP3。跟踪解码器内部的 bit reservoir 水位，位库不足时把 main_data_begin 改为现有水位
     * 。
     */
    private static final class FrameFeeder extends InputStream {
        private final Mp3FrameReader reader;
        private final ArrayDeque<Mp3FrameReader.Frame> pending;
        private byte[] cur;
        private int pos;
        private int reservoirTop;
        private boolean end;

        FrameFeeder(Mp3FrameReader reader, ArrayDeque<Mp3FrameReader.Frame> pending) {
            this.reader = reader;
            this.pending = pending;
        }

        private boolean load() throws IOException {
            if (end) return false;
            Mp3FrameReader.Frame f = pending.isEmpty() ? reader.next() : pending.pollFirst();
            if (f == null) {
                end = true;
                return false;
            }
            Mp3Header h = f.header();
            byte[] b = f.bytes();
            int so = h.sideInfoOffset();
            int mdb = ((b[so] & 0xFF) << 1) | ((b[so + 1] & 0xFF) >>> 7);
            if (mdb > reservoirTop) {
                // 位库不足（Seek 后的预滚帧）：改为引用全部现有位库，让解码器保留并继续累积真实数据，
                // 几帧后即可满足后续帧的真实 main_data_begin（最大 511）。这些帧的输出会被丢弃。
                int patched = Math.min(reservoirTop, 511);
                b[so] = (byte) (patched >>> 1);
                b[so + 1] = (byte) ((b[so + 1] & 0x7F) | ((patched & 1) << 7));
                mdb = patched;
            }
            reservoirTop = mdb + h.decoderMainDataBytes();
            cur = b;
            pos = 0;
            return true;
        }

        @Override
        public int read() throws IOException {
            if ((cur == null || pos >= cur.length) && !load()) return -1;
            return cur[pos++] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if ((cur == null || pos >= cur.length) && !load()) return -1;
            int n = Math.min(len, cur.length - pos);
            System.arraycopy(cur, pos, b, off, n);
            pos += n;
            return n;
        }
    }
}
