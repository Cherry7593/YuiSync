package cn.zenoxs.yuisync.core.ui;

import cn.zenoxs.yuisync.core.lyrics.LyricLine;
import cn.zenoxs.yuisync.core.lyrics.LyricTimeline;

/**
 * 房间页「当前高亮行 + 下一行」与 HUD「当前一行」的歌词展示逻辑。空行（间奏）不显示文字；未到第一行时只预告下一行。
 *
 * @param current     当前行文本（无则 null）
 * @param translation 当前行翻译（无则 null）
 * @param next        下一句非空歌词（无则 null）
 * @param index       当前行下标（未开始为 -1），用于检测换行以做轻微的淡入
 */
public record LyricDisplay(String current, String translation, String next, int index) {
    public static final LyricDisplay NONE = new LyricDisplay(null, null, null, -1);

    public static LyricDisplay at(LyricTimeline timeline, double positionMs) {
        if (timeline == null || timeline.isEmpty() || Double.isNaN(positionMs)) return NONE;
        LyricTimeline.Position p = timeline.lineAt((long) positionMs);
        LyricLine cur = p.current();
        String text = cur == null || cur.text().isBlank() ? null : cur.text();
        String tr = text == null || cur.translation() == null || cur.translation().isBlank() ? null : cur.translation();
        String next = null;
        for (int i = p.index() + 1; i < timeline.lines().size(); i++) {
            String t = timeline.lines().get(i).text();
            if (!t.isBlank()) {
                next = t;
                break;
            }
        }
        return new LyricDisplay(text, tr, next, p.index());
    }

    /** HUD 只显示一行：优先当前行，否则（前奏）留空。 */
    public String hudLine() {
        return current;
    }
}
