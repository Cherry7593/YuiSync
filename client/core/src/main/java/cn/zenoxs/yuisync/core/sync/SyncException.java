package cn.zenoxs.yuisync.core.sync;

import cn.zenoxs.yuisync.core.Messages;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** 同步服返回的错误（code 与服务端 ErrorCode 对齐）或本地连接错误。 */
public class SyncException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final String code;
    /** ERROR 负载中的结构化细节（如 {@code limit}）；本地错误为 null。 */
    private final transient JsonObject details;

    public SyncException(String code, String message) {
        this(code, message, null, null);
    }

    public SyncException(String code, String message, Throwable cause) {
        this(code, message, null, cause);
    }

    public SyncException(String code, String message, JsonObject details) {
        this(code, message, details, null);
    }

    public SyncException(String code, String message, JsonObject details, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.details = details == null ? null : details.deepCopy();
    }

    /**
     * 由服务端 {@code ERROR} 负载构造：保留结构化细节；{@code MEMBER_QUEUE_LIMIT} 使用定稿文案
     * {@link Messages#memberQueueLimit(int)}（缺少 {@code limit} 时沿用服务端文案）。
     */
    public static SyncException fromError(JsonObject d) {
        String code = Protocol.str(d, "code");
        if (code == null) code = "ERROR";
        String message = String.valueOf(Protocol.str(d, "message"));
        if (Protocol.MEMBER_QUEUE_LIMIT.equals(code)) {
            int limit = intOf(d, "limit");
            if (limit > 0) message = Messages.memberQueueLimit(limit);
        }
        return new SyncException(code, message, d);
    }

    public String code() {
        return code;
    }

    /** 服务端 ERROR 负载的副本（本地错误为 null）。 */
    public JsonObject details() {
        return details == null ? null : details.deepCopy();
    }

    /** {@code MEMBER_QUEUE_LIMIT} 的每人待播上限（其余错误 / 缺失为 0）。 */
    public int limit() {
        return intOf(details, "limit");
    }

    private static int intOf(JsonObject o, String k) {
        JsonElement e = o == null ? null : o.get(k);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return 0;
        return Math.max(0, e.getAsInt());
    }

    /** 异常链中第一个 {@link SyncException}（没有则 null）。 */
    public static SyncException find(Throwable t) {
        Throwable c = t;
        while (c != null) {
            if (c instanceof SyncException se) return se;
            if (c.getCause() == c) break;
            c = c.getCause();
        }
        return null;
    }

    /** 异常链中第一个 {@link SyncException} 的错误码是否为 {@code code}。 */
    public static boolean hasCode(Throwable t, String code) {
        SyncException se = find(t);
        return se != null && code.equals(se.code());
    }

    /** 从任意异常链中取出可读的玩家向提示。 */
    public static String describe(Throwable t) {
        Throwable c = t;
        while (c != null) {
            if (c instanceof SyncException se) return se.getMessage();
            if (c.getCause() == null || c.getCause() == c) break;
            c = c.getCause();
        }
        String m = c == null ? null : c.getMessage();
        return m == null || m.isBlank() ? String.valueOf(c) : m;
    }
}
