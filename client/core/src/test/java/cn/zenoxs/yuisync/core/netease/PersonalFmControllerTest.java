package cn.zenoxs.yuisync.core.netease;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.audio.AudioEngine;
import cn.zenoxs.yuisync.core.audio.MemoryPcmSource;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.room.RoomController;
import cn.zenoxs.yuisync.core.sync.TimeSource;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.PlaybackTimeline;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.RoomPermissions;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.room.BatchAddResult;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.SyncException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 私人漫游控制器：纯单元测试（同步执行器 + 可控时钟 + 假推荐源 / 假房间）。 */
class PersonalFmControllerTest {
    private static final String SELF = "self-uuid";
    private static final String HOST = "host-uuid";

    private final long[] now = {1_000_000};
    private final List<String> notices = new CopyOnWriteArrayList<>();
    private final FakeSource source = new FakeSource();
    private final FakeRoom room = new FakeRoom();
    private final PersonalFmController fm = new PersonalFmController(source, room, Runnable::run, notices::add, () -> now[0]);

    // ---------------------------------------------------------------- 假依赖

    private static final class FakeSource implements PersonalFmController.FmSource {
        final Deque<Object> responses = new ArrayDeque<>();
        final List<Long> trashed = new ArrayList<>();
        int fetches;

        void then(long... ids) {
            List<NeteaseTrack> l = new ArrayList<>();
            for (long id : ids) l.add(track(id));
            responses.add(l);
        }

        void thenFail() {
            responses.add(new IOException("网络错误"));
        }

        @Override
        @SuppressWarnings("unchecked")
        public List<NeteaseTrack> fetch() throws Exception {
            fetches++;
            Object r = responses.poll();
            if (r == null) return List.of();
            if (r instanceof Exception e) throw e;
            return (List<NeteaseTrack>) r;
        }

        @Override
        public void trash(long songId) {
            trashed.add(songId);
        }
    }

    private static final class FakeRoom implements PersonalFmController.RoomOps {
        final List<List<String>> added = new ArrayList<>();
        final List<String> targetRooms = new ArrayList<>();
        final List<String> skipCalls = new ArrayList<>();
        RuntimeException addError;
        RuntimeException skipError;

        @Override
        public CompletableFuture<BatchAddResult> addTracks(RoomSnapshot origin, List<TrackRef> tracks) {
            targetRooms.add(origin.roomId());
            if (addError != null) return CompletableFuture.failedFuture(addError);
            added.add(tracks.stream().map(TrackRef::trackId).toList());
            return CompletableFuture.completedFuture(new BatchAddResult(tracks.size(), 0));
        }

        @Override
        public CompletableFuture<Void> skip(String roomId, long expectedStateVersion) {
            if (skipError != null) return CompletableFuture.failedFuture(skipError);
            skipCalls.add(roomId + "@" + expectedStateVersion);
            return CompletableFuture.completedFuture(null);
        }
    }

    private static NeteaseTrack track(long id) {
        return new NeteaseTrack(id, new TrackRef(NeteaseTrack.SOURCE, Long.toString(id), "歌 " + id, List.of("YuiSync"), 60_000),
                null, false);
    }

    private static QueueItem item(long id) {
        return new QueueItem("q" + id, track(id).ref(), HOST, "Host", 0);
    }

    /** 在线房间快照：自己是普通成员，current 为 null 表示空闲。 */
    private static RoomSnapshot snap(String roomId, boolean membersCanQueue, Long current, long... queued) {
        List<QueueItem> q = new ArrayList<>();
        for (long id : queued) q.add(item(id));
        PlaybackTimeline tl = current == null ? PlaybackTimeline.stopped(1, 0)
                : new PlaybackTimeline(1, PlaybackStatus.PLAYING, item(current), 0, 0);
        return new RoomSnapshot(roomId, "ABCDEF", "房间", false, HOST, List.of(), q, 1, tl, RoomSnapshot.FRIENDS,
                new RoomPermissions(membersCanQueue, false));
    }

    // ---------------------------------------------------------------- 用例

    @Test
    void startFetchesImmediatelyAndQueuesAtMostThreeFilteredTracks() {
        source.then(1, 2, 3, 4, 5);
        // 当前在播 1、队列里有 2：都应被过滤。
        assertTrue(fm.start(snap("r1", true, 1L, 2), SELF));
        assertTrue(fm.active());
        assertEquals("r1", fm.boundRoomId());
        assertEquals(List.of(Messages.FM_STARTED), notices);
        assertEquals(List.of(List.of("3", "4", "5")), room.added);
        assertEquals(List.of("r1"), room.targetRooms, "只往开启时绑定的房间点歌");
        assertEquals(5, fm.candidates().size(), "候选列表展示最近拉到的整批推荐");
        assertFalse(fm.loading());
    }

    @Test
    void startWithoutQueuePermissionRefuses() {
        assertFalse(fm.start(snap("r1", false, null), SELF));
        assertFalse(fm.start(null, SELF));
        assertFalse(fm.active());
        assertEquals(List.of(Messages.FM_STOPPED_NO_PERM, Messages.FM_STOPPED_NO_PERM), notices);
        assertEquals(0, source.fetches);
    }

    @Test
    void refillsWhenQueueDropsToOneWithDebounceAndDedup() {
        source.then(1, 2, 3);
        fm.start(snap("r1", true, null), SELF);
        assertEquals(List.of(List.of("1", "2", "3")), room.added);

        // 队列还有 2 首：不补。
        now[0] += 5000;
        fm.onRoomSnapshot(snap("r1", true, 1L, 2, 3), SELF);
        assertEquals(1, source.fetches);

        // 降到 1 首但距上次补队不足 1500ms：防抖不补。
        now[0] = 1_000_000 + 1000;
        fm.onRoomSnapshot(snap("r1", true, 2L, 3), SELF);
        assertEquals(1, source.fetches);

        // 超过防抖间隔：自动续歌；推荐里重复的 1/2/3（近期已入队）被去重。
        now[0] += 1000;
        source.then(2, 3, 1, 7, 8, 9, 10);
        fm.onRoomSnapshot(snap("r1", true, 2L, 3), SELF);
        assertEquals(2, source.fetches);
        assertEquals(List.of("7", "8", "9"), room.added.get(1));

        // 推荐全是近期已播：不入队，也不算失败。
        now[0] += 2000;
        source.then(1, 7, 8);
        fm.onRoomSnapshot(snap("r1", true, 9L), SELF);
        assertEquals(2, room.added.size());
        assertEquals(0, fm.consecutiveFailures());
        assertTrue(fm.active());
    }

    @Test
    void queueFullIsNotCountedAsFailure() {
        room.addError = new SyncException("QUEUE_FULL", "队列已满");
        source.then(1);
        source.then(2);
        source.then(3);
        source.then(4);
        fm.start(snap("r1", true, null), SELF);
        for (int i = 0; i < 3; i++) {
            now[0] += 2000;
            fm.onRoomSnapshot(snap("r1", true, null), SELF);
        }
        assertEquals(4, source.fetches);
        assertEquals(0, fm.consecutiveFailures());
        assertTrue(fm.active());
        assertTrue(fm.seenTrackIds().isEmpty(), "没真正入队的歌不进去重窗口");

        // 容量恢复后，之前因队满没进去的推荐仍可补进来。
        room.addError = null;
        source.then(1, 2);
        now[0] += 2000;
        fm.onRoomSnapshot(snap("r1", true, null), SELF);
        assertEquals(List.of(List.of("1", "2")), room.added);
    }

    @Test
    void consecutiveEnqueueFailuresAlsoTripBreaker() {
        room.addError = new SyncException("INTERNAL", "服务器内部错误");
        for (int i = 0; i < 3; i++) source.then(10L + i);
        fm.start(snap("r1", true, null), SELF);
        now[0] += 2000;
        fm.onRoomSnapshot(snap("r1", true, null), SELF);
        assertTrue(fm.active());
        now[0] += 2000;
        fm.onRoomSnapshot(snap("r1", true, null), SELF);
        assertFalse(fm.active(), "拉歌成功但入队持续失败也要熔断");
        assertEquals(Messages.FM_STOPPED_ERROR, notices.get(notices.size() - 1));
    }

    @Test
    void partialSuccessBeforeErrorStillRemembersAddedPrefix() {
        room.addError = new cn.zenoxs.yuisync.core.room.BatchAddException("RATE_LIMITED", "点歌过于频繁（已加入 1 首）",
                new BatchAddResult(1, 0), null);
        source.then(1, 2, 3);
        fm.start(snap("r1", true, null), SELF);
        assertEquals(java.util.Set.of("1"), fm.seenTrackIds(), "已确认加入的前缀进入去重窗口");
        assertEquals(1, fm.consecutiveFailures());
    }

    @Test
    void roomChangedWhileEnqueueingIsNotAFailure() {
        room.addError = new SyncException("STALE_STATE", "房间已变化");
        source.then(1);
        fm.start(snap("r1", true, null), SELF);
        assertEquals(0, fm.consecutiveFailures());
        assertFalse(fm.loading());
    }

    @Test
    void localRefillCannotCrossLeaveBeforeNotificationIsConsumed() throws Exception {
        var pcm = MemoryPcmSource.playable();
        try (var engine = new AudioEngine(pcm, new MockAudioOutput());
             var rooms = new RoomController(TimeSource.monotonic(), engine, pcm, "Alice", 3000, notices::add)) {
            Deque<Runnable> background = new ArrayDeque<>();
            var controller = new PersonalFmController(source, PersonalFmController.RoomOps.forRooms(rooms),
                    background::add, notices::add, () -> now[0]);
            source.then(1, 2);
            assertTrue(controller.start(rooms.snapshot(), SELF));
            rooms.addSnapshotListener(s -> {
                // 适配层已重置，但漫游还没消费离房通知；在这个间隙让后台请求返回。
                if (s == null) background.remove().run();
                controller.onRoomSnapshot(s, SELF);
            });
            rooms.leaveRoom().get(2, TimeUnit.SECONDS);
            assertEquals(1, source.fetches);
            assertFalse(controller.active());
            assertEquals(rooms.snapshot(), rooms.activeTransport().snapshot());
            rooms.queueAdd(track(3).ref()).join();
            var actual = rooms.activeTransport().snapshot();
            assertEquals("3", actual.currentItem().track().trackId());
            assertTrue(actual.queue().isEmpty());
        }
    }

    @Test
    void switchingOrLeavingRoomStopsSilently() {
        source.then(1);
        fm.start(snap("r1", true, null), SELF);
        notices.clear();
        fm.onRoomSnapshot(snap("r2", true, null), SELF);
        assertFalse(fm.active());
        assertTrue(notices.isEmpty(), "切房静默停止");
        // 停止后的快照不再触发任何拉取 / 入队。
        now[0] += 5000;
        fm.onRoomSnapshot(snap("r1", true, null), SELF);
        assertEquals(1, source.fetches);

        source.then(5);
        fm.start(snap("r1", true, null), SELF);
        fm.onRoomSnapshot(null, SELF);
        assertFalse(fm.active(), "退房静默停止");
    }

    @Test
    void losingQueuePermissionStopsWithNotice() {
        source.then(1);
        fm.start(snap("r1", true, null), SELF);
        notices.clear();
        fm.onRoomSnapshot(snap("r1", false, 1L), SELF);
        assertFalse(fm.active());
        assertEquals(List.of(Messages.FM_STOPPED_NO_PERM), notices);
    }

    @Test
    void threeConsecutiveFailuresTripBreaker() {
        source.thenFail();
        source.thenFail();
        source.thenFail();
        fm.start(snap("r1", true, null), SELF);
        assertEquals(1, fm.consecutiveFailures());
        now[0] += 2000;
        fm.onRoomSnapshot(snap("r1", true, null), SELF);
        assertEquals(2, fm.consecutiveFailures());
        assertTrue(fm.active());
        now[0] += 2000;
        fm.onRoomSnapshot(snap("r1", true, null), SELF);
        assertFalse(fm.active());
        assertEquals(Messages.FM_STOPPED_ERROR, notices.get(notices.size() - 1));
        assertEquals(3, source.fetches);
    }

    @Test
    void successResetsFailureCounter() {
        source.thenFail();
        source.thenFail();
        source.then(1);
        source.thenFail();
        fm.start(snap("r1", true, null), SELF);
        for (int i = 0; i < 3; i++) {
            now[0] += 2000;
            fm.onRoomSnapshot(snap("r1", true, null), SELF);
        }
        assertTrue(fm.active());
        assertEquals(1, fm.consecutiveFailures());
    }

    @Test
    void trashCurrentSkipsThenReportsDislike() {
        assertFalse(fm.trashCurrent(snap("r1", true, null)), "没有在播曲目");
        assertTrue(fm.trashCurrent(snap("r1", true, 42L)));
        assertEquals(List.of("r1@1"), room.skipCalls, "切歌携带快照的房间与时间轴版本（乐观并发）");
        assertEquals(List.of(42L), source.trashed);
        assertEquals(List.of(Messages.FM_TRASHED), notices);
        assertTrue(fm.seenTrackIds().contains("42"), "不喜欢的歌不会再被自动补进来");

        // 非网易云曲目不处理。
        RoomSnapshot test = new RoomSnapshot("r1", "", "房间", false, HOST, List.of(), List.of(), 1,
                new PlaybackTimeline(1, PlaybackStatus.PLAYING,
                        new QueueItem("q", new TrackRef("test", "tone-a", "t", List.of(), 1000), HOST, "Host", 0), 0, 0));
        assertFalse(fm.trashCurrent(test));
    }

    @Test
    void trashWithoutControlPermissionDoesNotReport() {
        room.skipError = new SyncException("PERMISSION_DENIED", "房主未允许成员控制播放");
        assertTrue(fm.trashCurrent(snap("r1", true, 42L)));
        assertTrue(source.trashed.isEmpty());
        assertEquals(List.of("房主未允许成员控制播放"), notices);
    }

    @Test
    void trashAfterSomeoneElseSkippedIsSilentlyDropped() {
        room.skipError = new SyncException("STALE_STATE", "状态已变化");
        assertTrue(fm.trashCurrent(snap("r1", true, 42L)));
        assertTrue(source.trashed.isEmpty(), "歌已经被别人切走：不多跳一首，也不误报不喜欢");
        assertTrue(notices.isEmpty());
    }

    @Test
    void refreshReplacesCandidatesAndHintsWhenEmpty() {
        source.then(11, 12, 13);
        fm.refreshCandidates();
        assertEquals(List.of(11L, 12L, 13L), fm.candidates().stream().map(NeteaseTrack::id).toList());
        assertTrue(room.added.isEmpty(), "换一批只刷新候选，不自动入队");
        fm.refreshCandidates();
        assertEquals(List.of(Messages.FM_EMPTY), notices);
        assertEquals(3, fm.candidates().size(), "拉空时保留原候选");
    }

    @Test
    void stopKeepsQueueAndNotifies() {
        source.then(1, 2, 3);
        fm.start(snap("r1", true, null), SELF);
        fm.stop();
        assertFalse(fm.active());
        assertEquals(Messages.FM_STOPPED, notices.get(notices.size() - 1));
        assertEquals(1, room.added.size());
    }
}
