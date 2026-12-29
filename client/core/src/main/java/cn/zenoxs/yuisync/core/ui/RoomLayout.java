package cn.zenoxs.yuisync.core.ui;

import java.util.ArrayList;
import java.util.List;

/** 房间页在小窗口下需要换行 / 收缩的局部布局，纯函数便于测试。 */
public final class RoomLayout {
    /** 收藏行窄于该宽度时，按钮换到歌名下方。 */
    static final int ROW_SINGLE_MIN = 120;
    private static final int GAP = 4;
    private static final int BTN_H = 16;

    private RoomLayout() {
    }

    /** 标签页从左到右排，放不下就换行；单个标签比整行还宽时压到行宽。 */
    public static List<Rect> tabs(int x, int y, int maxW, int rowH, List<Integer> widths) {
        List<Rect> out = new ArrayList<>();
        int cx = x;
        int cy = y;
        for (int natural : widths) {
            int w = Math.min(natural, maxW);
            if (cx > x && cx + w > x + maxW) {
                cx = x;
                cy += rowH;
            }
            out.add(new Rect(cx, cy, w, rowH));
            cx += w;
        }
        return out;
    }

    /** 播放区的「单曲循环」与「收藏」同排居中；放不下时两边一起压缩内边距。 */
    public record PlayerActions(Rect loop, Rect favorite) {
    }

    public static PlayerActions playerActions(int x, int y, int maxW, int loopW, int favoriteW) {
        int over = Math.max(0, loopW + GAP + favoriteW - maxW);
        int fw = favoriteW - over / 2;
        int lw = loopW - (over - over / 2);
        int left = x + (maxW - lw - GAP - fw) / 2;
        return new PlayerActions(new Rect(left, y, lw, BTN_H), new Rect(left + lw + GAP, y, fw, BTN_H));
    }

    /** 收藏列表的一行：{@code text} 为歌名区域。 */
    public record FavoriteRow(Rect row, Rect text, Rect add, Rect remove) {
    }

    public static FavoriteRow favoriteRow(int x, int y, int w, int addW) {
        if (w >= ROW_SINGLE_MIN) {
            Rect remove = new Rect(x + w - 4 - 14, y + 4, 14, 14);
            Rect add = new Rect(remove.x() - GAP - addW, y + 3, addW, BTN_H);
            return new FavoriteRow(new Rect(x, y, w, 22), new Rect(x + GAP, y + 7, add.x() - 6 - x - GAP, 8), add, remove);
        }
        Rect remove = new Rect(x + w - 12, y + 16, 12, 14);
        int aw = Math.min(addW, remove.x() - 2 - x);
        Rect add = new Rect(remove.x() - 2 - aw, y + 15, aw, BTN_H);
        return new FavoriteRow(new Rect(x, y, w, 33), new Rect(x + 2, y + 4, w - 4, 8), add, remove);
    }
}
