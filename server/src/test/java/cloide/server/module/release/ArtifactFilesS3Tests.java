package cloide.server.module.release;

import static org.junit.jupiter.api.Assertions.*;

import cloide.server.client.storage.S3CompatibleObjectClient;
import cloide.server.client.storage.S3ObjectStorageConfig;
import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArtifactFilesS3Tests {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void s3BackendEnforcesSha256IntegrityIdempotencyTamperDetectionAndTempCleanup(@TempDir Path tempDir)
            throws Exception {
        Map<String, byte[]> store = new ConcurrentHashMap<>();
        AtomicInteger putCalls = new AtomicInteger();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/cloide-artifacts/", exchange -> {
            String path = exchange.getRequestURI().getRawPath();
            switch (exchange.getRequestMethod()) {
                case "HEAD" -> exchange.sendResponseHeaders(store.containsKey(path) ? 200 : 404, -1);
                case "PUT" -> {
                    putCalls.incrementAndGet();
                    store.put(path, exchange.getRequestBody().readAllBytes());
                    exchange.sendResponseHeaders(200, -1);
                }
                case "GET" -> {
                    byte[] data = store.get(path);
                    if (data == null) {
                        exchange.sendResponseHeaders(404, -1);
                    } else {
                        exchange.sendResponseHeaders(200, data.length);
                        exchange.getResponseBody().write(data);
                    }
                }
                default -> exchange.sendResponseHeaders(405, -1);
            }
            exchange.close();
        });
        server.start();

        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        var client = new S3CompatibleObjectClient(new S3ObjectStorageConfig(
                endpoint, "cn-north-4", "cloide-artifacts", "prod",
                "AK-DEMO", "SK-DEMO", true, true, 5, 15));
        var files = new ArtifactFiles(client, tempDir, 128);
        assertEquals("s3", files.storageBackend());

        byte[] content = "release-tarball-bytes".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(content);

        // 首次上传写入远端
        assertEquals(content.length, files.put(sha, new ByteArrayInputStream(content)));
        assertEquals(1, putCalls.get());

        // 同摘要重复上传命中幂等校验，不再重复 PUT
        assertEquals(content.length, files.put(sha, new ByteArrayInputStream(content)));
        assertEquals(1, putCalls.get());

        // 读取返回完整字节，关闭后自动清理临时暂存文件
        try (var in = files.open(sha, content.length).getInputStream()) {
            assertArrayEquals(content, in.readAllBytes());
        }
        Path staging = tempDir.resolve(".staging");
        try (var remaining = Files.list(staging)) {
            assertEquals(0, remaining.count(), "staging directory should have no leftover temp files");
        }

        // 校验体积超限与摘要不匹配直接拒绝
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> files.put(sha, new ByteArrayInputStream(new byte[129]))).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> files.put(sha, new ByteArrayInputStream("wrong".getBytes(StandardCharsets.UTF_8)))).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> files.put(sha, new ByteArrayInputStream(new byte[0]))).getErrorCode());

        // 模拟远端对象遭篡改：open 与同摘要重复上传均须 fail-closed
        String objectPath = "/cloide-artifacts/prod/" + sha.substring(0, 2) + "/" + sha + "/blob";
        assertTrue(store.containsKey(objectPath));
        store.put(objectPath, "tampered-remote-bytes".getBytes(StandardCharsets.UTF_8));

        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> files.open(sha, content.length)).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> files.put(sha, new ByteArrayInputStream(content))).getErrorCode());
        try (var remaining = Files.list(staging)) {
            assertEquals(0, remaining.count(), "failed tamper verification must not leak temp files");
        }
    }

    @Test
    void rejectsUnknownStorageMode() {
        assertThrows(IllegalArgumentException.class, () -> new ArtifactFiles(
                "unknown", "./data/artifacts", 1024,
                "", "cn-north-4", "", "artifacts", "", "", false, false, 10, 60));
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
