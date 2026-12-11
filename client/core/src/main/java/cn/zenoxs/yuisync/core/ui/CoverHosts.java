package cn.zenoxs.yuisync.core.ui;

import java.net.URI;
import java.util.Locale;

/**
 * 封面地址白名单：只从网易云图片 CDN 取图。房间里的曲目元数据来自其他成员，若任意 https 地址都去下载，
 * 恶意点歌人就能借封面请求收集听众 IP。
 */
public final class CoverHosts {
    private static final String[] SUFFIXES = {".music.126.net", ".music.163.com"};

    private CoverHosts() {
    }

    public static boolean allowed(String url) {
        if (url == null || url.isBlank()) return false;
        try {
            URI u = URI.create(url.trim());
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getUserInfo() != null) return false;
            if (u.getPort() != -1 && u.getPort() != 443) return false;
            String host = u.getHost();
            if (host == null) return false;
            String h = host.toLowerCase(Locale.ROOT);
            for (String s : SUFFIXES) if (h.endsWith(s) || h.equals(s.substring(1))) return true;
            return false;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
