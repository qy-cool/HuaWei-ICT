package cloide.server.client.storage;

import static org.junit.jupiter.api.Assertions.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class S3CompatibleObjectClientTests {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void configRejectsCleartextHttpUnlessExplicitlyAllowedAndHidesSecretsInToString() {
        assertThrows(IllegalArgumentException.class, () -> new S3ObjectStorageConfig(
                "http://obs.cn-north-4.myhuaweicloud.com", "cn-north-4", "cloide-bucket",
                "artifacts", "AK-TEST", "SK-SECRET", false, false, 10, 60));

        assertThrows(IllegalArgumentException.class, () -> new S3ObjectStorageConfig(
                "https://obs.cn-north-4.myhuaweicloud.com", "cn-north-4", "BAD_BUCKET",
                "artifacts", "AK-TEST", "SK-SECRET", false, false, 10, 60));

        assertThrows(IllegalArgumentException.class, () -> new S3ObjectStorageConfig(
                "https://obs.cn-north-4.myhuaweicloud.com", "cn-north-4", "cloide-bucket",
                "../escape", "AK-TEST", "SK-SECRET", false, false, 10, 60));

        var valid = new S3ObjectStorageConfig(
                "https://obs.cn-north-4.myhuaweicloud.com/", "cn-north-4", "cloide-bucket",
                "/artifacts/", "AK-TOP-SECRET", "SK-TOP-SECRET", false, false, 10, 60);
        assertEquals("https://obs.cn-north-4.myhuaweicloud.com", valid.endpoint());
        assertEquals("artifacts", valid.prefix());
        assertFalse(valid.toString().contains("AK-TOP-SECRET"));
        assertFalse(valid.toString().contains("SK-TOP-SECRET"));
    }

    @Test
    void buildsVirtualHostedAndPathStyleUrisAndProducesDeterministicSigV4() {
        Clock fixed = Clock.fixed(Instant.parse("2026-12-02T08:00:00Z"), ZoneOffset.UTC);

        var obsVirtual = new S3CompatibleObjectClient(new S3ObjectStorageConfig(
                "https://obs.cn-north-4.myhuaweicloud.com:443", "cn-north-4", "cloide-prod",
                "artifacts", "AKIAEXAMPLE", "SECRETEXAMPLE", false, false, 10, 60), fixed);
        URI virtualUri = obsVirtual.buildUri(obsVirtual.objectKey("ab/" + "a".repeat(64) + "/blob"));
        assertEquals("https://cloide-prod.obs.cn-north-4.myhuaweicloud.com/artifacts/ab/" + "a".repeat(64) + "/blob",
                virtualUri.toString());

        var pathStyle = new S3CompatibleObjectClient(new S3ObjectStorageConfig(
                "http://127.0.0.1:9000", "cn-north-4", "cloide-dev",
                "", "AKIAEXAMPLE", "SECRETEXAMPLE", true, true, 10, 60), fixed);
        URI pathUri = pathStyle.buildUri(pathStyle.objectKey("ab/file.bin"));
        assertEquals("http://127.0.0.1:9000/cloide-dev/ab/file.bin", pathUri.toString());

        var signed1 = obsVirtual.sign("HEAD", virtualUri, S3CompatibleObjectClient.EMPTY_PAYLOAD_SHA256, null);
        var signed2 = obsVirtual.sign("HEAD", virtualUri, S3CompatibleObjectClient.EMPTY_PAYLOAD_SHA256, null);
        assertEquals(signed1.authorization(), signed2.authorization());
        assertTrue(signed1.authorization().startsWith(
                "AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20261202/cn-north-4/s3/aws4_request, "
                        + "SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature="));
        assertEquals("20261202T080000Z", signed1.amzDate());
    }

    @Test
    void performsSignedPutHeadGetAgainstLoopbackS3Server(@TempDir Path tempDir) throws Exception {
        Map<String, byte[]> store = new ConcurrentHashMap<>();
        AtomicReference<String> lastAuth = new AtomicReference<>();
        AtomicReference<String> lastShaHeader = new AtomicReference<>();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/cloide-test/", exchange -> handleS3(exchange, store, lastAuth, lastShaHeader));
        server.start();

        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        var client = new S3CompatibleObjectClient(new S3ObjectStorageConfig(
                endpoint, "cn-north-4", "cloide-test", "artifacts",
                "TEST-AK", "TEST-SK", true, true, 5, 15));

        byte[] payload = "huawei-obs-compatible-artifact".getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        Path file = tempDir.resolve("sample.bin");
        Files.write(file, payload);

        String key = client.objectKey(sha.substring(0, 2) + "/" + sha + "/blob");
        assertFalse(client.exists(key));

        client.putObject(key, file, payload.length, sha);
        assertTrue(lastAuth.get().startsWith("AWS4-HMAC-SHA256 Credential=TEST-AK/"));
        assertTrue(lastAuth.get().contains("SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date"));
        assertEquals(sha, lastShaHeader.get());
        assertTrue(client.exists(key));

        try (var stream = client.getObject(key)) {
            assertArrayEquals(payload, stream.readAllBytes());
        }

        var missing = assertThrows(BusinessException.class, () -> client.getObject(client.objectKey("ff/missing")));
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, missing.getErrorCode());
    }

    private static void handleS3(HttpExchange exchange, Map<String, byte[]> store,
            AtomicReference<String> lastAuth, AtomicReference<String> lastShaHeader) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
        lastShaHeader.set(exchange.getRequestHeaders().getFirst("x-amz-content-sha256"));
        switch (exchange.getRequestMethod()) {
            case "HEAD" -> {
                byte[] existing = store.get(path);
                if (existing == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    exchange.getResponseHeaders().set("Content-Length", String.valueOf(existing.length));
                    exchange.sendResponseHeaders(200, -1);
                }
            }
            case "PUT" -> {
                byte[] body = exchange.getRequestBody().readAllBytes();
                store.put(path, body);
                exchange.sendResponseHeaders(200, -1);
            }
            case "GET" -> {
                byte[] existing = store.get(path);
                if (existing == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    exchange.sendResponseHeaders(200, existing.length);
                    exchange.getResponseBody().write(existing);
                }
            }
            default -> exchange.sendResponseHeaders(405, -1);
        }
        exchange.close();
    }
}
