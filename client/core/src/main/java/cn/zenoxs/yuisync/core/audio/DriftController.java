package cn.zenoxs.yuisync.core.audio;

/**
 * 漂移分级校准（docs/PROTOCOL.md §4.3）：
 * <ul>
 *   <li>{@code |delta| < 80ms}：不干预；</li>
 *   <li>{@code 80–350ms}：连续 2 次同向超限才做一次平滑重定位（防抖）；</li>
 *   <li>{@code > 350ms}：立即对齐。</li>
 * </ul>
 * {@code delta = expected - actual}（正数表示本机落后）。切歌 / Seek 时调用 {@link #reset()}。非线程安全。
 */
public final class DriftController {
    public static final double IGNORE_MS = 80;
    public static final double HARD_MS = 350;
    public static final int CONFIRM = 2;

    public enum Action { NONE, SOFT_RESYNC, HARD_RESYNC }

    public record Decision(Action action, double deltaMs) {
    }

    private int streak;
    private int streakSign;

    public Decision evaluate(double expectedMs, double actualMs) {
        double delta = expectedMs - actualMs;
        double abs = Math.abs(delta);
        if (abs < IGNORE_MS) {
            reset();
            return new Decision(Action.NONE, delta);
        }
        if (abs > HARD_MS) {
            reset();
            return new Decision(Action.HARD_RESYNC, delta);
        }
        int sign = delta > 0 ? 1 : -1;
        if (sign == streakSign) {
            streak++;
        } else {
            streakSign = sign;
            streak = 1;
        }
        if (streak >= CONFIRM) {
            reset();
            return new Decision(Action.SOFT_RESYNC, delta);
        }
        return new Decision(Action.NONE, delta);
    }

    public void reset() {
        streak = 0;
        streakSign = 0;
    }

    public int streak() {
        return streak;
    }
}
