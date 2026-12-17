package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/** 只保留指令和来源比较所需的摘要，不接受缺字段的 2xx 作为写盘依据。 */
record IdlePlaylist(boolean enabled, String name, int trackCount, int skipped, boolean shuffle, String url) {
    static IdlePlaylist parse(JsonObject json) {
        try {
            boolean enabled = bool(json, "enabled");
            String name = text(json, "name");
            int count = count(json, "trackCount");
            int skipped = count(json, "skipped");
            boolean shuffle = bool(json, "shuffle");
            String url = null;
            if (enabled) {
                if (count == 0 || name.isBlank()) throw new IllegalArgumentException();
                switch (text(json, "source")) {
                    case "netease" -> {
                        url = text(json, "sourceUrl");
                        if (!url.equals(IdlePlaylistConfig.normalize(url))) throw new IllegalArgumentException();
                    }
                    case "file" -> { }
                    default -> throw new IllegalArgumentException();
                }
            }
            return new IdlePlaylist(enabled, name, count, skipped, shuffle, url);
        } catch (RuntimeException e) {
            throw new SyncBridgeClient.BridgeHttpException(200, "BAD_RESPONSE", "同步服返回的空闲歌单摘要无效");
        }
    }

    private static String text(JsonObject json, String key) {
        JsonPrimitive value = json.getAsJsonPrimitive(key);
        if (!value.isString()) throw new IllegalArgumentException();
        return value.getAsString();
    }

    private static boolean bool(JsonObject json, String key) {
        JsonPrimitive value = json.getAsJsonPrimitive(key);
        if (!value.isBoolean()) throw new IllegalArgumentException();
        return value.getAsBoolean();
    }

    private static int count(JsonObject json, String key) {
        JsonPrimitive value = json.getAsJsonPrimitive(key);
        if (!value.isNumber()) throw new IllegalArgumentException();
        int n = value.getAsBigDecimal().intValueExact();
        if (n < 0) throw new IllegalArgumentException();
        return n;
    }
}
