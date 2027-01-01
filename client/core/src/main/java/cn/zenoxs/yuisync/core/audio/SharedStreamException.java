package cn.zenoxs.yuisync.core.audio;

/** 本机缺 VIP，且正在使用的同房共享音源已失效。不携带底层异常，避免地址随堆栈进入日志。 */
public final class SharedStreamException extends TrackUnavailableException {
    private static final long serialVersionUID = 1L;

    private final String shareId;

    public SharedStreamException(String shareId) {
        super(Reason.VIP, "共享音源不可用");
        this.shareId = shareId;
    }

    /** 失效的直链编号（不含地址），用来区分旧直链的失败与刚到的新直链。 */
    public String shareId() {
        return shareId;
    }
}
