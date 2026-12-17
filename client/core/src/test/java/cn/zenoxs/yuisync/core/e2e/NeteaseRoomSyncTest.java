package cn.zenoxs.yuisync.core.e2e;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.YuiSyncClient;
import cn.zenoxs.yuisync.core.audio.AudioCache;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.model.RoomMember;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.netease.CredentialStore;
import cn.zenoxs.yuisync.core.netease.NeteaseApi;
import cn.zenoxs.yuisync.core.netease.NeteaseClient;
import cn.zenoxs.yuisync.core.netease.NeteaseMusicSource;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.MockNeteaseServer;
import cn.zenoxs.yuisync.core.testutil.ServerProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 网易云合规降级联调（真实同步服 + 本地网易云 Mock）：房主 Alice 是游客（VIP 曲只能拿到试听片段），Bob 是 VIP。
 * VIP 曲时 Alice 本地静音、房间进度照走并上报 UNAVAILABLE_VIP，Bob 正常播放；切到免费曲后 Alice 自动恢复出声并与 Bob 对齐。
 */
@Timeout(120)
class NeteaseRoomSyncTest {
    @TempDir
    Path tmp;

    private record Peer(YuiSyncClient client, NeteaseClient netease, NeteaseMusicSource source, List<String> notices) {
    }

    private Peer peer(ServerProcess server, MockNeteaseServer mock, HttpClient http, String name, boolean vip) throws IOException {
        CredentialStore store = new CredentialStore(tmp.resolve(name + "/yuisync-netease.secret"));
        if (vip) store.update(Map.of("MUSIC_U", MockNeteaseServer.VIP_MUSIC_U, "__csrf", MockNeteaseServer.CSRF));
        NeteaseClient nc = new NeteaseClient(new NeteaseApi(http, mock.baseUrl(), store, () -> MockNeteaseServer.SECRET));
        NeteaseMusicSource src = new NeteaseMusicSource(nc, http, new AudioCache(tmp.resolve(name + "/ncm"), AudioCache.DEFAULT_MAX_BYTES));
        List<String> notices = new CopyOnWriteArrayList<>();
        YuiSyncClient c = YuiSyncClient.builder().httpUrl(server.httpUrl()).username(name).joinHook(MojangJoinHook.DEV_SKIP)
                .audioOutput(MockAudioOutput::new).cacheDir(tmp.resolve(name + "/audio")).musicSource("netease", src)
                .notices(m -> {
                    notices.add(m);
                    System.out.println("[" + name + " 提示] " + m);
                }).build();
        return new Peer(c, nc, src, notices);
    }

    private static String healthOf(YuiSyncClient viewer, String username) {
        return viewer.rooms().snapshot().members().stream().filter(m -> m.username().equals(username))
                .map(RoomMember::playbackHealth).findFirst().orElse("?");
    }

    @Test
    void nonVipMemberIsMutedButKeepsRoomProgressThenResumesOnFreeTrack() throws Exception {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        try (ServerProcess server = ServerProcess.start(); MockNeteaseServer mock = new MockNeteaseServer()) {
            Peer a = peer(server, mock, http, "Alice", false);
            Peer b = peer(server, mock, http, "Bob", true);
            try (YuiSyncClient ca = a.client(); YuiSyncClient cb = b.client()) {
                ca.connect().get(15, TimeUnit.SECONDS);
                cb.connect().get(15, TimeUnit.SECONDS);
                RoomSnapshot room = ca.createRoom("网易云房", "PUBLIC").get(5, TimeUnit.SECONDS);
                cb.joinRoom(room.roomCode()).get(5, TimeUnit.SECONDS);

                TrackRef vip = a.netease().songDetail(1002).orElseThrow().ref();
                TrackRef copyright = a.netease().songDetail(1004).orElseThrow().ref();
                TrackRef free = a.netease().songDetail(1001).orElseThrow().ref();

                // ---- VIP 曲：Alice 静音、Bob 播放 ----
                ca.addTracks(List.of(vip, copyright)).get(5, TimeUnit.SECONDS);
                Await.until("Bob（VIP）播放", 8000, () -> cb.engine().state() == PlaybackState.PLAYING
                        && cb.engine().track() != null && cb.engine().track().trackId().equals("1002"));
                Await.until("Alice 静音降级", 8000, () -> ca.engine().state() == PlaybackState.UNAVAILABLE);
                Await.until("Alice 收到 VIP 提示", 3000, () -> a.notices().contains(Messages.UNAVAILABLE_VIP));
                Await.until("Bob 看到 Alice 上报 UNAVAILABLE_VIP", 5000, () -> healthOf(cb, "Alice").equals("UNAVAILABLE_VIP"));
                Await.until("Alice 看到 Bob READY", 5000, () -> healthOf(ca, "Bob").equals("READY"));
                long ver = ca.rooms().snapshot().timeline().stateVersion();
                double e1 = ca.rooms().expectedPositionMs();
                double playingStart = cb.engine().positionMs();
                Await.until("VIP 成员持续播出", 2000, () -> cb.engine().positionMs() - playingStart > 1350);
                double e2 = ca.rooms().expectedPositionMs();
                assertTrue(e2 - e1 > 1300, "静音期间房间进度照走：" + e1 + " → " + e2);
                assertEquals(ver, ca.rooms().snapshot().timeline().stateVersion(), "不可播不会改变房间时间轴");
                assertEquals(PlaybackState.UNAVAILABLE, ca.engine().state(), "不反复重试");
                assertTrue(mock.audio.requests.stream().noneMatch(r -> r.startsWith("steps-mono64")), "绝不拉取试听片段");
                assertEquals(1, a.notices().stream().filter(Messages.UNAVAILABLE_VIP::equals).count(), "同一首只提示一次");

                // ---- 无版权：两人都静音 ----
                ca.skip().get(5, TimeUnit.SECONDS);
                Await.until("双方无版权降级", 8000, () -> a.notices().contains(Messages.UNAVAILABLE_COPYRIGHT)
                        && b.notices().contains(Messages.UNAVAILABLE_COPYRIGHT));
                Await.until("无版权上报", 5000, () -> healthOf(ca, "Bob").equals("UNAVAILABLE_COPYRIGHT")
                        && healthOf(cb, "Alice").equals("UNAVAILABLE_COPYRIGHT"));

                // 全员不可播时补队：同曲不同 itemId 也要重新上报，服务端连续推进到免费曲。
                ca.addTracks(List.of(copyright, free)).get(5, TimeUnit.SECONDS);
                Await.until("双方播放免费曲", 8000, () -> ca.engine().state() == PlaybackState.PLAYING
                        && cb.engine().state() == PlaybackState.PLAYING
                        && ca.engine().track().trackId().equals("1001") && cb.engine().track().trackId().equals("1001"));
                Await.until("Alice 恢复 READY", 5000, () -> healthOf(cb, "Alice").equals("READY"));
                double startA = ca.engine().positionMs();
                double startB = cb.engine().positionMs();
                Await.until("免费曲双端已实际播出", 2000, () -> ca.engine().positionMs() - startA > 200
                        && cb.engine().positionMs() - startB > 200);
                double diff = Math.abs(ca.engine().positionMs() - cb.engine().positionMs());
                System.out.printf("切回免费曲后 A↔B 游标差 %.2fms%n", diff);
                assertTrue(diff < 100, "免费曲同步误差 " + diff);
                assertFalse(a.notices().contains(Messages.LOAD_FAILED));
            } finally {
                a.source().shutdown();
                b.source().shutdown();
            }
        } finally {
            http.shutdownNow();
        }
    }
}
