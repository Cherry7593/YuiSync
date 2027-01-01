package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static cn.zenoxs.yuisync.plugin.TrackText.obj;
import static cn.zenoxs.yuisync.plugin.TrackText.str;

/** 一次桥接快照及其增量。同步线程在连接锁内单写；占位符等无锁读取副本。 */
final class BridgeSnapshot {
    private final ConcurrentHashMap<String, JsonObject> listening = new ConcurrentHashMap<>();
    private volatile JsonObject channel;
    private String lastTrackKey;

    BridgeSnapshot(JsonObject snapshot) {
        channel = obj(snapshot, "officialChannel");
        lastTrackKey = trackKey(channel); // 快照本身不播报。
        applyPlayers(snapshot.get("listeningPlayers"), false);
    }

    JsonObject channel() {
        JsonObject view = channel;
        return view == null ? null : view.deepCopy();
    }

    JsonObject listening(UUID uuid) {
        JsonObject view = listening.get(uuid.toString().replace("-", ""));
        return view == null ? null : view.deepCopy();
    }

    void updatePlayers(JsonObject data) {
        applyPlayers(data.get("updates"), true);
    }

    private void applyPlayers(JsonElement entries, boolean delta) {
        if (entries == null || !entries.isJsonArray()) return;
        for (JsonElement e : entries.getAsJsonArray()) {
            if (!e.isJsonObject()) continue;
            JsonObject player = e.getAsJsonObject();
            String uuid = str(player, "uuid");
            if (uuid == null) continue;
            String key = uuid.toLowerCase(Locale.ROOT);
            JsonObject view = delta ? obj(player, "listening") : player;
            if (view == null) listening.remove(key);
            else listening.put(key, view);
        }
    }

    /** 仅在开始播放不同曲目时返回要播报的副本。 */
    JsonObject updateChannel(JsonObject view) {
        channel = view;
        String key = trackKey(view);
        if (key == null) {
            lastTrackKey = null;
            return null;
        }
        if (!"PLAYING".equals(str(view, "status")) || key.equals(lastTrackKey)) return null;
        lastTrackKey = key;
        return view.deepCopy();
    }

    private static String trackKey(JsonObject view) {
        JsonObject track = obj(view, "currentTrack");
        String id = str(track, "trackId");
        if (id == null) return null;
        String source = str(track, "source");
        return (source == null ? "" : source) + ":" + id;
    }
}
