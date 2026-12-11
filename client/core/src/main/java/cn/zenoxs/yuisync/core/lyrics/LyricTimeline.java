package cn.zenoxs.yuisync.core.lyrics;

import java.util.List;

/** 按时间排序的不可变歌词时间轴，{@link #lineAt(long)} 二分查找当前行与下一行。 */
public final class LyricTimeline {
    public static final LyricTimeline EMPTY = new LyricTimeline(List.of());

    /**
     * @param index   当前行下标（还没到第一行时为 -1）
     * @param current 当前行（可空）
     * @param next    下一行（可空）
     */
    public record Position(int index, LyricLine current, LyricLine next) {
    }

    private final List<LyricLine> lines;

    public LyricTimeline(List<LyricLine> lines) {
        this.lines = List.copyOf(lines);
    }

    public List<LyricLine> lines() {
        return lines;
    }

    public boolean isEmpty() {
        return lines.isEmpty();
    }

    public Position lineAt(long positionMs) {
        int lo = 0;
        int hi = lines.size() - 1;
        int found = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (lines.get(mid).timeMs() <= positionMs) {
                found = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        LyricLine cur = found >= 0 ? lines.get(found) : null;
        LyricLine next = found + 1 < lines.size() ? lines.get(found + 1) : null;
        return new Position(found, cur, next);
    }
}
