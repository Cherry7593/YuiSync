package cn.zenoxs.yuisync.core.lyrics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LRC 解析：支持 {@code [mm:ss]} / {@code [mm:ss.x]} / {@code [mm:ss.xx]} / {@code [mm:ss.xxx]} / {@code [mm:ss:xx]}、
 * 同一行多个时间戳、{@code [offset:±ms]}；忽略 {@code [ar:]} 等元数据与网易云 JSON 格式的制作人员行。
 */
public final class LrcParser {
    private static final Pattern TIME = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
    private static final Pattern OFFSET = Pattern.compile("(?i)^\\s*\\[offset:\\s*([+-]?\\d+)\\s*]\\s*$");
    /** 原文与翻译时间戳的匹配容差（网易云翻译行偶有 10ms 级偏差）。 */
    private static final long MERGE_TOLERANCE_MS = 30;

    private LrcParser() {
    }

    public static List<LyricLine> parse(String lrc) {
        List<LyricLine> out = new ArrayList<>();
        if (lrc == null || lrc.isBlank()) return out;
        long offset = 0;
        for (String raw : lrc.split("\\r?\\n|\\r")) {
            Matcher om = OFFSET.matcher(raw);
            if (om.matches()) offset = Long.parseLong(om.group(1));
        }
        for (String raw : lrc.split("\\r?\\n|\\r")) {
            String line = raw.strip();
            List<Long> times = new ArrayList<>();
            int pos = 0;
            Matcher m = TIME.matcher(line);
            while (m.find(pos) && m.start() == pos) {
                times.add(toMs(m));
                pos = m.end();
                while (pos < line.length() && line.charAt(pos) == ' ') pos++;
            }
            if (times.isEmpty()) continue;
            String text = line.substring(pos).strip();
            for (long t : times) out.add(new LyricLine(Math.max(0, t - offset), text, null));
        }
        out.sort(Comparator.comparingLong(LyricLine::timeMs));
        return out;
    }

    private static long toMs(Matcher m) {
        long min = Long.parseLong(m.group(1));
        long sec = Long.parseLong(m.group(2));
        String frac = m.group(3);
        long ms = 0;
        if (frac != null) {
            ms = switch (frac.length()) {
                case 1 -> Long.parseLong(frac) * 100;
                case 2 -> Long.parseLong(frac) * 10;
                default -> Long.parseLong(frac);
            };
        }
        return min * 60_000 + sec * 1000 + ms;
    }

    /** 解析原文并按时间戳合并中文翻译。 */
    public static LyricTimeline merge(String original, String translation) {
        List<LyricLine> orig = parse(original);
        List<LyricLine> trans = parse(translation);
        if (trans.isEmpty()) return new LyricTimeline(orig);
        TreeMap<Long, String> byTime = new TreeMap<>();
        for (LyricLine t : trans) if (!t.text().isEmpty()) byTime.putIfAbsent(t.timeMs(), t.text());
        List<LyricLine> out = new ArrayList<>(orig.size());
        for (LyricLine l : orig) {
            String tr = null;
            Long floor = byTime.floorKey(l.timeMs());
            Long ceil = byTime.ceilingKey(l.timeMs());
            Long best = null;
            if (floor != null && l.timeMs() - floor <= MERGE_TOLERANCE_MS) best = floor;
            if (ceil != null && ceil - l.timeMs() <= MERGE_TOLERANCE_MS
                    && (best == null || ceil - l.timeMs() < l.timeMs() - best)) best = ceil;
            if (best != null && !l.text().isEmpty()) tr = byTime.get(best);
            out.add(new LyricLine(l.timeMs(), l.text(), tr));
        }
        return new LyricTimeline(out);
    }
}
