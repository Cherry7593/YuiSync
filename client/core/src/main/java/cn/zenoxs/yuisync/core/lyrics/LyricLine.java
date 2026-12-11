package cn.zenoxs.yuisync.core.lyrics;

/**
 * 一行歌词。
 *
 * @param translation 中文翻译（无翻译为 null）
 */
public record LyricLine(long timeMs, String text, String translation) {
}
