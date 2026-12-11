package cn.zenoxs.yuisync.core.netease;

/** 已登录的网易云账号摘要（不含任何凭据）。 */
public record NeteaseAccount(long userId, String nickname, int vipType) {
    public boolean vip() {
        return vipType > 0;
    }
}
