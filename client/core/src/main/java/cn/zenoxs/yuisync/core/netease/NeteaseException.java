package cn.zenoxs.yuisync.core.netease;

import java.io.IOException;

/** 网易云接口返回非 200 业务码（如 -460 风控）。消息不包含任何凭据。 */
public class NeteaseException extends IOException {
    private static final long serialVersionUID = 1L;
    private final int code;

    public NeteaseException(int code, String message) {
        super(message);
        this.code = code;
    }

    public int code() {
        return code;
    }
}
