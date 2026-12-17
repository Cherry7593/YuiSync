package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** 使用真实 HttpClient + 回环 HTTP mock，控制返回顺序和故障；不访问网易云。 */
@Timeout(30)
class IdleCommandTest {
    private static final String URL = "https://music.163.com/playlist?id=123";
    private static final String LOADING = "正在拉取并同步服务器空闲歌单，请稍候…";
    private static final String USAGE = "用法：/ysa idle <status|set <网易云歌单链接或ID>|reload|shuffle <on|off>>";
    private static final String FILE = """
            {"enabled":true,"name":"本地","trackCount":3,"skipped":0,"shuffle":false,
             "sourceUrl":null,"sourceId":null,"source":"file","updatedAt":null}
            """;
    private static final String OFF = """
            {"enabled":false,"name":"","trackCount":0,"skipped":0,"shuffle":false,
             "sourceUrl":null,"sourceId":null,"source":null,"updatedAt":null}
            """;
    private static String playlist(boolean shuffle, int skipped) {
        return """
                {"enabled":true,"name":"<red>歌单","trackCount":2,"skipped":%d,"shuffle":%s,
                 "sourceUrl":"%s","sourceId":"123","source":"netease","updatedAt":1234}
                """.formatted(skipped, shuffle, URL);
    }

    @TempDir Path dir;
    private Path file;
    private IdlePlaylistManager manager;
    private SyncBridgeClient client;
    private HttpServer http;
    private Messages messages = new Messages(Map.of());
    private final BlockingQueue<String> replies = new LinkedBlockingQueue<>();
    private final BlockingQueue<Request> requests = new LinkedBlockingQueue<>();
    private record Request(String method, String authorization, String body, CompletableFuture<Response> response) {}
    private record Response(int status, String body) {}

    @BeforeEach void start() throws Exception {
        file = dir.resolve("config.yml");
        Files.writeString(file, "idle-playlist:\n  url: ''\n  shuffle: false\nother: preserved\n");
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/api/v1/bridge/channel/idle-playlist", this::handle);
        http.start();
        client = new SyncBridgeClient(URI.create("http://127.0.0.1:" + http.getAddress().getPort()),
                "test-token", ignored -> {}, Duration.ofMinutes(1), Duration.ofMinutes(1), Duration.ofSeconds(20));
        client.start(); // 这里直接注入 HTTP 客户端，WS 首快照与重连由真实同步服集成测试覆盖
        manager = new IdlePlaylistManager(file, Logger.getAnonymousLogger());
        manager.bind(client, config().idlePlaylist());
    }

    @AfterEach void stop() {
        if (manager != null) manager.close();
        if (client != null) client.close();
        if (http != null) http.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var response = new CompletableFuture<Response>();
            requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestHeaders().getFirst("Authorization"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), response));
            Response data = response.completeOnTimeout(new Response(500, "{}"), 5, TimeUnit.SECONDS).join();
            byte[] bytes = data.body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(data.status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private Request request(String method, String body) throws Exception {
        Request request = requests.poll(5, TimeUnit.SECONDS);
        assertNotNull(request, "未收到请求 " + method + " " + body);
        assertEquals("Bearer test-token", request.authorization);
        assertEquals(method, request.method);
        if (body == null) assertEquals("", request.body);
        else assertEquals(JsonParser.parseString(body), JsonParser.parseString(request.body));
        return request;
    }

    private void get(String response) throws Exception {
        request("GET", null).response.complete(new Response(200, response));
    }

    private void post(String body, String response) throws Exception {
        request("POST", body).response.complete(new Response(200, response));
    }

    private BridgeConfig config() throws Exception { return BridgeConfig.parse(IdlePlaylistConfig.load(file)); }
    private void command(String args) { IdleCommand.execute(true, args.split(" "), client, manager, messages, this::reply); }
    private void reply(Component line) { replies.add(PlainTextComponentSerializer.plainText().serialize(line)); }
    private String next() throws Exception { return replies.poll(5, TimeUnit.SECONDS); }

    @Test void initialConfigIsCreatedAndReadOnWorker() throws Exception {
        var loaded = new CompletableFuture<BridgeConfig>();
        var thread = new CompletableFuture<String>();
        manager.reload(() -> thread.complete(Thread.currentThread().getName()), loaded::complete);
        assertEquals(IdlePlaylistManager.THREAD_NAME, thread.get(5, TimeUnit.SECONDS));
        assertEquals(config(), loaded.get(5, TimeUnit.SECONDS));
    }

    @Test void usagePermissionsAndNoRequestsForBadArguments() throws Exception {
        IdleCommand.execute(false, new String[]{"idle", "set", "123"}, client, manager, messages, this::reply);
        assertTrue(next().contains("你没有执行这项管理操作的权限"));
        for (String bad : List.of("idle", "idle status extra", "idle set", "idle reload extra", "idle shuffle yes", "idle sync")) {
            command(bad);
            assertEquals(USAGE, next());
        }
        command("idle set https://music.163.com/song?id=123");
        assertEquals("更新空闲歌单失败：请输入有效的网易云歌单链接或ID", next());
        IdleCommand.execute(true, new String[]{"idle", "status"}, null, manager, messages, this::reply);
        assertEquals("更新空闲歌单失败：音乐同步服务暂时离线，请稍后再试", next());
        assertEquals(List.of("status", "set", "reload", "shuffle"), IdleCommand.completions(new String[]{"idle", ""}));
        assertEquals(List.of("on", "off"), IdleCommand.completions(new String[]{"idle", "shuffle", ""}));
        assertTrue(requests.isEmpty());
    }

    @Test void setShuffleReloadAndStatusAreOrderedAndPersistOnlyTheirOwnFields() throws Exception {
        messages = new Messages(BridgeConfig.parse(IdlePlaylistConfig.load(Path.of("src/main/resources/config.yml"))).messages());
        command("idle set http://music.163.com/#/playlist?uid=456&id=123&token=private");
        assertEquals(LOADING, next());
        command("idle shuffle on"); // 即使第一条请求尚未返回也不能乱序写盘
        Request set = request("POST", "{\"action\":\"set\",\"source\":\"" + URL + "\",\"shuffle\":false}");
        assertEquals("", config().idlePlaylist().url());
        set.response.complete(new Response(200, playlist(false, 4)));
        assertEquals("已更新服务器空闲歌单为「<red>歌单」（共 2 首，顺序播放），已自动跳过 4 首不可播曲目", next());
        assertEquals(URL, config().idlePlaylist().url());
        post("{\"action\":\"shuffle\",\"shuffle\":true}", playlist(true, 4));
        assertEquals("已将服务器空闲歌单切换为随机播放", next());
        assertEquals(new IdlePlaylistConfig(URL, true, true), config().idlePlaylist());
        assertEquals("preserved", IdlePlaylistConfig.load(file).getString("other"));
        assertFalse(Files.readString(file).contains("private"));
        command("idle reload");
        assertEquals(LOADING, next());
        post("{\"action\":\"set\",\"source\":\"" + URL + "\",\"shuffle\":true}", playlist(true, 0));
        assertEquals("已更新服务器空闲歌单为「<red>歌单」（共 2 首，随机播放）", next());
        var loaded = new CompletableFuture<BridgeConfig>();
        manager.reload(null, loaded::complete);
        BridgeConfig cfg = loaded.get(5, TimeUnit.SECONDS);
        assertEquals(new IdlePlaylistConfig(URL, true, true), cfg.idlePlaylist());
        manager.bind(client, cfg.idlePlaylist());
        manager.connected(client);
        get(playlist(true, 0)); // 重载后摘要一致，不得再 POST
        command("idle status");
        get(playlist(true, 0));
        assertEquals("当前服务器空闲歌单：「<red>歌单」｜ 共 2 首 ｜ 随机播放 ｜ 来源：" + URL, next());
    }

    @Test void blankAndOptOutNeverAutoSyncButManualRefreshUsesCurrentSource() throws Exception {
        manager.connected(client);
        command("idle reload");
        assertEquals(LOADING, next());
        post("{\"action\":\"refresh\",\"shuffle\":false}", FILE);
        assertEquals("已更新服务器空闲歌单为「本地」（共 3 首，顺序播放）", next());
        command("idle status");
        get(FILE);
        assertEquals("当前服务器空闲歌单：「本地」｜ 共 3 首 ｜ 顺序播放 ｜ 来源：本地文件", next());
        manager.bind(client, new IdlePlaylistConfig(URL, true, false));
        manager.connected(client);
        command("idle status");
        get(OFF);
        assertEquals("当前服务器未启用空闲歌单", next());
    }

    @Test void manualReloadRereadsEditedSettingsWithoutRewritingThem() throws Exception {
        String edited = "idle-playlist:\n  url: '123'\n  shuffle: true\n  auto-sync-on-connect: false\n";
        Files.writeString(file, edited);
        command("idle reload");
        assertEquals(LOADING, next());
        post("{\"action\":\"set\",\"source\":\"" + URL + "\",\"shuffle\":true}", playlist(true, 0));
        assertEquals("已更新服务器空闲歌单为「<red>歌单」（共 2 首，随机播放）", next());
        assertEquals(edited, Files.readString(file));
    }

    @Test void connectComparesSourceThenModeAndDoesNotMutateConfig() throws Exception {
        String initial = Files.readString(file);
        manager.bind(client, new IdlePlaylistConfig(URL, true, true));
        manager.connected(client);
        request("GET", null).response.complete(new Response(503, "{\"error\":\"BUSY\",\"message\":\"忙\"}"));
        manager.connected(client); // 比较失败不能盲目设置，也不能阻塞下次重连
        get(FILE);
        post("{\"action\":\"set\",\"source\":\"" + URL + "\",\"shuffle\":true}", playlist(true, 0));
        manager.connected(client);
        get(playlist(false, 0));
        post("{\"action\":\"shuffle\",\"shuffle\":true}", playlist(true, 0));
        manager.connected(client);
        get(playlist(true, 0));
        command("idle status");
        get(FILE); // 队列屏障，确保没有意外的 set / shuffle
        assertTrue(next().endsWith("来源：本地文件"));
        assertEquals(initial, Files.readString(file));
    }

    @Test void failedRequestsAndBadYamlNeverOverwriteDisk() throws Exception {
        String initial = Files.readString(file);
        command("idle set 123");
        assertEquals(LOADING, next());
        request("POST", "{\"action\":\"set\",\"source\":\"" + URL + "\",\"shuffle\":false}").response
                .complete(new Response(422, "{\"error\":\"EMPTY\",\"message\":\"<red>无可播曲目\"}"));
        assertEquals("更新空闲歌单失败：<red>无可播曲目", next());
        command("idle shuffle on");
        post("{\"action\":\"shuffle\",\"shuffle\":true}", "{}");
        assertEquals("更新空闲歌单失败：同步服返回的空闲歌单摘要无效", next());
        command("idle shuffle on");
        post("{\"action\":\"shuffle\",\"shuffle\":true}", FILE);
        assertEquals("更新空闲歌单失败：同步服返回的空闲歌单与请求不一致", next());
        assertEquals(initial, Files.readString(file));
        manager.bind(client, new IdlePlaylistConfig(URL, false, true));
        Files.writeString(file, "broken: [");
        command("idle shuffle on");
        post("{\"action\":\"shuffle\",\"shuffle\":true}", playlist(true, 0));
        assertEquals("更新空闲歌单失败：同步服已更新，但无法保存 config.yml", next());
        assertEquals("broken: [", Files.readString(file));
        manager.connected(client);
        get(playlist(true, 0));
        command("idle status");
        get(playlist(true, 0)); // 写盘失败也不应回滚远端模式
        assertTrue(next().contains("随机播放"));
        var loaded = new CompletableFuture<BridgeConfig>();
        manager.reload(null, loaded::complete);
        assertNull(loaded.get(5, TimeUnit.SECONDS));
        command("idle status");
        get(OFF);
        assertEquals("当前服务器未启用空闲歌单", next());
    }

    @Test void reloadWaitsForSetAndReconnectDoesNotUndoIt() throws Exception {
        command("idle set 123");
        assertEquals(LOADING, next());
        Request pending = request("POST", "{\"action\":\"set\",\"source\":\"" + URL + "\",\"shuffle\":false}");
        var loaded = new CompletableFuture<BridgeConfig>();
        manager.reload(null, loaded::complete);
        assertFalse(loaded.isDone());
        pending.response.complete(new Response(200, playlist(false, 0)));
        assertTrue(next().contains("已更新服务器空闲歌单"));
        var cfg = loaded.get(5, TimeUnit.SECONDS).idlePlaylist();
        assertEquals(URL, cfg.url());
        manager.bind(client, cfg);
        manager.connected(client);
        get(playlist(false, 0));
        command("idle status");
        get(playlist(false, 0));
        assertTrue(next().endsWith(URL));
    }

    @Test void unloadDiscardsInFlightWritesAndReleasesWorker() throws Exception {
        String original = Files.readString(file);
        command("idle shuffle on");
        Request pending = request("POST", "{\"action\":\"shuffle\",\"shuffle\":true}");
        manager.close();
        pending.response.complete(new Response(200, playlist(true, 0)));
        client.close();
        assertTrue(replies.isEmpty());
        assertEquals(original, Files.readString(file));
        assertTrue(Thread.getAllStackTraces().keySet().stream().noneMatch(t -> t.isAlive()
                && t.getName().equals(IdlePlaylistManager.THREAD_NAME)));
    }
}
