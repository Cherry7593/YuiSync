package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.TrackRef;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalRoomTransportTest {
    private final ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
    private final double[] now = {1_000_000};
    private final LocalRoomTransport room = new LocalRoomTransport(() -> now[0], timers, "Chryui");
    private final AtomicReference<RoomSnapshot> last = new AtomicReference<>();

    LocalRoomTransportTest() {
        room.setSink(last::set);
    }

    @AfterEach
    void tearDown() {
        timers.shutdownNow();
    }

    private static TrackRef t(String id, long ms) {
        return new TrackRef("test", id, id, List.of("YuiSync"), ms);
    }

    @Test
    void sameTimelineSemanticsAsServerRoom() {
        room.queueAdd(t("tone-a", 120_000)).join();
        RoomSnapshot s = last.get();
        assertTrue(s.local());
        assertEquals(PlaybackStatus.PLAYING, s.timeline().status());
        assertEquals("tone-a", s.currentItem().track().trackId());
        assertEquals(1, s.timeline().stateVersion());

        now[0] += 5000;
        room.pause().join();
        assertEquals(5000, last.get().timeline().anchorPositionMs());
        assertEquals(PlaybackStatus.PAUSED, last.get().timeline().status());

        now[0] += 3000;
        assertEquals(5000, last.get().timeline().positionAt(now[0]), 1e-9);
        room.play().join();
        now[0] += 1000;
        assertEquals(6000, last.get().timeline().positionAt(now[0]), 1e-9);

        room.seek(60_000).join();
        assertEquals(60_000, last.get().timeline().anchorPositionMs());
        long v = last.get().timeline().stateVersion();
        room.queueAdd(t("tone-b", 120_000)).join();
        assertEquals(v, last.get().timeline().stateVersion(), "正在播放时点歌只进队列");
        room.skip().join();
        assertEquals("tone-b", last.get().currentItem().track().trackId());
        room.skip().join();
        assertEquals(PlaybackStatus.STOPPED, last.get().timeline().status());
    }

    @Test
    void exportAndSeedKeepTrackProgressAndQueue() {
        room.queueAdd(t("tone-a", 120_000)).join();
        room.queueAdd(t("tone-b", 120_000)).join();
        now[0] += 42_000;
        RoomTransport.InitialState init = room.exportInitial();
        assertNotNull(init);
        assertEquals("tone-a", init.currentTrack().trackId());
        assertEquals(42_000, init.positionMs());
        assertEquals(1, init.queue().size());

        LocalRoomTransport other = new LocalRoomTransport(() -> now[0], timers, "Chryui");
        AtomicReference<RoomSnapshot> got = new AtomicReference<>();
        other.setSink(got::set);
        other.seed(init);
        assertEquals(42_000, got.get().timeline().positionAt(now[0]), 1e-9);
        assertEquals("tone-b", got.get().queue().get(0).track().trackId());

        other.leave().join();
        assertNull(got.get().currentItem());
        assertNull(other.exportInitial());
    }

    @Test
    void batchAddStartsIdleRoomPublishesOnceAndSkipsBeyondCapacity() {
        int[] published = {0};
        room.setSink(s -> {
            last.set(s);
            published[0]++;
        });
        long qv0 = room.snapshot().queueVersion();
        BatchAddResult r = room.queueAddBatch(List.of(t("a", 60_000), t("b", 60_000), t("c", 60_000))).join();
        assertEquals(new BatchAddResult(3, 0), r);
        assertEquals(1, published[0], "整批只推送一次快照");
        assertEquals(qv0 + 1, last.get().queueVersion(), "整批含空闲起播只递增一次 queueVersion（与服务端一致）");
        RoomSnapshot s = last.get();
        assertEquals(PlaybackStatus.PLAYING, s.timeline().status());
        assertEquals("a", s.currentItem().track().trackId());
        assertEquals(List.of("b", "c"), s.queue().stream().map(q -> q.track().trackId()).toList());

        List<TrackRef> many = new java.util.ArrayList<>();
        for (int i = 0; i < LocalRoomTransport.MAX_QUEUE; i++) many.add(t("m" + i, 60_000));
        r = room.queueAddBatch(many).join();
        assertEquals(new BatchAddResult(LocalRoomTransport.MAX_QUEUE - 2, 2), r, "只加入剩余容量，其余计为跳过");
        assertEquals(LocalRoomTransport.MAX_QUEUE, last.get().queue().size());
        assertEquals("m97", last.get().queue().get(LocalRoomTransport.MAX_QUEUE - 1).track().trackId(), "按顺序加入");

        java.util.concurrent.CompletionException full = org.junit.jupiter.api.Assertions.assertThrows(
                java.util.concurrent.CompletionException.class, () -> room.queueAddBatch(List.of(t("x", 60_000))).join());
        assertEquals("QUEUE_FULL", ((cn.zenoxs.yuisync.core.sync.SyncException) full.getCause()).code());
        java.util.concurrent.CompletionException single = org.junit.jupiter.api.Assertions.assertThrows(
                java.util.concurrent.CompletionException.class, () -> room.queueAdd(t("y", 60_000)).join());
        assertEquals("QUEUE_FULL", ((cn.zenoxs.yuisync.core.sync.SyncException) single.getCause()).code());
        java.util.concurrent.CompletionException stale = org.junit.jupiter.api.Assertions.assertThrows(
                java.util.concurrent.CompletionException.class, () -> room.queueAddBatch(List.of(t("z", 60_000)), "rm_other").join());
        assertEquals("STALE_STATE", ((cn.zenoxs.yuisync.core.sync.SyncException) stale.getCause()).code());

        // 乐观并发切歌：版本过期拒绝，版本匹配才切。
        long v = last.get().timeline().stateVersion();
        java.util.concurrent.CompletionException staleSkip = org.junit.jupiter.api.Assertions.assertThrows(
                java.util.concurrent.CompletionException.class, () -> room.skip(LocalRoomTransport.LOCAL_ROOM_ID, v - 1).join());
        assertEquals("STALE_STATE", ((cn.zenoxs.yuisync.core.sync.SyncException) staleSkip.getCause()).code());
        assertEquals("a", last.get().currentItem().track().trackId());
        org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.CompletionException.class,
                () -> room.skip("rm_other", v).join(), "房间不符同样拒绝");
        room.skip(LocalRoomTransport.LOCAL_ROOM_ID, v).join();
        assertEquals("b", last.get().currentItem().track().trackId());

        java.util.concurrent.CompletionException empty = org.junit.jupiter.api.Assertions.assertThrows(
                java.util.concurrent.CompletionException.class, () -> room.queueAddBatch(List.of()).join());
        assertEquals("INVALID_PAYLOAD", ((cn.zenoxs.yuisync.core.sync.SyncException) empty.getCause()).code());
    }
}
