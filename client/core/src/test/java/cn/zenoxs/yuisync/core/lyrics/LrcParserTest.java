package cn.zenoxs.yuisync.core.lyrics;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LrcParserTest {

    @Test
    void parsesAllCommonTimestampFormsAndMultiStampLines() {
        String lrc = String.join("\n",
                "[ti:晴天]", "[ar:周杰伦]", "[by:]",
                "[00:01.5]一位小数",
                "[00:02.25]两位小数",
                "[00:03.125]三位小数",
                "[00:04]无小数",
                "[00:05:50]冒号分隔",
                "[01:00.00][00:30.00] [02:15.10]副歌",
                "{\"t\":0,\"c\":[{\"tx\":\"作曲: \"}]}",
                "[00:40.00]",
                "没有时间戳的行");
        List<LyricLine> l = LrcParser.parse(lrc);
        assertEquals(List.of(1500L, 2250L, 3125L, 4000L, 5500L, 30_000L, 40_000L, 60_000L, 135_100L),
                l.stream().map(LyricLine::timeMs).toList());
        assertEquals("副歌", l.get(5).text());
        assertEquals("副歌", l.get(8).text());
        assertEquals("", l.get(6).text(), "空行保留为间奏（清空显示）");
    }

    @Test
    void lineAtReturnsCurrentAndNextWithBinarySearch() {
        LyricTimeline t = new LyricTimeline(LrcParser.parse("[00:01.00]a\n[00:02.00]b\n[00:03.00]c"));
        LyricTimeline.Position before = t.lineAt(999);
        assertEquals(-1, before.index());
        assertNull(before.current());
        assertEquals("a", before.next().text());
        assertEquals("a", t.lineAt(1000).current().text(), "恰好在时间戳上即为当前行");
        assertEquals("b", t.lineAt(1000).next().text());
        assertEquals("b", t.lineAt(2999).current().text());
        LyricTimeline.Position end = t.lineAt(99_999);
        assertEquals("c", end.current().text());
        assertNull(end.next());
        assertTrue(LyricTimeline.EMPTY.lineAt(5).current() == null && LyricTimeline.EMPTY.isEmpty());
    }

    @Test
    void offsetTagShiftsAllLines() {
        List<LyricLine> l = LrcParser.parse("[offset:+500]\n[00:02.00]提前半秒\n[00:00.20]不为负");
        assertEquals(0, l.get(0).timeMs());
        assertEquals(1500, l.get(1).timeMs());
    }

    @Test
    void mergesTranslationWithinTolerance() {
        LyricTimeline t = LrcParser.merge("[00:01.00]Hello\n[00:05.00]World\n[00:09.00]",
                "[by:译者]\n[00:01.02]你好\n[00:05.20]太远不配对\n[00:09.00]空行不配");
        assertEquals("你好", t.lines().get(0).translation());
        assertNull(t.lines().get(1).translation());
        assertNull(t.lines().get(2).translation());
        assertTrue(LrcParser.merge("", "").isEmpty());
    }
}
