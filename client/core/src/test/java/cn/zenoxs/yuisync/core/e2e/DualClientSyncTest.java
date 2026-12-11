package cn.zenoxs.yuisync.core.e2e;

import cn.zenoxs.yuisync.core.StatusReport;
import cn.zenoxs.yuisync.core.YuiSyncClient;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.PlaybackTimeline;
import cn.zenoxs.yuisync.core.model.RoomMember;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import cn.zenoxs.yuisync.core.sync.SyncConnection;
import cn.zenoxs.yuisync.core.sync.TimeSource;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.LatencyProxy;
import cn.zenoxs.yuisync.core.testutil.ServerProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实双客户端同步联调：启动真实 {@code server/}（dev-auth + 随机端口），两个独立 {@link YuiSyncClient}
 * （各自独立的 AudioEngine + 无头计时 AudioOutput + 缓存目录）加入同一房间。A 直连；B 的本机时钟故意偏快
 * 4.321 秒，且全部流量（WebSocket + HTTP 音频流）经过单向 40±15ms 的延迟抖动代理，模拟真实网络。经历起播 / 暂停 / 恢复 / Seek / 切歌 / 断线重连，按阶段采集双端真实播放游标。
 */
class DualClientSyncTest {
    // 独立于误差值判定稳态：版本对齐、设备状态就绪，且至少跨过一个漂移检查周期。
    private static final long DRIFT_CHECK_MS = 250;
    private static final int SAMPLE_INTERVAL_MS = 10;
    private static final double B_SKEW_MS = 4321;
    private static final double PROXY_BASE_MS = 40;
    private static final double PROXY_JITTER_MS = 15;

    @TempDir
    Path tmp;

    private YuiSyncClient client(String httpUrl, String name, TimeSource time, List<String> notices) {
        SyncConnection.Options defaults = SyncConnection.Options.defaults();
        return YuiSyncClient.builder()
                .httpUrl(httpUrl)
                .username(name)
                .joinHook(MojangJoinHook.DEV_SKIP)
                .audioOutput(MockAudioOutput::new)
                .cacheDir(tmp.resolve(name))
                .timeSource(time)
                .driftCheckIntervalMs(DRIFT_CHECK_MS)
                .syncOptions(new SyncConnection.Options(defaults.requestTimeout(), defaults.pingIntervalMs(),
                        defaults.coldPings(), 150, new long[]{200, 400, 800}))
                .notices(m -> {
                    notices.add(m);
                    System.out.println("[" + name + " 提示] " + m);
                })
                .build();
    }

    private record Sample(String phase, boolean advancing, boolean steady, double interMs, double errA, double errB,
                          PlaybackStatus status) {
    }

    private record Phase(String label, long previousVersion) {}

    /** 单独采样，控制请求在途时仍记录过渡误差。 */
    private static final class Sampler extends Thread implements AutoCloseable {
        private final YuiSyncClient a;
        private final YuiSyncClient b;
        final List<Sample> samples = new CopyOnWriteArrayList<>();
        private volatile Phase phase = new Phase("init", -1);
        private volatile boolean running = true;
        private long lastVerA = -1;
        private long lastVerB = -1;
        private long verChangeA;
        private long verChangeB;
        private double previousPosA = Double.NaN;
        private double previousPosB = Double.NaN;

        Sampler(YuiSyncClient a, YuiSyncClient b) {
            super("sync-sampler");
            setDaemon(true);
            this.a = a;
            this.b = b;
        }

        void phase(String p) {
            phase = new Phase(p, a.rooms().snapshot().timeline().stateVersion());
            System.out.println("---- 阶段：" + p);
        }

        @Override
        public void run() {
            while (running) {
                Phase current = phase;
                long now = System.nanoTime();
                RoomSnapshot sa = a.rooms().snapshot();
                RoomSnapshot sb = b.rooms().snapshot();
                double posA = a.engine().positionMs();
                double posB = b.engine().positionMs();
                double expA = a.rooms().expectedPositionMs();
                double expB = b.rooms().expectedPositionMs();
                PlaybackTimeline ta = sa.timeline();
                PlaybackTimeline tb = sb.timeline();
                if (ta.stateVersion() != lastVerA) {
                    lastVerA = ta.stateVersion();
                    verChangeA = now;
                }
                if (tb.stateVersion() != lastVerB) {
                    lastVerB = tb.stateVersion();
                    verChangeB = now;
                }
                PlaybackState ea = a.engine().state();
                PlaybackState eb = b.engine().state();
                var trackA = a.engine().track();
                var trackB = b.engine().track();
                boolean sameTrack = ta.currentItem() != null && tb.currentItem() != null
                        && ta.currentItem().itemId().equals(tb.currentItem().itemId())
                        && trackA != null && trackB != null
                        && ta.currentItem().track().key().equals(trackA.key())
                        && tb.currentItem().track().key().equals(trackB.key());
                boolean active = (ea == PlaybackState.PLAYING && eb == PlaybackState.PLAYING && ta.status() == PlaybackStatus.PLAYING)
                        || (ea == PlaybackState.PAUSED && eb == PlaybackState.PAUSED && ta.status() == PlaybackStatus.PAUSED);
                boolean settled = ta.stateVersion() > current.previousVersion()
                        && ms(now - verChangeA) >= DRIFT_CHECK_MS && ms(now - verChangeB) >= DRIFT_CHECK_MS;
                boolean steady = sameTrack && active && settled && ta.status() == tb.status() && ta.stateVersion() == tb.stateVersion()
                        && sa.roomId().equals(sb.roomId());
                if (sameTrack && active) {
                    samples.add(new Sample(current.label(), posA > previousPosA && posB > previousPosB, steady, Math.abs(posA - posB),
                            Math.abs(posA - expA), Math.abs(posB - expB), ta.status()));
                }
                previousPosA = posA;
                previousPosB = posB;
                try {
                    Thread.sleep(SAMPLE_INTERVAL_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }

        void awaitSteady(int count) throws InterruptedException {
            String label = phase.label();
            int afterReady = samples.size();
            Await.until(label + " 稳态样本 ≥ " + count, 5000, () -> samples.stream().skip(afterReady)
                    .filter(s -> s.phase().equals(label) && s.steady() && (s.advancing() || s.status() == PlaybackStatus.PAUSED)).count() >= count);
        }

        @Override
        public void close() {
            running = false;
            interrupt();
            try {
                join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static double ms(long nanos) {
            return nanos / 1e6;
        }
    }

    private static String stats(double[] v) {
        double[] s = v.clone();
        java.util.Arrays.sort(s);
        return String.format(Locale.ROOT, "n=%4d  P50=%6.2fms  P95=%6.2fms  max=%7.2fms", s.length,
                Await.percentile(s, 50), Await.percentile(s, 95), s.length == 0 ? Double.NaN : s[s.length - 1]);
    }

    private static void waitBothOn(YuiSyncClient a, YuiSyncClient b, String trackId, PlaybackState st) throws InterruptedException {
        Await.until("双端进入 " + st + " " + trackId, 15_000, () ->
                a.engine().state() == st && b.engine().state() == st
                        && a.engine().track() != null && trackId.equals(a.engine().track().trackId())
                        && b.engine().track() != null && trackId.equals(b.engine().track().trackId()));
    }

    private static void assertSeekAnchor(YuiSyncClient a, YuiSyncClient b, long targetMs) {
        for (var peer : List.of(a, b)) {
            assertEquals(targetMs, peer.rooms().snapshot().timeline().anchorPositionMs());
            assertEquals(peer.rooms().expectedPositionMs(), peer.engine().positionMs(), 100, "实际游标应跟上新锚点");
        }
    }

    @Test
    void twoRealClientsStayInSyncThroughControlsAndReconnect() throws Exception {
        List<String> noticesA = new CopyOnWriteArrayList<>();
        List<String> noticesB = new CopyOnWriteArrayList<>();
        try (ServerProcess server = ServerProcess.start();
             LatencyProxy proxy = new LatencyProxy("127.0.0.1", URI.create(server.httpUrl()).getPort(),
                     PROXY_BASE_MS, PROXY_JITTER_MS);
             YuiSyncClient a = client(server.httpUrl(), "Alice", TimeSource.monotonic(), noticesA);
             YuiSyncClient b = client("http://127.0.0.1:" + proxy.port(), "Bob", TimeSource.skewed(B_SKEW_MS), noticesB);
             Sampler sampler = new Sampler(a, b)) {
            System.out.printf("B 经延迟代理连接：单向 %.0f±%.0fms%n", PROXY_BASE_MS, PROXY_JITTER_MS);

            a.connect().get(15, TimeUnit.SECONDS);
            b.connect().get(15, TimeUnit.SECONDS);
            Await.until("冷启动 3 次对时", 5000, () ->
                    a.connection().clock().sampleCount() >= 3 && b.connection().clock().sampleCount() >= 3);
            System.out.printf("时钟偏移：A %+.2fms（RTT %.2fms），B %+.2fms（RTT %.2fms，真实偏差 %+.0fms）%n",
                    a.connection().clock().offsetMs(), a.connection().clock().rttMs(),
                    b.connection().clock().offsetMs(), b.connection().clock().rttMs(), -B_SKEW_MS);
            assertEquals(-B_SKEW_MS, b.connection().clock().offsetMs(), 20, "B 的本机时钟偏差应被 NTP 估算出来");
            assertTrue(b.connection().clock().rttMs() > 2 * (PROXY_BASE_MS - PROXY_JITTER_MS), "B 的 RTT 应体现代理延迟");

            // 阶段四 B 起 FRIENDS 房间仅好友 / 受邀可入；同步联调用 PUBLIC 房间凭房间码加入。
            RoomSnapshot created = a.createRoom("同步测试", "PUBLIC").get(10, TimeUnit.SECONDS);
            RoomSnapshot joined = b.joinRoom(created.roomCode()).get(10, TimeUnit.SECONDS);
            assertEquals(created.roomId(), joined.roomId());
            System.out.println("房间：" + created.roomCode() + "，成员 " + joined.members().size());

            sampler.start();

            sampler.phase("起播 tone-a");
            a.addTestTrack("tone-a").get(10, TimeUnit.SECONDS);
            waitBothOn(a, b, "tone-a", PlaybackState.PLAYING);
            System.out.printf("起播延迟：A %.0fms，B %.0fms%n", a.engine().lastOpenLatencyMs(), b.engine().lastOpenLatencyMs());
            sampler.awaitSteady(60);

            sampler.phase("暂停");
            a.pause().get(5, TimeUnit.SECONDS);
            waitBothOn(a, b, "tone-a", PlaybackState.PAUSED);
            sampler.awaitSteady(24);

            sampler.phase("恢复");
            a.play().get(5, TimeUnit.SECONDS);
            waitBothOn(a, b, "tone-a", PlaybackState.PLAYING);
            sampler.awaitSteady(60);

            sampler.phase("Seek 60s");
            a.seek(60_000).get(5, TimeUnit.SECONDS);
            Await.until("Seek 生效", 10_000, () -> a.engine().positionMs() > 59_000 && b.engine().positionMs() > 59_000);
            sampler.awaitSteady(60);
            assertSeekAnchor(a, b, 60_000);

            sampler.phase("切歌 tone-b");
            a.addTestTrack("tone-b").get(5, TimeUnit.SECONDS);
            a.skip().get(5, TimeUnit.SECONDS);
            waitBothOn(a, b, "tone-b", PlaybackState.PLAYING);
            sampler.awaitSteady(60);

            sampler.phase("B 断线期间 A Seek 30s → 重连 ROOM_RESUME 追赶");
            long verBefore = a.rooms().snapshot().timeline().stateVersion();
            proxy.holdNewConnections(true);
            b.simulateNetworkDrop();
            Await.until("B 进入重连", 3000, () -> b.connection().state() == SyncConnection.State.RECONNECTING);
            a.seek(30_000).get(5, TimeUnit.SECONDS);
            Await.until("A 已应用断线期间的 Seek", 3000, () -> a.rooms().snapshot().timeline().anchorPositionMs() == 30_000);
            assertEquals(verBefore, b.rooms().snapshot().timeline().stateVersion(), "断线时 B 应错过 A 的 Seek");
            proxy.holdNewConnections(false);
            Await.until("B 重连并追上 stateVersion", 15_000, () ->
                    b.connection().state() == SyncConnection.State.CONNECTED
                            && b.rooms().snapshot().timeline().stateVersion() > verBefore
                            && b.rooms().snapshot().timeline().stateVersion() == a.rooms().snapshot().timeline().stateVersion());
            Await.until("B 对齐到 30s 附近", 10_000, () -> a.engine().positionMs() >= 30_000
                    && b.engine().positionMs() >= 30_000 && Math.abs(b.engine().positionMs() - a.engine().positionMs()) < 100);
            sampler.awaitSteady(60);

            assertSeekAnchor(a, b, 30_000);

            // ---- 成员健康上报：双方都应为 READY ----
            Await.until("成员 READY", 5000, () -> a.rooms().snapshot().members().stream()
                    .allMatch(m -> "READY".equals(m.playbackHealth()) && "ONLINE".equals(m.presence())));
            for (RoomMember m : a.rooms().snapshot().members()) {
                System.out.println("成员 " + m.username() + "：" + m.playbackHealth() + " / " + m.presence() + (m.host() ? "（房主）" : ""));
            }

            // ---- 统计 ----
            List<Sample> all = new ArrayList<>(sampler.samples);
            Map<String, List<Sample>> byPhase = new LinkedHashMap<>();
            for (Sample s : all) byPhase.computeIfAbsent(s.phase(), k -> new ArrayList<>()).add(s);
            System.out.println();
            System.out.println("================ 双客户端播放游标误差（10ms 步进实测） ================");
            for (Map.Entry<String, List<Sample>> e : byPhase.entrySet()) {
                double[] steady = e.getValue().stream().filter(Sample::steady).mapToDouble(Sample::interMs).toArray();
                assertTrue(Await.percentile(java.util.Arrays.stream(steady).sorted().toArray(), 95) < 100,
                        e.getKey() + " 稳态 P95 应 < 100ms");
                double[] any = e.getValue().stream().mapToDouble(Sample::interMs).toArray();
                System.out.printf("%-34s 稳态 %s | 含过渡 %s%n", e.getKey(), stats(steady), stats(any));
            }
            double[] steadyInter = all.stream().filter(Sample::steady).mapToDouble(Sample::interMs).toArray();
            double[] steadyPlayingInter = all.stream().filter(s -> s.steady() && s.advancing() && s.status() == PlaybackStatus.PLAYING)
                    .mapToDouble(Sample::interMs).toArray();
            double[] steadyErrA = all.stream().filter(Sample::steady).mapToDouble(Sample::errA).toArray();
            double[] steadyErrB = all.stream().filter(Sample::steady).mapToDouble(Sample::errB).toArray();
            double[] allInter = all.stream().mapToDouble(Sample::interMs).toArray();
            System.out.println("-------------------------------------------------------------------");
            System.out.println("稳态 A↔B 游标差（全部）    " + stats(steadyInter));
            System.out.println("稳态 A↔B 游标差（播放中）  " + stats(steadyPlayingInter));
            System.out.println("稳态 A 与期望进度误差      " + stats(steadyErrA));
            System.out.println("稳态 B 与期望进度误差      " + stats(steadyErrB));
            System.out.println("含过渡期 A↔B 游标差        " + stats(allInter));
            System.out.printf("校准次数：A soft=%d hard=%d，B soft=%d hard=%d；B 丢弃过期帧 %d%n",
                    a.rooms().softResyncs(), a.rooms().hardResyncs(), b.rooms().softResyncs(), b.rooms().hardResyncs(),
                    b.onlineTransport().staleDropped());
            StatusReport st = b.status();
            System.out.println("B 的 /yuisync status：");
            st.lines().forEach(l -> System.out.println("  " + l));
            System.out.println("===================================================================");

            java.util.Arrays.sort(steadyInter);
            java.util.Arrays.sort(steadyPlayingInter);
            assertTrue(steadyPlayingInter.length >= 300, "稳态播放样本过少：" + steadyPlayingInter.length);
            assertTrue(Await.percentile(steadyPlayingInter, 50) < 100 && Await.percentile(steadyPlayingInter, 95) < 100,
                    "实际播放样本误差：" + stats(steadyPlayingInter));
            double p50 = Await.percentile(steadyInter, 50);
            double p95 = Await.percentile(steadyInter, 95);
            assertTrue(p50 < 100, "稳态 P50 误差应 < 100ms，实际 " + p50);
            assertTrue(p95 < 100, "稳态 P95 误差应 < 100ms，实际 " + p95);
            assertTrue(noticesB.stream().anyMatch(m -> m.contains("正在自动重连")), "B 应收到断线提示");
            assertTrue(noticesB.stream().anyMatch(m -> m.contains("已重新连接同步服")), "B 应收到重连恢复提示");
            assertTrue(st.lines().stream().anyMatch(l -> l.contains("当前同步误差")));
            assertTrue(a.rooms().inOnlineRoom() && b.rooms().inOnlineRoom());

            // 人为让 B 快 180ms；仅靠周期漂移检查（不发房间命令）平滑校准。
            long softBefore = b.rooms().softResyncs();
            b.engine().nudge(180);
            Await.until("B 检出持续漂移并软校准", 3000, () -> b.rooms().softResyncs() > softBefore);
            Await.until("软校准后双端游标重新对齐", 2000, () -> Math.abs(b.engine().positionMs() - a.engine().positionMs()) < 100);

            b.leaveRoom().get(5, TimeUnit.SECONDS);
            assertTrue(!b.rooms().inOnlineRoom());
            Await.until("B 离开后停止播放", 3000, () -> b.engine().state() == PlaybackState.IDLE);
            Await.until("A 收到离开通知", 3000, () -> noticesA.stream().anyMatch(m -> m.contains("Bob 离开了房间")));
        }
    }
}
