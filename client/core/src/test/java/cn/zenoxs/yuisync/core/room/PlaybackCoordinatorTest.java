package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.audio.AudioEngine;
import cn.zenoxs.yuisync.core.audio.AudioStreamDecoder;
import cn.zenoxs.yuisync.core.audio.MemoryPcmSource;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.audio.MusicSourceProvider;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.PlaybackTimeline;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.testutil.Await;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PlaybackCoordinatorTest {
    private static RoomSnapshot online(PlaybackTimeline tl) {
        return new RoomSnapshot("rm_1", "ABCDEF", "房间", false, "host", List.of(), List.of(), 0, tl);
    }

    @Test
    void loopToggleWhileBufferingNeverReloadsButReplayDoes() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger opens = new AtomicInteger();
        MusicSourceProvider slow = new MusicSourceProvider() {
            private final MemoryPcmSource inner = MemoryPcmSource.playable();

            @Override
            public boolean supports(TrackRef track) {
                return true;
            }

            @Override
            public AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException {
                if (opens.incrementAndGet() == 1) release.await();
                return inner.open(track, startMs);
            }
        };
        ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
        try (AudioEngine engine = new AudioEngine(slow, new MockAudioOutput())) {
            LocalRoomTransport clock = new LocalRoomTransport(System::currentTimeMillis, timers, "Chryui");
            PlaybackCoordinator c = new PlaybackCoordinator(engine, slow, () -> clock, m -> {
            });
            QueueItem item = new QueueItem("q_1", new TrackRef("test", "a", "a", List.of("YuiSync"), 60_000), "host", "Host", 0);
            long t0 = System.currentTimeMillis();
            c.apply(online(new PlaybackTimeline(1, PlaybackStatus.PLAYING, item, t0, 0, false)));
            Await.until("缓冲中", 3000, () -> opens.get() == 1 && engine.state() == PlaybackState.BUFFERING);

            c.apply(online(new PlaybackTimeline(2, PlaybackStatus.PLAYING, item, t0, 0, true)));
            // 断线期间开了又关：恢复快照的版本跳了两次，循环值与断线前相同。
            c.apply(online(new PlaybackTimeline(4, PlaybackStatus.PLAYING, item, t0, 0, true)));
            release.countDown();
            Await.until("起播", 3000, () -> engine.state() == PlaybackState.PLAYING);
            Thread.sleep(200);
            assertEquals(1, opens.get(), "切换循环不重新加载");

            c.apply(online(new PlaybackTimeline(5, PlaybackStatus.PLAYING, item, System.currentTimeMillis() + 5000, 0, true)));
            Await.until("锚点变化（重播）重新加载", 3000, () -> opens.get() == 2);
        } finally {
            timers.shutdownNow();
        }
    }
}
