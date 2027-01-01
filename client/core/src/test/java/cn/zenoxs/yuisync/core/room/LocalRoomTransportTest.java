package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.audio.AudioEngine;
import cn.zenoxs.yuisync.core.audio.MemoryPcmSource;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.TrackRef;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
    void leaveThenImmediateAddResetsOnceAndKeepsTheNewTrack() throws Exception {
        var source = MemoryPcmSource.playable();
        try (var engine = new AudioEngine(source, new MockAudioOutput());
             var rooms = new RoomController(() -> now[0], engine, source, "Alice", 3000, text -> {})) {
            var events = new CopyOnWriteArrayList<String>();
            var added = new CompletableFuture<Void>();
            rooms.addSnapshotListener(s -> {
                String event = s == null ? "left" : s.currentItem() == null ? "idle" : s.currentItem().track().trackId();
                events.add(event);
                // 两个操作在同一轮事件内连续提交，不依赖线程调度速度。
                if (event.equals("old")) {
                    rooms.leaveRoom();
                    rooms.queueAdd(t("new", 10_000));
                }
                if (event.equals("new")) added.complete(null);
            });
            rooms.queueAdd(t("old", 10_000)).join();
            added.get(2, TimeUnit.SECONDS);
            assertEquals(List.of("old", "left", "idle", "new"), events);
            assertEquals(rooms.snapshot(), rooms.activeTransport().snapshot());
        }
    }

    @Test
    void refillSurvivesPlaybackChangesButNotSeedOrReset() {
        var origin = room.snapshot();
        room.queueAdd(t("first", 60_000)).join();
        room.pause().join();
        assertEquals(1, room.refillQueue(List.of(t("next", 60_000)), origin).join().addedCount());
        var current = room.snapshot();
        room.seed(room.exportInitial());
        assertTrue(room.refillQueue(List.of(t("stale", 60_000)), current).isCompletedExceptionally());
        var seeded = room.snapshot();
        room.reset();
        assertTrue(room.refillQueue(List.of(t("stale", 60_000)), seeded).isCompletedExceptionally());
        assertNull(room.snapshot().currentItem());
        assertTrue(room.snapshot().queue().isEmpty());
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

    private static String code(java.util.concurrent.CompletableFuture<?> f) {
        var e = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.CompletionException.class, f::join);
        return ((cn.zenoxs.yuisync.core.sync.SyncException) e.getCause()).code();
    }

    private java.util.concurrent.CompletableFuture<Void> loop(boolean on) {
        return room.setSingleLoop(on, LocalRoomTransport.LOCAL_ROOM_ID, null);
    }

    private List<String> queueIds() {
        return room.snapshot().queue().stream().map(q -> q.track().trackId()).toList();
    }

    @Test
    void singleLoopReplaysOnNaturalEndUntilTurnedOff() throws Exception {
        room.queueAddBatch(List.of(t("a", 1000), t("b", 60_000))).join();
        RoomSnapshot before = last.get();
        loop(true).join();
        assertTrue(last.get().timeline().singleLoop());
        assertTrue(last.get().timeline().samePlayback(before.timeline()), "开关循环不改变播放锚点");
        long v = last.get().timeline().stateVersion();
        now[0] += 1000;
        cn.zenoxs.yuisync.core.testutil.Await.until("自然播完重播", 5000,
                () -> last.get().timeline().stateVersion() > v);
        RoomSnapshot again = last.get();
        assertEquals(before.currentItem(), again.currentItem(), "重播同一队列项");
        assertEquals(PlaybackStatus.PLAYING, again.timeline().status());
        assertEquals(0, again.timeline().positionAt(now[0]), 1e-9);
        assertEquals(before.queueVersion(), again.queueVersion(), "队列不动");

        loop(false).join();
        cn.zenoxs.yuisync.core.testutil.Await.until("关闭后切下一首", 5000,
                () -> "b".equals(last.get().currentItem().track().trackId()));
    }

    @Test
    void shortTrackReplaysAreAtLeastOneSecondApart() throws Exception {
        List<Long> replays = new java.util.concurrent.CopyOnWriteArrayList<>();
        room.setSink(s -> replays.add(System.nanoTime()));
        room.seed(new RoomTransport.InitialState(t("half", 500), 0, PlaybackStatus.PLAYING, List.of(), true));
        cn.zenoxs.yuisync.core.testutil.Await.until("重播两次", 5000, () -> replays.size() >= 3);
        assertTrue(replays.get(2) - replays.get(1) >= 990_000_000L, "两次重播至少间隔 1 秒");
    }

    @Test
    void singleLoopKeepsOnPauseAndSeekButEndsWhenTrackChanges() {
        assertEquals("NOTHING_TO_PLAY", code(loop(true)));
        loop(false).join();
        room.queueAddBatch(List.of(t("a", 60_000), t("b", 60_000), t("c", 60_000))).join();
        String local = LocalRoomTransport.LOCAL_ROOM_ID;
        assertEquals("STALE_STATE", code(room.setSingleLoop(true, local, "l_99")));
        assertEquals("STALE_STATE", code(room.setSingleLoop(true, "rm_other", null)));

        room.setSingleLoop(true, local, room.snapshot().currentItem().itemId()).join();
        room.pause().join();
        room.seek(3000).join();
        room.play().join();
        assertTrue(room.snapshot().timeline().singleLoop());

        RoomTransport.InitialState init = room.exportInitial();
        assertTrue(init.singleLoop(), "升级 / 降级携带循环状态");
        LocalRoomTransport other = new LocalRoomTransport(() -> now[0], timers, "Chryui");
        other.seed(init);
        assertTrue(other.snapshot().timeline().singleLoop());
        assertEquals(3000, other.snapshot().timeline().positionAt(now[0]), 1e-9);

        room.skip().join();
        assertEquals("b", room.snapshot().currentItem().track().trackId());
        org.junit.jupiter.api.Assertions.assertFalse(room.snapshot().timeline().singleLoop(), "手动切歌关闭");
        loop(true).join();
        room.reportHealth(room.snapshot(), cn.zenoxs.yuisync.core.model.PlaybackHealth.UNAVAILABLE_COPYRIGHT);
        assertEquals("c", room.snapshot().currentItem().track().trackId(), "不可播时照常跳过，不会卡在循环里");
        org.junit.jupiter.api.Assertions.assertFalse(room.snapshot().timeline().singleLoop());
        loop(true).join();
        room.skip().join();
        assertEquals(PlaybackStatus.STOPPED, room.snapshot().timeline().status());
        org.junit.jupiter.api.Assertions.assertFalse(room.snapshot().timeline().singleLoop(), "播空关闭");
    }

    @Test
    void pinMovesQueuedTrackToNextWithoutTouchingPlayback() {
        String local = LocalRoomTransport.LOCAL_ROOM_ID;
        assertEquals("ITEM_NOT_FOUND", code(room.queuePin("l_1", local)), "空队列");
        room.queueAddBatch(List.of(t("a", 60_000), t("b", 60_000), t("c", 60_000), t("d", 60_000))).join();
        RoomSnapshot before = room.snapshot();
        String d = before.queue().get(2).itemId();
        room.queuePin(d, local).join();
        assertEquals(List.of("d", "b", "c"), queueIds());
        assertEquals(before.queueVersion() + 1, last.get().queueVersion());
        assertEquals(before.timeline(), last.get().timeline());

        room.queuePin(d, local).join();
        assertEquals(before.queueVersion() + 1, room.snapshot().queueVersion(), "已在队首：空操作");
        assertEquals("ITEM_NOT_FOUND", code(room.queuePin(before.currentItem().itemId(), local)));
        assertEquals("STALE_STATE", code(room.queuePin(d, "rm_other")));
        room.skip().join();
        assertEquals("d", room.snapshot().currentItem().track().trackId());
    }
}
