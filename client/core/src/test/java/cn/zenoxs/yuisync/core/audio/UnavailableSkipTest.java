package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.room.RoomController;
import cn.zenoxs.yuisync.core.sync.TimeSource;
import cn.zenoxs.yuisync.core.testutil.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 真房间事件循环 + 真音频线程，只有音源与输出使用内存夹具。 */
class UnavailableSkipTest {
    private final List<String> notices = new CopyOnWriteArrayList<>();
    private final List<String> opens = new CopyOnWriteArrayList<>();
    private final MusicSourceProvider source = new MusicSourceProvider() {
        private final MemoryPcmSource free = MemoryPcmSource.playable();

        @Override
        public boolean supports(TrackRef track) {
            return true;
        }

        @Override
        public AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException {
            opens.add(track.trackId());
            return switch (track.trackId()) {
                case "free" -> free.open(track, startMs);
                case "vip" -> throw new TrackUnavailableException(TrackUnavailableException.Reason.VIP, "VIP");
                default -> throw new TrackUnavailableException("无版权");
            };
        }
    };
    private final AudioEngine engine = new AudioEngine(source, new MockAudioOutput());
    private final RoomController rooms = new RoomController(TimeSource.monotonic(), engine, source, "Alice", 3000, notices::add);

    @AfterEach
    void close() {
        rooms.close();
        engine.close();
    }

    private static TrackRef track(String id) {
        return new TrackRef("test", id, id, List.of("YuiSync"), 10_000);
    }

    private void awaitStopped(String notice) throws Exception {
        Await.until("停止并提示", 3000, () -> notices.contains(notice) && engine.state() == PlaybackState.IDLE
                && rooms.snapshot().timeline().status() == PlaybackStatus.STOPPED);
    }

    @Test
    void skipsBothReasonsImmediatelyAndStopsAtEmptyQueue() throws Exception {
        rooms.queueAddBatch(List.of(track("missing"), track("vip"), track("free"))).join();
        Await.until("自动切到可播曲目", 3000, () -> engine.state() == PlaybackState.PLAYING);
        assertEquals(List.of("missing", "vip", "free"), opens);
        assertEquals(List.of(Messages.SKIPPED_COPYRIGHT, Messages.SKIPPED_VIP), notices);
        rooms.queueAdd(track("vip")).join();
        rooms.skip().join();
        awaitStopped(Messages.NO_PLAYABLE_VIP);
        assertEquals(3, notices.size());
    }

    @Test
    void stopsAfterTenSkipsAndOnlyManualAddRearmsTheGuard() throws Exception {
        List<TrackRef> tracks = new ArrayList<>();
        for (int i = 0; i < 12; i++) tracks.add(track("blocked-" + i));
        rooms.queueAddBatch(tracks).join();
        awaitStopped(Messages.NO_PLAYABLE_COPYRIGHT);
        assertEquals(11, opens.size());
        assertEquals(10, Collections.frequency(notices, Messages.SKIPPED_COPYRIGHT));
        assertEquals("blocked-11", rooms.snapshot().queue().get(0).track().trackId());
        rooms.refillQueue(List.of(track("vip")), rooms.snapshot()).join();
        assertEquals(PlaybackStatus.STOPPED, rooms.activeTransport().snapshot().timeline().status());
        rooms.queueAdd(track("free")).join();
        Await.until("手动加歌恢复跳过", 3000, () -> engine.state() == PlaybackState.PLAYING);
        assertEquals(11, Collections.frequency(notices, Messages.SKIPPED_COPYRIGHT));
        assertEquals(1, Collections.frequency(notices, Messages.SKIPPED_VIP));
    }

    @Test
    void playingResetsTheStreakAndRepeatedItemsDoNotReopenTheSource() throws Exception {
        List<TrackRef> tracks = new ArrayList<>(Collections.nCopies(10, track("vip")));
        tracks.add(track("free"));
        tracks.add(track("missing"));
        tracks.add(track("free"));
        rooms.queueAddBatch(tracks).join();
        Await.until("首次起播", 3000, () -> engine.state() == PlaybackState.PLAYING && engine.positionMs() > 100);
        assertEquals(10, Collections.frequency(notices, Messages.SKIPPED_VIP));
        assertEquals(List.of("vip", "free"), opens);
        // 让私人时间轴自然推进，不调用会重置计数的手动切歌。
        rooms.seek(10_000).join();
        Await.until("再次自动跳过后起播", 3000, () -> notices.contains(Messages.SKIPPED_COPYRIGHT)
                && engine.state() == PlaybackState.PLAYING && rooms.snapshot().queue().isEmpty());
    }
}
