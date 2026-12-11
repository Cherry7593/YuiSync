package cn.zenoxs.yuisync.core.netease;

import cn.zenoxs.yuisync.core.testutil.TestAudioHttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoverCacheTest {
    @TempDir
    Path tmp;

    private static byte[] image(int size, int seed) {
        byte[] b = new byte[size];
        Arrays.fill(b, (byte) seed);
        b[0] = (byte) 0x89;
        b[1] = 'P';
        b[2] = 'N';
        b[3] = 'G';
        return b;
    }

    @Test
    void downloadsResizedCoverCachesAndEvictsLeastRecentlyUsed() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        try (TestAudioHttpServer server = new TestAudioHttpServer();
             CoverCache covers = new CoverCache(http, tmp.resolve("covers"), 250_000)) {
            server.put("a.jpg", image(100_000, 1));
            server.put("b.jpg", image(100_000, 2));
            server.put("c.jpg", image(100_000, 3));
            String a = server.url("a.jpg").toString();
            Path pa = covers.fetchAsync(a, 300).get(10, TimeUnit.SECONDS);
            assertArrayEquals(image(100_000, 1), Files.readAllBytes(pa));
            assertEquals(1, server.requests.size());
            covers.fetch(a, 300);
            assertEquals(1, server.requests.size(), "命中缓存不再下载");
            covers.fetch(a, 64);
            assertEquals(2, server.requests.size(), "不同尺寸分别缓存");

            Thread.sleep(30);
            Path pb = covers.fetch(server.url("b.jpg").toString(), 300);
            Thread.sleep(30);
            covers.fetch(a, 300); // 把 a(300) 变为最近使用（若已被淘汰则重新下载）
            Thread.sleep(30);
            covers.fetch(server.url("c.jpg").toString(), 300); // 超过 250KB：按最近使用时间淘汰，b 最久未用
            assertTrue(covers.cache().totalBytes() <= 250_000);
            assertFalse(Files.exists(pb), "最久未使用的封面被淘汰");
            assertTrue(Files.exists(pa), "最近使用的封面保留");

            assertThrows(IOException.class, () -> covers.fetch(server.url("missing.jpg").toString(), 300));
            try (var s = Files.list(tmp.resolve("covers"))) {
                assertTrue(s.noneMatch(p -> p.toString().endsWith(".part")), "失败下载不得残留");
            }
        } finally {
            http.shutdownNow();
        }
    }
}
