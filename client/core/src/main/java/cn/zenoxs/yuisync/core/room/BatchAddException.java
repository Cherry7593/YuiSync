package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.sync.SyncException;

/** 批量点歌中途失败（非队列已满）：保留真实错误码，并携带失败前已确认加入的结果。 */
public final class BatchAddException extends SyncException {
    private static final long serialVersionUID = 1L;
    private final transient BatchAddResult partial;

    public BatchAddException(String code, String message, BatchAddResult partial, Throwable cause) {
        super(code, message, cause);
        this.partial = partial;
    }

    /** 失败前已确认加入的曲目数（按提交顺序的前缀）。 */
    public BatchAddResult partial() {
        return partial;
    }
}
