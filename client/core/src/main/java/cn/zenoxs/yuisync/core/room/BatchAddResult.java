package cn.zenoxs.yuisync.core.room;

/**
 * 批量入队结果：实际加入的曲目数与跳过的曲目数（队列已满或受每人待播上限）。
 *
 * @param limitReason 因个人上限截断时为 {@link #MEMBER_QUEUE_LIMIT}，否则 null
 * @param memberLimit 截断时生效的每人待播上限（{@code limitReason} 为 null 时为 0）
 */
public record BatchAddResult(int addedCount, int skippedCount, String limitReason, int memberLimit) {
    public static final String MEMBER_QUEUE_LIMIT = "MEMBER_QUEUE_LIMIT";

    public BatchAddResult {
        if (addedCount < 0 || skippedCount < 0) throw new IllegalArgumentException("计数不能为负");
        if (limitReason != null && limitReason.isBlank()) limitReason = null;
        memberLimit = limitReason == null ? 0 : Math.max(0, memberLimit);
    }

    /** 兼容构造：未受个人上限截断。 */
    public BatchAddResult(int addedCount, int skippedCount) {
        this(addedCount, skippedCount, null, 0);
    }

    /** 因每人待播上限截断的结果。 */
    public static BatchAddResult memberLimitedResult(int addedCount, int skippedCount, int memberLimit) {
        return new BatchAddResult(addedCount, skippedCount, MEMBER_QUEUE_LIMIT, memberLimit);
    }

    /** 是否因每人待播上限而跳过了部分曲目。 */
    public boolean memberLimited() {
        return MEMBER_QUEUE_LIMIT.equals(limitReason);
    }

    /** 累加计数；截断原因聚合保留（后者有原因时以后者为准，否则保留前者）。 */
    public BatchAddResult plus(BatchAddResult o) {
        boolean takeOther = o.limitReason != null;
        return new BatchAddResult(addedCount + o.addedCount, skippedCount + o.skippedCount,
                takeOther ? o.limitReason : limitReason, takeOther ? o.memberLimit : memberLimit);
    }
}
