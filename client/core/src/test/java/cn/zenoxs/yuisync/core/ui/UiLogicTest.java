package cn.zenoxs.yuisync.core.ui;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.audio.TrackUnavailableException;
import cn.zenoxs.yuisync.core.config.YuiSyncConfig.HudAnchor;
import cn.zenoxs.yuisync.core.config.YuiSyncConfig.Theme;
import cn.zenoxs.yuisync.core.lyrics.LrcParser;
import cn.zenoxs.yuisync.core.lyrics.LyricTimeline;
import cn.zenoxs.yuisync.core.model.PlaybackTimeline;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.RoomMember;
import cn.zenoxs.yuisync.core.model.RoomPermissions;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.room.StreamShareStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 歌词展示、HUD 布局与显示条件、房间权限 / 状态标签、配色、滑块换算等纯逻辑。 */
class UiLogicTest {
    private static final TrackRef SUNNY = new TrackRef("netease", "186016", "晴天", List.of("周杰伦"), 269_000);

    // ---------------- 歌词 ----------------

    @Test
    void lyricDisplayShowsCurrentTranslationAndNextNonBlankLine() {
        LyricTimeline t = LrcParser.merge("""
                [00:01.00]故事的小黄花
                [00:05.00]
                [00:08.00]从出生那年就飘着
                """, "[00:01.00]Little yellow flowers");
        LyricDisplay before = LyricDisplay.at(t, 200);
        assertNull(before.current(), "前奏不显示当前行");
        assertEquals("故事的小黄花", before.next(), "前奏预告第一句");

        LyricDisplay first = LyricDisplay.at(t, 1500);
        assertEquals("故事的小黄花", first.current());
        assertEquals("Little yellow flowers", first.translation());
        assertEquals("从出生那年就飘着", first.next(), "下一行跳过间奏空行");
        assertEquals("故事的小黄花", first.hudLine());

        LyricDisplay gap = LyricDisplay.at(t, 6000);
        assertNull(gap.current(), "间奏空行不显示文字");
        assertEquals(1, gap.index());

        LyricDisplay last = LyricDisplay.at(t, 99_000);
        assertEquals("从出生那年就飘着", last.current());
        assertNull(last.next());
        assertSame(LyricDisplay.NONE, LyricDisplay.at(LyricTimeline.EMPTY, 1000));
        assertSame(LyricDisplay.NONE, LyricDisplay.at(t, Double.NaN));
    }

    @Test
    void lyricsCacheLoadsInBackgroundOnceAndTreatsFailureAsEmpty() throws Exception {
        BlockingQueue<Runnable> bg = new ArrayBlockingQueue<>(8);
        AtomicInteger loads = new AtomicInteger();
        LyricsCache cache = new LyricsCache(tr -> {
            loads.incrementAndGet();
            if (tr.trackId().equals("bad")) throw new IllegalStateException("网络错误");
            return LrcParser.merge("[00:01.00]hi", "");
        }, bg::add, 4);
        assertTrue(cache.get(SUNNY).isEmpty(), "渲染线程不等待加载");
        assertTrue(cache.get(SUNNY).isEmpty());
        assertEquals(1, bg.size(), "加载中不重复提交");
        bg.poll(1, TimeUnit.SECONDS).run();
        assertEquals(1, cache.get(SUNNY).lines().size());
        TrackRef bad = new TrackRef("netease", "bad", "x", List.of(), 1000);
        cache.get(bad);
        bg.poll(1, TimeUnit.SECONDS).run();
        assertTrue(cache.get(bad).isEmpty());
        assertEquals(2, loads.get(), "失败结果也缓存，不反复请求");
    }

    @Test
    void clockFormat() {
        assertEquals("0:00", TimeFormat.clock(-5));
        assertEquals("1:24", TimeFormat.clock(84_900));
        assertEquals("4:29", TimeFormat.clock(269_000));
        assertEquals("1:02:03", TimeFormat.clock(3_723_000));
        assertEquals("0:00", TimeFormat.clock(Double.NaN));
    }

    // ---------------- HUD ----------------

    @Test
    void hudPlacementRespectsAnchorScaleAndAvoidsHotbarAndCrosshair() {
        Rect tr = HudLayout.place(HudAnchor.TOP_RIGHT, 480, 270, 150, 34, 1.0);
        assertEquals(new Rect(480 - 6 - 150, 6, 150, 34), tr);
        Rect tl = HudLayout.place(HudAnchor.TOP_LEFT, 480, 270, 150, 34, 1.4);
        assertEquals(6, tl.x());
        assertEquals(210, tl.w(), "缩放后宽度");
        assertEquals(48, tl.h());

        // 宽屏底角不与物品栏水平重叠：贴底
        Rect br = HudLayout.place(HudAnchor.BOTTOM_RIGHT, 640, 360, 150, 34, 1.0);
        assertEquals(360 - 6 - 34, br.y());
        // 窄屏底角与物品栏水平重叠：抬到状态栏上方
        Rect blNarrow = HudLayout.place(HudAnchor.BOTTOM_LEFT, 320, 240, 150, 34, 1.0);
        int hotbarL = (320 - 182) / 2;
        assertTrue(blNarrow.x() < hotbarL + 182 && blNarrow.right() > hotbarL);
        assertTrue(blNarrow.bottom() <= 240 - 62, "不压物品栏、血量与饥饿条");

        // 极小窗口也不压准星
        for (HudAnchor a : HudAnchor.values()) {
            Rect r = HudLayout.place(a, 200, 120, 150, 34, 1.4);
            boolean crosshair = r.contains(100, 60);
            assertFalse(crosshair, a + " 不能盖住准星");
        }
    }

    @Test
    void hudVisibleOnlyWhenEnabledAndPlayingOrOnline() {
        assertTrue(HudLayout.visible(true, true, false, false, false));
        assertTrue(HudLayout.visible(true, false, true, false, false), "在线房间里暂停也显示");
        assertFalse(HudLayout.visible(true, false, false, false, false), "私人房间空闲不显示");
        assertFalse(HudLayout.visible(false, true, true, false, false), "关闭 HUD");
        assertFalse(HudLayout.visible(true, true, true, true, false), "F1 隐藏界面");
        assertFalse(HudLayout.visible(true, true, true, false, true), "已打开 YuiSync 界面");
    }

    // ---------------- 房间派生状态 ----------------

    private static RoomSnapshot online(String host, RoomPermissions perms, String vis, List<RoomMember> members) {
        return new RoomSnapshot("r1", "ABC234", "建筑摸鱼电台", false, host, members, List.of(), 1,
                PlaybackTimeline.stopped(1, 0), vis, perms);
    }

    @Test
    void permissionsFollowHostAndRoomToggles() {
        RoomSnapshot s = online("host", RoomPermissions.DEFAULT, "FRIENDS", List.of());
        assertTrue(RoomView.isHost(s, "host"));
        assertTrue(RoomView.canControl(s, "host"));
        assertFalse(RoomView.canControl(s, "guest"), "默认成员不可控播");
        assertTrue(RoomView.canQueue(s, "guest"), "默认成员可点歌");
        assertFalse(RoomView.canControl(s, null), "未鉴权视为普通成员");

        RoomSnapshot open = s.withSettings(null, null, new RoomPermissions(false, true));
        assertTrue(RoomView.canControl(open, "guest"));
        assertFalse(RoomView.canQueue(open, "guest"));

        RoomSnapshot local = new RoomSnapshot("local", "", "私人房间", true, "local", List.of(), List.of(), 0,
                PlaybackTimeline.stopped(0, 0));
        assertEquals("PRIVATE", local.visibility());
        assertTrue(RoomView.canControl(local, null), "私人房间自己说了算");

        QueueItem mine = new QueueItem("q1", SUNNY, "guest", "Guest", 0);
        QueueItem other = new QueueItem("q2", SUNNY, "someone", "Someone", 0);
        assertTrue(RoomView.canRemove(s, mine, "guest"), "点歌人可移除自己点的");
        assertFalse(RoomView.canRemove(s, other, "guest"));
        assertTrue(RoomView.canRemove(s, other, "host"));
    }

    @Test
    void labelsForVisibilityMembersBadgeAndDegrade() {
        assertEquals("私人", RoomView.visibilityTag("PRIVATE"));
        assertEquals("好友可见", RoomView.visibilityTag("FRIENDS"));
        assertEquals("公开", RoomView.visibilityTag("PUBLIC"));

        assertEquals("同步中", RoomView.memberStatus(new RoomMember("a", "A", true, "READY", "ONLINE", 0)));
        assertEquals("缓冲中", RoomView.memberStatus(new RoomMember("a", "A", false, "BUFFERING", "ONLINE", 0)));
        assertEquals("重连中", RoomView.memberStatus(new RoomMember("a", "A", false, "READY", "RECONNECTING", 0)));
        assertEquals("无VIP", RoomView.memberStatus(new RoomMember("a", "A", false, "UNAVAILABLE_VIP", "ONLINE", 0)));
        assertEquals("无版权", RoomView.memberStatus(new RoomMember("a", "A", false, "UNAVAILABLE_COPYRIGHT", "ONLINE", 0)));

        RoomMember a = new RoomMember("a", "A", true, "READY", "ONLINE", 0);
        RoomMember b = new RoomMember("b", "B", false, "READY", "ONLINE", 0);
        RoomMember c = new RoomMember("c", "C", false, "READY", "ONLINE", 0);
        assertNull(RoomView.listenersBadge(online("a", null, null, List.of(a))), "一个人不显示角标");
        assertEquals("3 人一起听", RoomView.listenersBadge(online("a", null, null, List.of(a, b, c))));

        assertEquals(Messages.UNAVAILABLE_VIP, RoomView.degradeNotice(PlaybackState.UNAVAILABLE,
                new TrackUnavailableException(TrackUnavailableException.Reason.VIP, "vip")));
        assertEquals(Messages.UNAVAILABLE_COPYRIGHT, RoomView.degradeNotice(PlaybackState.UNAVAILABLE, null));
        assertEquals(Messages.LOAD_FAILED, RoomView.degradeNotice(PlaybackState.ERROR, null));
        assertNull(RoomView.degradeNotice(PlaybackState.PLAYING, null));

        // 同房共享音源
        RoomMember shared = new RoomMember("a", "A", false, "READY", "ONLINE", 0, false, true);
        assertEquals("共享音源", RoomView.memberStatus(shared));
        assertFalse(RoomView.memberDegraded(shared));
        var vip = new TrackUnavailableException(TrackUnavailableException.Reason.VIP, "vip");
        var lost = new cn.zenoxs.yuisync.core.audio.SharedStreamException("sh_1");
        assertEquals("正在通过同房成员共享音源播放", RoomView.degradeNotice(PlaybackState.PLAYING, null, StreamShareStatus.PLAYING));
        assertEquals("共享音源暂时不可用，已静音同步房间进度", RoomView.degradeNotice(PlaybackState.UNAVAILABLE, vip, StreamShareStatus.FAILED));
        assertEquals("共享音源暂时不可用，已静音同步房间进度", RoomView.degradeNotice(PlaybackState.ERROR, lost, StreamShareStatus.FAILED));
        assertEquals("当前歌曲需要网易云 VIP，已静音同步房间进度", RoomView.degradeNotice(PlaybackState.UNAVAILABLE, vip, StreamShareStatus.NONE));
        assertEquals(Messages.LOAD_FAILED, RoomView.degradeNotice(PlaybackState.ERROR, null, StreamShareStatus.NONE));
        assertNull(RoomView.degradeNotice(PlaybackState.PLAYING, null, StreamShareStatus.NONE));
        assertNull(RoomView.degradeNotice(PlaybackState.BUFFERING, null, StreamShareStatus.PLAYING));
        assertEquals("晴天 · 周杰伦", RoomView.titleLine(SUNNY));
    }

    @Test
    void coverDownloadsOnlyFromNeteaseCdn() {
        assertTrue(CoverHosts.allowed("https://p4.music.126.net/ZGffiDQZrGj5s_hnR1CNbg==/109951165566379710.jpg"));
        assertTrue(CoverHosts.allowed("https://p1.music.126.net/a.jpg?param=160y160"));
        assertFalse(CoverHosts.allowed("http://p4.music.126.net/a.jpg"), "必须 https");
        assertFalse(CoverHosts.allowed("https://evil.example.com/a.jpg"), "其他成员点歌带的任意主机不下载（防 IP 收集）");
        assertFalse(CoverHosts.allowed("https://p4.music.126.net.evil.com/a.jpg"));
        assertFalse(CoverHosts.allowed("https://music.126.net@evil.com/a.jpg"));
        assertFalse(CoverHosts.allowed("https://p4.music.126.net:8443/a.jpg"));
        assertFalse(CoverHosts.allowed(null));
        assertFalse(CoverHosts.allowed("not a url"));
    }

    // ---------------- 配色与滑块 ----------------

    @Test
    void paletteMatchesDesignSpec() {
        Palette d = Palette.of(Theme.DARK);
        assertEquals(0xFF14161A, d.bg());
        assertEquals(0xFF1C1F26, d.surface());
        assertEquals(0xFF232731, d.hover());
        assertEquals(0xFF2A2F3A, d.border());
        assertEquals(0xFFF2F4F8, d.text());
        assertEquals(0xFF9AA3B2, d.textDim());
        assertEquals(0xFFE88B5A, d.accent());
        Palette l = Palette.of(Theme.LIGHT);
        assertEquals(0xFFF6F7F9, l.bg());
        assertEquals(0xFFFFFFFF, l.surface());
        assertEquals(0xFFF0F2F6, l.hover());
        assertEquals(0xFFE2E6ED, l.border());
        assertEquals(0xFF181B20, l.text());
        assertEquals(0xFF667085, l.textDim());
        assertEquals(0xFFD9723F, l.accent());

        assertEquals(0x80E88B5A, Palette.alpha(0xFFE88B5A, 0.5) & 0xFFFFFFFF);
        assertEquals(0xFF1C1F26, Palette.mix(0xFF1C1F26, 0xFF232731, 0));
        assertEquals(0xFF232731, Palette.mix(0xFF1C1F26, 0xFF232731, 1));
    }

    @Test
    void sliderStepsSnapAndClamp() {
        assertEquals(1.05, Steps.value(Steps.fraction(1.04, 0.7, 1.4), 0.7, 1.4, 0.05), 1e-9);
        assertEquals(0.7, Steps.value(-1, 0.7, 1.4, 0.05), 1e-9);
        assertEquals(1.4, Steps.value(2, 0.7, 1.4, 0.05), 1e-9);
        assertEquals(37, Steps.value(0.37, 0, 100, 1), 1e-9);
        assertEquals(2, Steps.cachePresetIndex(500));
        assertEquals("500 MB", Steps.cacheLabel(500));
        assertEquals("2 GB", Steps.cacheLabel(2048));
    }
}
