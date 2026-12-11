package cn.zenoxs.yuisync.core.model;

import java.util.List;

/**
 * 当前曲目的投票切歌进度（服务端 {@code VoteSkipState}，见 docs/PROTOCOL.md §4.6）。
 *
 * @param itemId      被投票的队列项（只针对当前曲目）
 * @param voters      已投票成员 UUID
 * @param required    通过所需票数 {@code max(1, ceil(在线人数 × ratio))}
 * @param expiresAtMs 投票窗口到期的服务端时间（毫秒）
 */
public record VoteSkipState(String itemId, List<String> voters, int required, long expiresAtMs) {
    public VoteSkipState {
        voters = voters == null ? List.of() : List.copyOf(voters);
        required = Math.max(0, required);
    }

    /** 当前票数。 */
    public int count() {
        return voters.size();
    }

    /** 距通过还差的票数（不小于 0）。 */
    public int remaining() {
        return Math.max(0, required - voters.size());
    }

    public boolean hasVoted(String uuid) {
        return uuid != null && voters.contains(uuid);
    }

    /** 是否针对指定队列项。 */
    public boolean isFor(String id) {
        return itemId != null && itemId.equals(id);
    }

    /** 按服务端时间判断投票窗口是否已过期（服务端会随后广播 {@code voteSkip: null}）。 */
    public boolean expiredAt(double serverNowMs) {
        return serverNowMs >= expiresAtMs;
    }
}
