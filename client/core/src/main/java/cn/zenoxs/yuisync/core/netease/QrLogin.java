package cn.zenoxs.yuisync.core.netease;

/** 一次扫码登录：{@code unikey}、二维码内容 URL 与矩阵。 */
public record QrLogin(String unikey, String url, QrMatrix matrix) {
}
