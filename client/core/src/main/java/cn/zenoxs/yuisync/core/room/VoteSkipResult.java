package cn.zenoxs.yuisync.core.room;

/**
 * {@code PLAYBACK_VOTE_SKIP} 的 ACK（docs/PROTOCOL.md §4.6）。
 *
 * @param voted        本次请求已被受理
 * @param alreadyVoted 同一玩家对同一首重复投票（幂等，不重复计票）
 * @param passed       已达标并切到下一首
 * @param count        当前票数
 * @param required     通过所需票数
 */
public record VoteSkipResult(boolean voted, boolean alreadyVoted, boolean passed, int count, int required) {

    /** 距通过还差的票数（已通过为 0）。 */
    public int remaining() {
        return passed ? 0 : Math.max(0, required - count);
    }
}
