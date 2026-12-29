package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/** 从桥接 JSON 视图中安全取值的小工具（纯内存，无 I/O）。 */
final class TrackText {
    private TrackText() {}

    /** 原始值字段转字符串；缺失、null 或非原始值时返回 def。 */
    static String str(JsonObject o, String key, String def) {
        if (o == null) return def;
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : def;
    }

    /** 协议标识符只接受 JSON 字符串，不能像展示文本一样把数字和布尔值转成字符串。 */
    static String str(JsonObject o, String key) {
        JsonElement e = o == null ? null : o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    static JsonObject obj(JsonObject o, String key) {
        if (o == null) return null;
        JsonElement e = o.get(key);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }

    static boolean bool(JsonObject o, String key) {
        if (o == null) return false;
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive()) return false;
        JsonPrimitive p = e.getAsJsonPrimitive();
        return p.isBoolean() && p.getAsBoolean();
    }

    /** 整数字段转十进制字符串；缺失或非数字时为 "0"。 */
    static String count(JsonObject o, String key) {
        if (o == null) return "0";
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return "0";
        try {
            return Long.toString(Math.max(0, e.getAsJsonPrimitive().getAsNumber().longValue()));
        } catch (NumberFormatException ex) {
            return "0";
        }
    }

    /** 歌手列表以 " / " 拼接；无曲目或无歌手时为空串。 */
    static String artists(JsonObject track) {
        if (track == null) return "";
        JsonElement e = track.get("artists");
        if (e == null || !e.isJsonArray()) return "";
        StringBuilder sb = new StringBuilder();
        for (JsonElement x : e.getAsJsonArray()) {
            if (x == null || !x.isJsonPrimitive()) continue;
            String name = x.getAsString();
            if (name.isBlank()) continue;
            if (sb.length() > 0) sb.append(" / ");
            sb.append(name);
        }
        return sb.toString();
    }

    static String title(JsonObject track) {
        return str(track, "title", "");
    }

    /** 空白时返回 fallback。 */
    static String orElse(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
