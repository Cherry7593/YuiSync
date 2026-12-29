package cn.zenoxs.yuisync.core.ui;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 小窗口布局：不越界、不重叠。宽度取自原版字体下的中文按钮（每字 9px）。 */
class RoomLayoutTest {
    private static void inside(Rect outer, Rect r) {
        assertTrue(r.w() > 0 && r.x() >= outer.x() && r.right() <= outer.right() && r.y() >= outer.y() && r.bottom() <= outer.bottom(),
                r + " 超出 " + outer);
    }

    @Test
    void tabsWrapInsteadOfOverflowing() {
        List<Integer> widths = List.of(47, 48, 48, 53, 48);
        assertEquals(1, rows(RoomLayout.tabs(10, 5, 300, 15, widths)));
        assertEquals(2, rows(RoomLayout.tabs(10, 5, 155, 15, widths)), "427 宽窗口的中栏");
        for (int w = 48; w <= 300; w++) { // 48 = GUI 320 宽时的中栏
            List<Rect> tabs = RoomLayout.tabs(10, 5, w, 15, widths);
            for (int i = 0; i < tabs.size(); i++) {
                inside(new Rect(10, 5, w, 75), tabs.get(i));
                if (i > 0) assertTrue(tabs.get(i).x() >= tabs.get(i - 1).right() || tabs.get(i).y() >= tabs.get(i - 1).bottom());
            }
        }
    }

    private static long rows(List<Rect> tabs) {
        return tabs.stream().map(Rect::y).distinct().count();
    }

    @Test
    void playerActionsFitTheNarrowestColumnWithFullLabels() {
        for (int w = 112; w <= 200; w++) {
            RoomLayout.PlayerActions a = RoomLayout.playerActions(10, 0, w, 54 + 14, 36 + 14);
            inside(new Rect(10, 0, w, 16), a.loop());
            inside(new Rect(10, 0, w, 16), a.favorite());
            assertTrue(a.loop().right() < a.favorite().x());
            assertTrue(a.loop().w() >= 54 + 6 && a.favorite().w() >= 36 + 6, "文字不被截断：" + a);
        }
    }

    @Test
    void favoriteRowKeepsButtonsReachableAtAnyWidth() {
        for (int w = 38; w <= 400; w++) {
            for (int addW : new int[]{32, 41}) {
                RoomLayout.FavoriteRow r = RoomLayout.favoriteRow(10, 20, w, addW);
                inside(r.row(), r.text());
                inside(r.row(), r.add());
                inside(r.row(), r.remove());
                assertTrue(r.add().right() <= r.remove().x());
                assertTrue(r.text().right() <= r.add().x() || r.text().bottom() <= r.add().y());
                assertTrue(r.add().w() >= 24, "「点歌」完整显示");
            }
        }
    }
}
