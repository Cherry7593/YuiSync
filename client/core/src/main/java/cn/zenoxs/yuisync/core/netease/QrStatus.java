package cn.zenoxs.yuisync.core.netease;

/** 扫码状态（网易云接口码：800 过期 / 801 待扫码 / 802 待确认 / 803 成功）。 */
public enum QrStatus {
    EXPIRED(800),
    WAITING_SCAN(801),
    WAITING_CONFIRM(802),
    SUCCESS(803),
    /** 其他错误码（风控等）。 */
    FAILED(-1);

    public final int code;

    QrStatus(int code) {
        this.code = code;
    }

    public static QrStatus of(int code) {
        for (QrStatus s : values()) if (s.code == code) return s;
        return FAILED;
    }

    public boolean terminal() {
        return this == EXPIRED || this == SUCCESS || this == FAILED;
    }
}
