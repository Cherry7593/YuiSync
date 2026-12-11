package cn.zenoxs.yuisync.core.sync;

/**
 * Mojang 会话握手桥：生产环境由 MC 适配层调用内置 {@code sessionService.joinServer(uuid, accessToken, serverId)}；
 * 开发/测试连接 dev-auth 服务端时用 {@link #DEV_SKIP} 跳过。核心层绝不接触 accessToken。
 */
@FunctionalInterface
public interface MojangJoinHook {
    MojangJoinHook DEV_SKIP = serverId -> {
    };

    /** 在同步网络线程上调用（可阻塞），失败抛异常。 */
    void joinServer(String serverId) throws Exception;
}
