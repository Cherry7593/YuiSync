package cn.zenoxs.yuisync.core.sync;

/** 同步服签发的短期会话令牌与 Mojang 权威身份。 */
public record AuthSession(String token, long expiresAtMs, String uuid, String username) {
}
