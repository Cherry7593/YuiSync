package cn.zenoxs.yuisync.core.audio;

import java.io.IOException;

/**
 * 本机无法合法获取该曲目的完整音频——温和降级为 UNAVAILABLE（本地静音、房间进度照走），而非 ERROR。
 * 绝不用试听片段冒充完整曲目。
 */
public class TrackUnavailableException extends IOException {
    private static final long serialVersionUID = 1L;

    public enum Reason {
        /** 需要网易云 VIP（含只返回试听片段的情况）。 */
        VIP,
        /** 无版权 / 地区限制 / 来源下架。 */
        COPYRIGHT
    }

    private final Reason reason;

    public TrackUnavailableException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public TrackUnavailableException(String message) {
        this(Reason.COPYRIGHT, message);
    }

    public Reason reason() {
        return reason;
    }
}
