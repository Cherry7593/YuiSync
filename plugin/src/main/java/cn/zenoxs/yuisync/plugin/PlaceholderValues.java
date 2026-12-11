package cn.zenoxs.yuisync.plugin;

import java.util.UUID;
import com.google.gson.JsonObject;

/** 供 PAPI 回调直接读取，不访问 Bukkit 或网络。 */
final class PlaceholderValues {
    private PlaceholderValues() {}

    static String get(SyncBridgeClient bridge, UUID player, String params, String empty) {
        return switch (params) {
            case "channel_track", "channel_artist", "channel_listeners" -> {
                JsonObject channel = bridge == null ? null : bridge.channel();
                if (params.equals("channel_listeners")) yield TrackText.count(channel, "memberCount");
                JsonObject track = TrackText.obj(channel, "currentTrack");
                yield TrackText.orElse(params.equals("channel_track") ? TrackText.title(track) : TrackText.artists(track), empty);
            }
            case "playing", "artist", "room", "in_official" -> {
                JsonObject view = bridge == null ? null : bridge.listening(player);
                if (params.equals("in_official")) yield Boolean.toString(TrackText.bool(view, "isOfficial"));
                if (params.equals("room")) yield TrackText.orElse(TrackText.str(view, "roomName", ""), empty);
                JsonObject track = TrackText.obj(view, "currentTrack");
                yield TrackText.orElse(params.equals("playing") ? TrackText.title(track) : TrackText.artists(track), empty);
            }
            default -> null;
        };
    }
}
