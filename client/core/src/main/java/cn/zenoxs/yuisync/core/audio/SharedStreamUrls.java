package cn.zenoxs.yuisync.core.audio;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 同房共享音频直链的白名单（与 server/src/room/stream-share.ts 保持一致）。发出前与收到后都要过一遍。
 * <p>
 * 只认网易云音频 CDN 主机（m7 / m701 / m801c …）的 https mp3 地址；图片 CDN（{@code p1.music.126.net} 等，见
 * {@code CoverHosts}）不在此列。对原始字符串整串匹配，因此天然排除 IP、端口、userinfo、fragment 与控制字符。
 */
public final class SharedStreamUrls {
    private static final int MAX_LENGTH = 2048;
    private static final Pattern ALLOWED = Pattern.compile("https://m[0-9]{1,4}[a-z]{0,3}\\.music\\.126\\.net"
            + "/[A-Za-z0-9._~%!$&'()*+,;=:@/-]+\\.mp3(?:\\?[A-Za-z0-9._~%!$&'()*+,;=:@/?-]*)?");
    private static final Pattern CREDENTIAL = Pattern.compile("music_[ua]|__csrf|cookie", Pattern.CASE_INSENSITIVE);

    private SharedStreamUrls() {
    }

    public static boolean allowed(String url) {
        if (url == null || url.length() > MAX_LENGTH || !ALLOWED.matcher(url).matches()) return false;
        // 逐层解码后再查凭据，防止用百分号编码藏字段名；解不开或嵌套过深直接拒绝。
        String text = url;
        for (int i = 0; i < 4; i++) {
            if (CREDENTIAL.matcher(text).find()) return false;
            String decoded;
            try {
                // URLDecoder 会把 + 当空格，先保护起来，只做百分号解码。
                decoded = URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return false;
            }
            if (decoded.indexOf('\uFFFD') >= 0) return false; // 非法 UTF-8，与服务端一致拒绝
            if (decoded.equals(text)) return true;
            text = decoded;
        }
        return false;
    }

    /**
     * 提供者侧规范化：网易云接口多返回 {@code http://}，同一 CDN 路径支持 https，升级后再分享。
     *
     * @return 可分享的地址；不在白名单内返回 null
     */
    public static String normalize(URI uri) {
        String s = uri.toString();
        int sep = s.indexOf("://");
        if (sep < 0) return null;
        String scheme = s.substring(0, sep).toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return null;
        String https = "https" + s.substring(sep);
        return allowed(https) ? https : null;
    }
}
