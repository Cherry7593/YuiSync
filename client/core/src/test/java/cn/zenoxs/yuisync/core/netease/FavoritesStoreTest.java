package cn.zenoxs.yuisync.core.netease;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.netease.FavoritesStore.State;
import cn.zenoxs.yuisync.core.netease.FavoritesStore.View;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.testutil.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 我的收藏：真实文件读写，数据全部为模拟曲目。 */
class FavoritesStoreTest {
    private static final UUID ALICE = new UUID(1, 1);
    private static final UUID BOB = new UUID(2, 2);
    private static final String COVER = "https://p1.music.126.net/abc/1.jpg";

    @TempDir
    Path tmp;
    private final List<FavoritesStore> opened = new ArrayList<>();

    @AfterEach
    void close() {
        opened.forEach(FavoritesStore::close);
    }

    private FavoritesStore open() {
        FavoritesStore s = new FavoritesStore(tmp.resolve("fav"));
        opened.add(s);
        return s;
    }

    private static TrackRef song(String id) {
        return new TrackRef("netease", id, "歌" + id, List.of("歌手"), 200_000, COVER);
    }

    private static View loaded(FavoritesStore s, UUID account) throws InterruptedException {
        Await.until("收藏加载", 3000, () -> s.view(account).state() != State.LOADING);
        return s.view(account);
    }

    private static List<Long> ids(View v) {
        return v.tracks().stream().map(NeteaseTrack::id).toList();
    }

    private static String failure(CompletableFuture<Void> f) {
        return SyncException.describe(assertThrows(CompletionException.class, f::join));
    }

    @Test
    void survivesRestartNewestFirstAndIsolatedPerAccount() throws Exception {
        FavoritesStore a = open();
        assertTrue(loaded(a, ALICE).tracks().isEmpty());
        a.set(ALICE, song("1"), true).join();
        a.set(ALICE, song("2"), true).join();
        a.set(BOB, song("3"), true).join();
        a.set(ALICE, song("1"), false).join();
        a.set(ALICE, song("4"), true).join();

        FavoritesStore b = open();
        View alice = loaded(b, ALICE);
        assertEquals(List.of(4L, 2L), ids(alice));
        assertEquals(song("4"), alice.tracks().get(0).ref(), "重启后可原样点歌");
        assertEquals(List.of(3L), ids(loaded(b, BOB)));
    }

    @Test
    void sameSongIdIsStoredOnceEvenIfMetadataDiffers() throws Exception {
        FavoritesStore s = open();
        s.set(ALICE, song("186016"), true).join();
        TrackRef other = new TrackRef("netease", "00186016", "晴天 (Live)", List.of(), 111_000);
        s.set(ALICE, other, true).join();
        assertEquals(List.of(186016L), ids(s.view(ALICE)));
        assertTrue(s.view(ALICE).contains(other));
        s.set(ALICE, other, false).join();
        assertTrue(s.view(ALICE).tracks().isEmpty());
    }

    @Test
    void onlyNeteaseSongsCanBeSaved() {
        FavoritesStore s = open();
        for (TrackRef bad : List.of(new TrackRef("test", "1", "t", List.of(), 1000), song("abc"), song("0"), song("+1"), song("１"), song("00000000000000000001"),
                song("9999999999999999999"))) {
            assertEquals(0, FavoritesStore.songId(bad));
            assertEquals(Messages.Favorites.SAVE_FAILED, failure(s.set(ALICE, bad, true)));
        }
        assertEquals(0, FavoritesStore.songId(null));
        assertFalse(Files.exists(tmp.resolve("fav")));
    }

    @Test
    void queuedWritesKeepOrderDoNotBlockAndFinishOnClose() throws Exception {
        ExecutorService io = Executors.newSingleThreadExecutor();
        CountDownLatch disk = new CountDownLatch(1);
        io.execute(() -> {
            try {
                disk.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        FavoritesStore s = new FavoritesStore(tmp.resolve("fav"), io);
        opened.add(s);
        List<CompletableFuture<Void>> all = new ArrayList<>();
        for (int i = 1; i <= 20; i++) all.add(s.set(ALICE, song("" + i), true));
        for (int i = 1; i <= 19; i++) all.add(s.set(ALICE, song("" + i), false));
        all.add(s.set(ALICE, song("7"), true));
        assertTrue(all.stream().noneMatch(CompletableFuture::isDone));
        assertEquals(State.LOADING, s.view(ALICE).state(), "磁盘卡住时读取视图不阻塞");
        disk.countDown();
        s.close();
        assertTrue(all.stream().allMatch(CompletableFuture::isDone));
        assertEquals(List.of(7L, 20L), ids(loaded(open(), ALICE)));
        assertEquals(Messages.Favorites.SAVE_FAILED, failure(s.set(ALICE, song("8"), true)), "关闭后明确失败");
        try (var files = Files.list(tmp.resolve("fav"))) {
            assertEquals(1, files.count(), "不残留临时文件");
        }
    }

    @Test
    void unreadableFileIsNeverOverwrittenAndRecoversAfterRepair() throws Exception {
        String valid = "{\"id\":\"1\",\"title\":\"a\",\"artists\":[],\"durationMs\":1000}";
        for (String broken : List.of("", "{\"version\":1,\"tracks\":[" + valid, "[]", "{\"version\":2,\"tracks\":[]}",
                "{\"version\":1.5,\"tracks\":[]}", "{\"version\":4294967297,\"tracks\":[]}", "{\"version\":\"1\",\"tracks\":[]}",
                "{'version':1,'tracks':[]}", "{\"version\":1,\"tracks\":[]} x",
                "{\"version\":1,\"tracks\":[" + valid.replace("1000", "1000.5") + "]}", "{\"version\":1}", "{\"version\":1,\"tracks\":[" + valid + ",{\"id\":\"x\",\"title\":\"b\",\"artists\":[],\"durationMs\":1}]}")) {
            FavoritesStore s = open();
            Path file = s.file(ALICE);
            Files.createDirectories(file.getParent());
            Files.writeString(file, broken);
            assertEquals(State.FAILED, loaded(s, ALICE).state(), broken);
            assertEquals(Messages.Favorites.READ_FAILED, failure(s.set(ALICE, song("9"), true)));
            assertEquals(broken, Files.readString(file), "坏文件原样保留");
            s.set(BOB, song("3"), true).join();

            Files.writeString(file, "{\"version\":1,\"tracks\":[" + valid + "]}");
            s.retryFailed(ALICE);
            assertEquals(List.of(1L), ids(loaded(s, ALICE)));
        }
    }

    @Test
    void fileBrokenWhileRunningIsNotOverwritten() throws Exception {
        FavoritesStore s = open();
        s.set(ALICE, song("1"), true).join();
        Files.writeString(s.file(ALICE), "{oops");
        assertEquals(Messages.Favorites.READ_FAILED, failure(s.set(ALICE, song("2"), true)));
        assertEquals("{oops", Files.readString(s.file(ALICE)));
    }

    @Test
    void failedSaveLeavesFavoritesUnchangedAndCanBeRetried() throws Exception {
        // 目录是悬空链接：读取视为空，创建目录必然失败。
        Path dir = tmp.resolve("fav");
        Files.createSymbolicLink(dir, tmp.resolve("missing"));
        FavoritesStore s = open();
        assertEquals(Messages.Favorites.SAVE_FAILED, failure(s.set(ALICE, song("1"), true)));
        assertEquals(State.READY, s.view(ALICE).state());
        assertFalse(s.view(ALICE).contains(song("1")), "没存上就不显示已收藏");
        Files.delete(dir);
        s.set(ALICE, song("1"), true).join();
        assertEquals(List.of(1L), ids(loaded(open(), ALICE)));
    }

    @Test
    void neverPersistsLinksOrAudioAddresses() throws Exception {
        FavoritesStore s = open();
        List<String> covers = List.of("https://m701.music.126.net/x/song.mp3", "https://m701.music.126.net/x/song.mp3?a=.jpg",
                "https://m701.music.126.net/x/song.mp3#.jpg", "https://evil.example/a.jpg", "https://p1.music.126.net/a.jpg?MUSIC_U=secret.jpg");
        for (int i = 0; i < covers.size(); i++) {
            s.set(ALICE, new TrackRef("netease", "" + (i + 1), "歌 https://m701.music.126.net/x/song.mp3",
                    List.of("https://evil.example/a"), 1000, covers.get(i)), true).join();
        }
        String json = Files.readString(s.file(ALICE));
        assertFalse(json.contains("http") || json.contains("mp3") || json.contains("MUSIC_U"), json);
        for (NeteaseTrack t : s.view(ALICE).tracks()) {
            assertEquals("歌", t.ref().title());
            assertNull(t.ref().coverUrl());
        }
        for (String text : List.of("MUSIC_U=secret", "//m701.music.126.net/x/song.mp3", "m701.music.126.net/x/song.mp3", "__csrf=secret")) {
            s.set(ALICE, new TrackRef("netease", "20", text, List.of(text, "歌手"), 1000,
                    "https://p1.music.126.net/MUSIC_U=secret/1.jpg"), true).join();
            String saved = Files.readString(s.file(ALICE));
            assertFalse(saved.contains("secret") || saved.contains("126.net"), saved);
            assertEquals(List.of("歌手"), s.view(ALICE).tracks().get(0).ref().artists());
            s.set(ALICE, song("20"), false).join();
        }
        s.set(ALICE, new TrackRef("netease", "21", "Love//Hate Vol.1", List.of(), 1000), true).join();
        assertEquals("Love//Hate Vol.1", s.view(ALICE).tracks().get(0).ref().title(), "普通歌名不误伤");
        s.set(ALICE, song("9"), true).join();
        assertEquals(COVER, s.view(ALICE).tracks().get(0).ref().coverUrl(), "正常封面保留");
    }
}
