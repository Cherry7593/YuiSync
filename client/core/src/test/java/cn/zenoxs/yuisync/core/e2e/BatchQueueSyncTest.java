package cn.zenoxs.yuisync.core.e2e;

import cn.zenoxs.yuisync.core.YuiSyncClient;
import cn.zenoxs.yuisync.core.audio.MemoryPcmSource;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.room.BatchAddResult;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.ServerProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 在线房间批量点歌联调（真实服务端）：分片发送 QUEUE_ADD_BATCH、部分入队、队列已满，
 * 以及对未升级旧服务端（回 UNKNOWN_OP）自动降级为逐首 QUEUE_ADD。
 */
@Timeout(90)
class BatchQueueSyncTest {
    @TempDir
    Path tmp;

    private YuiSyncClient client(ServerProcess s, String name) {
        return YuiSyncClient.builder().httpUrl(s.httpUrl()).username(name).joinHook(MojangJoinHook.DEV_SKIP)
                .musicSource("fixture", MemoryPcmSource.playable())
                .audioOutput(MockAudioOutput::new).cacheDir(tmp.resolve(name)).build();
    }

    private static List<TrackRef> tracks(String prefix, int n) {
        List<TrackRef> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(new TrackRef("test", prefix + i, "Batch " + prefix + i, List.of("YuiSync"), 120_000));
        return out;
    }

    private static String code(ExecutionException e) {
        return assertInstanceOf(SyncException.class, e.getCause()).code();
    }

    @Test
    void chunkedBatchFillsQueueAndReportsSkipped() throws Exception {
        try (ServerProcess server = ServerProcess.start(Map.of("YUISYNC_MAX_QUEUE", "30"), List.of());
             YuiSyncClient host = client(server, "BatchHost")) {
            host.connect().get(15, TimeUnit.SECONDS);
            host.createRoom("批量", "PUBLIC").get(5, TimeUnit.SECONDS);

            // 40 首 → 两个分片（25 + 15）：第一片全进（空闲起播第一首，队列 24），第二片只剩 6 个位置。
            BatchAddResult r = host.addTracks(tracks("t", 40)).get(10, TimeUnit.SECONDS);
            assertEquals(new BatchAddResult(31, 9), r);
            Await.until("队列同步到快照", 5000, () -> host.rooms().snapshot().queue().size() == 30);
            RoomSnapshot s = host.rooms().snapshot();
            assertEquals(PlaybackStatus.PLAYING, s.timeline().status());
            assertEquals("t0", s.currentItem().track().trackId());
            assertEquals("t1", s.queue().get(0).track().trackId());
            assertEquals("t30", s.queue().get(29).track().trackId());

            ExecutionException full = assertThrows(ExecutionException.class,
                    () -> host.addTracks(tracks("x", 1)).get(5, TimeUnit.SECONDS));
            assertEquals("QUEUE_FULL", code(full));
        }
    }

    @Test
    void legacyServerWithoutBatchOpFallsBackToSingleAdds() throws Exception {
        Path dist = ServerProcess.distDir();
        Path patch = tmp.resolve("legacy-server.mjs");
        Files.writeString(patch, String.join("\n",
                "import { RoomManager } from '" + dist.resolve("room/room-manager.js").toUri() + "';",
                "import { ProtocolError } from '" + dist.resolve("protocol.js").toUri() + "';",
                "RoomManager.prototype.queueAddBatch = function () {",
                "  throw new ProtocolError('UNKNOWN_OP', '未知操作: QUEUE_ADD_BATCH');",
                "};", ""));
        try (ServerProcess server = ServerProcess.start(Map.of("YUISYNC_MAX_QUEUE", "3"),
                List.of("--import", patch.toUri().toString()));
             YuiSyncClient host = client(server, "LegacyHost")) {
            host.connect().get(15, TimeUnit.SECONDS);
            var room = host.createRoom("旧服", "PUBLIC").get(5, TimeUnit.SECONDS);

            // 复制曲目列表期间恰好离开再回到同一房间：ID 相同，但旧批次不能再降级为无房间校验的单点。
            var transport = host.onlineTransport();
            List<TrackRef> switching = new AbstractList<>() {
                @Override public int size() { return 1; }
                @Override public TrackRef get(int index) {
                    transport.leave().join();
                    transport.join(room.roomCode()).join();
                    return tracks("stale", 1).getFirst();
                }
            };
            var stale = assertThrows(ExecutionException.class,
                    () -> host.addTracks(switching, room.roomId()).get(5, TimeUnit.SECONDS));
            assertEquals("STALE_STATE", code(stale));

            // 逐首加入：第 1 首起播，之后 3 首进队列，第 5 首遇到 QUEUE_FULL 停止。
            // （若走批量协议会得到 3 + 2，可借此区分确实发生了降级。）
            BatchAddResult r = host.addTracks(tracks("l", 5)).get(10, TimeUnit.SECONDS);
            assertEquals(new BatchAddResult(4, 1), r);
            Await.until("队列同步", 5000, () -> host.rooms().snapshot().queue().size() == 3);
            assertEquals("l0", host.rooms().snapshot().currentItem().track().trackId());

            ExecutionException full = assertThrows(ExecutionException.class,
                    () -> host.addTracks(tracks("y", 2)).get(5, TimeUnit.SECONDS));
            assertEquals("QUEUE_FULL", code(full));
        }
    }
}
