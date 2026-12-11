package cn.zenoxs.yuisync.core.netease;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 扫码登录轮询状态机：获取 unikey → 每 {@code pollMs} 查询一次 → 状态变化时回调；成功 / 过期 / 失败即终止。
 * 所有网络请求都在传入的后台调度器上执行。
 */
public final class QrLoginFlow {
    public interface Listener {
        void onStatus(QrStatus status, QrLogin login, NeteaseAccount account, String error);
    }

    private final NeteaseClient client;
    private final ScheduledExecutorService executor;
    private final long pollMs;
    private final Listener listener;
    private volatile QrStatus status;
    private volatile ScheduledFuture<?> task;
    private volatile boolean cancelled;
    private QrLogin login;

    public QrLoginFlow(NeteaseClient client, ScheduledExecutorService executor, long pollMs, Listener listener) {
        this.client = client;
        this.executor = executor;
        this.pollMs = pollMs;
        this.listener = listener;
    }

    public QrStatus status() {
        return status;
    }

    /** 获取二维码并开始轮询；完成时返回二维码（之后状态通过监听器推送）。 */
    public CompletableFuture<QrLogin> start() {
        CompletableFuture<QrLogin> f = new CompletableFuture<>();
        executor.execute(() -> {
            try {
                login = client.createQrLogin();
                f.complete(login);
                emit(QrStatus.WAITING_SCAN, null, null);
                synchronized (this) {
                    // 二维码请求期间已被取消：不再挂轮询任务（避免反复开关弹窗累积空转任务）。
                    if (!cancelled) task = executor.scheduleWithFixedDelay(this::poll, pollMs, pollMs, TimeUnit.MILLISECONDS);
                }
            } catch (Exception e) {
                f.completeExceptionally(e);
            }
        });
        return f;
    }

    private void poll() {
        if (cancelled) return;
        try {
            QrStatus s = client.checkQrLogin(login.unikey());
            NeteaseAccount account = null;
            if (s == QrStatus.SUCCESS) account = client.account().orElse(null);
            emit(s, account, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            emit(QrStatus.FAILED, null, e.getMessage());
        }
    }

    private synchronized void emit(QrStatus s, NeteaseAccount account, String error) {
        if (cancelled || s == status) return;
        status = s;
        if (s.terminal()) stopTask();
        listener.onStatus(s, login, account, error);
    }

    private void stopTask() {
        ScheduledFuture<?> t = task;
        if (t != null) t.cancel(false);
    }

    public synchronized void cancel() {
        cancelled = true;
        stopTask();
    }
}
