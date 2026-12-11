package cn.zenoxs.yuisync.core.netease;

import java.util.Map;
import java.util.TreeMap;

/**
 * 本机网易云登录 Cookie。只在本机与网易云之间使用：绝不写日志、绝不发给同步服或房间成员（ADR-002）。
 * {@link #toString()} 只输出键名。
 */
public final class NeteaseCredentials {
    public static final String MUSIC_U = "MUSIC_U";
    public static final String CSRF = "__csrf";

    private final Map<String, String> cookies;
    private final long savedAtMs;

    public NeteaseCredentials(Map<String, String> cookies, long savedAtMs) {
        this.cookies = Map.copyOf(new TreeMap<>(cookies));
        this.savedAtMs = savedAtMs;
    }

    public Map<String, String> cookies() {
        return cookies;
    }

    public long savedAtMs() {
        return savedAtMs;
    }

    public String musicU() {
        return cookies.get(MUSIC_U);
    }

    public String csrf() {
        return cookies.getOrDefault(CSRF, "");
    }

    public boolean loggedIn() {
        String u = musicU();
        return u != null && !u.isBlank();
    }

    @Override
    public String toString() {
        return "NeteaseCredentials" + cookies.keySet() + "（值已隐藏）";
    }
}
