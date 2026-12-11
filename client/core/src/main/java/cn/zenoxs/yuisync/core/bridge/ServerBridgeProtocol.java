package cn.zenoxs.yuisync.core.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * MC 服务端插件与客户端 Mod 之间的 {@code yuisync:bridge} Plugin Messaging 协议（见 {@code docs/PROTOCOL.md} 第 7 节）。
 * <p>
 * 载荷是<b>原始 UTF-8 JSON 字节</b>：外层 MC 数据包已有包长与通道标识，本层不写 VarInt / 两字节长度前缀，
 * 也不用 {@code writeUtf}/{@code readUtf}。与 {@code plugin/} 的 {@code BridgePayload} 逐字节互通。
 * <p>
 * 解码对任何输入都不抛异常：空载荷、超过 {@value #MAX_FRAME_BYTES} 字节、非法 UTF-8、非法 JSON、未知操作码、
 * 字段不合规（例如非 https 的远程地址）一律返回 {@link Optional#empty()}，由调用方静默忽略。
 */
public final class ServerBridgeProtocol {
    public static final String NAMESPACE = "yuisync";
    public static final String PATH = "bridge";
    public static final String CHANNEL = NAMESPACE + ":" + PATH;
    public static final int PROTOCOL_VERSION = 1;
    /** 单帧硬上限（字节）。 */
    public static final int MAX_FRAME_BYTES = 16 * 1024;
    public static final int MAX_URL_LENGTH = 512;
    public static final int MAX_ROOM_FIELD_LENGTH = 64;
    /** 与插件 {@code BridgePayload.isClientHello} 的版本长度上限一致。 */
    public static final int MAX_VERSION_LENGTH = 64;

    public static final String OP_SERVER_HELLO = "SERVER_HELLO";
    public static final String OP_CLIENT_HELLO = "CLIENT_HELLO";
    public static final String OP_OPEN_JOIN_ROOM = "OPEN_JOIN_ROOM";

    /** 与同步服 roomId（{@code rm_<hex>} / 官方频道自定义 ID）规则一致。 */
    private static final Pattern ROOM_FIELD = Pattern.compile("[A-Za-z0-9_-]{1," + MAX_ROOM_FIELD_LENGTH + "}");
    /** 房间码：同步服随机码为 6 位、官方频道码 4–12 位，均为字母数字。 */
    private static final Pattern ROOM_CODE_LIKE = Pattern.compile("[A-Za-z0-9]{4,16}");

    private static final TypeAdapter<JsonElement> JSON_ELEMENT = new Gson().getAdapter(JsonElement.class);

    private ServerBridgeProtocol() {
    }

    /** 服务端下发的帧。 */
    public sealed interface Frame permits ServerHello, OpenJoinRoom {
    }

    /**
     * @param serverUrl        已校验并归一化的同步服地址
     * @param officialRoomId   官方频道 roomId（不合规时为 null，不影响整帧）
     * @param officialRoomCode 官方频道房间码（不合规时为 null）
     */
    public record ServerHello(String serverUrl, String officialRoomId, String officialRoomCode, boolean autoConnect)
            implements Frame {
    }

    /** roomId / roomCode 至少一个非 null。 */
    public record OpenJoinRoom(String roomId, String roomCode) implements Frame {
    }

    // ======================= 编码 =======================

    /** C2S {@code CLIENT_HELLO}：{@code {"v":1,"op":"CLIENT_HELLO","d":{"version":"..."}}}。 */
    public static byte[] clientHello(String version) {
        if (version == null || version.isBlank() || version.length() > MAX_VERSION_LENGTH) {
            throw new IllegalArgumentException("invalid version: " + version);
        }
        JsonObject d = new JsonObject();
        d.addProperty("version", version);
        return encode(OP_CLIENT_HELLO, d);
    }

    static byte[] encode(String op, JsonObject data) {
        JsonObject frame = new JsonObject();
        frame.addProperty("v", PROTOCOL_VERSION);
        frame.addProperty("op", op);
        frame.add("d", data);
        return frame.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 从 Fabric Mod 元数据版本号（例如 {@code 0.1.4+mc26.3}）取出上报用的语义版本（{@code 0.1.4}）。
     * 空白或超长时回退 {@code "unknown"}，保证 {@link #clientHello} 不抛异常。
     */
    public static String reportedVersion(String modVersion) {
        if (modVersion == null) return "unknown";
        String v = modVersion.trim();
        int plus = v.indexOf('+');
        if (plus >= 0) v = v.substring(0, plus);
        if (v.isEmpty() || v.length() > MAX_VERSION_LENGTH || hasControlChars(v)) return "unknown";
        return v;
    }

    // ======================= 解码 =======================

    /** 解码 S2C 帧；任何非法输入返回空，绝不抛异常。 */
    public static Optional<Frame> decode(byte[] payload) {
        try {
            JsonObject frame = parseEnvelope(payload);
            if (frame == null) return Optional.empty();
            String op = string(frame, "op");
            JsonObject d = frame.get("d") instanceof JsonObject o ? o : null;
            if (op == null || d == null) return Optional.empty();
            return switch (op) {
                case OP_SERVER_HELLO -> Optional.ofNullable(serverHello(d));
                case OP_OPEN_JOIN_ROOM -> Optional.ofNullable(openJoinRoom(d));
                default -> Optional.empty();
            };
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** 严格解析外层信封并校验 {@code v == 1}；失败返回 null。 */
    static JsonObject parseEnvelope(byte[] payload) {
        if (payload == null || payload.length == 0 || payload.length > MAX_FRAME_BYTES) return null;
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
        JsonElement root = parseStrict(text);
        if (!(root instanceof JsonObject frame)) return null;
        JsonElement v = frame.get("v");
        // 与插件一致：v 必须是字面量数字 1。
        if (!(v instanceof JsonPrimitive p) || !p.isNumber() || !String.valueOf(PROTOCOL_VERSION).equals(p.getAsString())) {
            return null;
        }
        return frame;
    }

    /** RFC 8259 严格模式（拒绝未加引号的键 / 值、注释、尾随内容等宽松语法）。 */
    private static JsonElement parseStrict(String text) {
        try (JsonReader r = new JsonReader(new StringReader(text))) {
            r.setStrictness(Strictness.STRICT);
            JsonElement e = JSON_ELEMENT.read(r);
            if (r.peek() != JsonToken.END_DOCUMENT) return null;
            return e;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static ServerHello serverHello(JsonObject d) {
        String url = validateServerUrl(string(d, "serverUrl"));
        if (url == null) return null;
        JsonElement auto = d.get("autoConnect");
        boolean autoConnect = auto instanceof JsonPrimitive p && p.isBoolean() && p.getAsBoolean();
        return new ServerHello(url, roomField(string(d, "officialRoomId")), roomField(string(d, "officialRoomCode")),
                autoConnect);
    }

    private static OpenJoinRoom openJoinRoom(JsonObject d) {
        if (presentButNotString(d, "roomId") || presentButNotString(d, "roomCode")) return null;
        String rawId = string(d, "roomId");
        String rawCode = string(d, "roomCode");
        // 有值却不合规 = 可疑帧，整帧丢弃；空串 / 缺省视为未提供。
        if (!isBlank(rawId) && roomField(rawId) == null) return null;
        if (!isBlank(rawCode) && roomField(rawCode) == null) return null;
        String id = roomField(rawId);
        String code = roomField(rawCode);
        if (id == null && code == null) return null;
        return new OpenJoinRoom(id, code);
    }

    private static boolean presentButNotString(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && !e.isJsonNull() && !(e instanceof JsonPrimitive p && p.isString());
    }

    private static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e instanceof JsonPrimitive p && p.isString() ? p.getAsString() : null;
    }

    /** 房间标识校验：去首尾空白后 1–64 位 {@code [A-Za-z0-9_-]}，否则 null。 */
    public static String roomField(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        return ROOM_FIELD.matcher(s).matches() ? s : null;
    }

    /** {@code /yuisync join <arg>} 本地入房时：形似房间码则先按码加入，否则先按 roomId。 */
    public static boolean looksLikeRoomCode(String arg) {
        return arg != null && ROOM_CODE_LIKE.matcher(arg.trim()).matches();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    // ======================= 地址校验与归一化 =======================

    /**
     * 校验服务器推送的同步服地址：仅允许 {@code https://} 远程地址，或本地开发用 {@code http://127.0.0.1} /
     * {@code http://localhost}。长度 ≤ {@value #MAX_URL_LENGTH}，无控制字符、无 userinfo、无 query / fragment，
     * 必须有合法 host 与端口。合法时返回归一化地址（见 {@link #normalizeUrl}），否则 null。
     */
    public static String validateServerUrl(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > MAX_URL_LENGTH || hasControlChars(raw)) return null;
        if (!raw.equals(raw.strip())) return null;
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException e) {
            return null;
        }
        if (!uri.isAbsolute() || uri.isOpaque()) return null;
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (uri.getRawUserInfo() != null || (uri.getRawAuthority() != null && uri.getRawAuthority().contains("@"))) return null;
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) return null;
        String host = uri.getHost();
        if (host == null || host.isEmpty()) return null;
        host = host.toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port == 0 || port > 65535 || port < -1) return null;
        switch (scheme) {
            case "https" -> {
            }
            case "http" -> {
                if (!host.equals("127.0.0.1") && !host.equals("localhost")) return null;
            }
            default -> {
                return null;
            }
        }
        return normalizeUrl(raw);
    }

    /**
     * 归一化地址，用于判断两个地址是否指向同一同步服：scheme / host 小写、去掉默认端口（https 443 / http 80）、
     * 去掉路径尾部 {@code /}。无法解析时返回去首尾空白与尾部 {@code /} 的原串；null / 空白返回 null。
     */
    public static String normalizeUrl(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.strip();
        try {
            URI uri = new URI(s);
            if (!uri.isAbsolute() || uri.isOpaque() || uri.getHost() == null) return trimSlashes(s);
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean defaultPort = port == -1 || (scheme.equals("https") && port == 443) || (scheme.equals("http") && port == 80);
            String path = uri.getRawPath() == null ? "" : trimSlashes(uri.getRawPath());
            StringBuilder b = new StringBuilder(scheme).append("://");
            if (uri.getRawUserInfo() != null) b.append(uri.getRawUserInfo()).append('@');
            b.append(host);
            if (!defaultPort) b.append(':').append(port);
            b.append(path);
            if (uri.getRawQuery() != null) b.append('?').append(uri.getRawQuery());
            return b.toString();
        } catch (URISyntaxException e) {
            return trimSlashes(s);
        }
    }

    /** 两个地址归一化后是否相同（任一为空返回 false）。 */
    public static boolean sameTarget(String a, String b) {
        String na = normalizeUrl(a);
        String nb = normalizeUrl(b);
        return na != null && na.equals(nb);
    }

    /** 提示文案里展示的主机名（含非默认端口）；无法解析时返回原串。 */
    public static String displayHost(String url) {
        if (url == null) return "";
        try {
            URI uri = new URI(url.strip());
            if (uri.getHost() == null) return url;
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean defaultPort = port == -1 || (scheme.equals("https") && port == 443) || (scheme.equals("http") && port == 80);
            return uri.getHost().toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
        } catch (URISyntaxException e) {
            return url;
        }
    }

    private static String trimSlashes(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') end--;
        return s.substring(0, end);
    }

    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F)) return true;
        }
        return false;
    }
}
