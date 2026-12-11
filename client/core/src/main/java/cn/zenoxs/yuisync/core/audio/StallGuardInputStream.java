package cn.zenoxs.yuisync.core.audio;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 网络读取卡死保护：{@code java.net.http} 的流式响应体没有读超时，服务端发一半就不动时读取会永久阻塞音频线程。
 * 单次读取超过 {@code timeoutMs} 时，看门狗中断正在读的线程，读取以 {@link InterruptedIOException} 失败。
 * <p>
 * 只在「正在读」期间（同一把锁保护）才会发出中断，读取返回后立即清除残留中断标记，保证不会误伤调用线程的后续逻辑。
 */
final class StallGuardInputStream extends FilterInputStream {
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "yuisync-stall-watchdog");
        t.setDaemon(true);
        return t;
    });

    private final long timeoutNanos;
    private final Object lock = new Object();
    private final ScheduledFuture<?> task;
    private Thread reader;
    private long readStart;
    private boolean timedOut;

    StallGuardInputStream(InputStream in, long timeoutMs) {
        super(in);
        this.timeoutNanos = timeoutMs * 1_000_000;
        long period = Math.max(50, Math.min(1000, timeoutMs / 4));
        this.task = WATCHDOG.scheduleAtFixedRate(this::check, period, period, TimeUnit.MILLISECONDS);
    }

    private void check() {
        synchronized (lock) {
            if (reader != null && !timedOut && System.nanoTime() - readStart > timeoutNanos) {
                timedOut = true;
                reader.interrupt();
            }
        }
    }

    private void begin() throws IOException {
        synchronized (lock) {
            if (timedOut) throw new InterruptedIOException("音频网络流读取超时");
            reader = Thread.currentThread();
            readStart = System.nanoTime();
        }
    }

    private void end() throws IOException {
        boolean expired;
        synchronized (lock) {
            reader = null;
            expired = timedOut;
        }
        if (expired) {
            Thread.interrupted(); // 清除看门狗发出的中断，不外泄给调用线程
            throw new InterruptedIOException("音频网络流读取超时");
        }
    }

    @Override
    public int read() throws IOException {
        begin();
        try {
            return super.read();
        } finally {
            end();
        }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        begin();
        try {
            return super.read(b, off, len);
        } finally {
            end();
        }
    }

    @Override
    public long skip(long n) throws IOException {
        begin();
        try {
            return super.skip(n);
        } finally {
            end();
        }
    }

    @Override
    public void close() throws IOException {
        task.cancel(false);
        super.close();
    }
}
