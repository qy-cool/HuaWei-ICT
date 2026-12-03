package cloide.server.client.storage;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 面向制品存取的最小 S3 兼容对象存储客户端（AWS Signature Version 4）。
 *
 * <p>使用 JDK 21 原生 {@link HttpClient} 实现，不引入云厂商专有 SDK 传递依赖，
 * 可直接对接华为云 OBS（S3 兼容端点）、MinIO、AWS S3 等对象存储服务。
 * 禁用重定向，禁止在日志与异常中输出凭据。</p>
 */
// Note: 制品 S3/OBS 兼容存储选型与安全边界见 .agents/notes/implemented/architecture/2026-12-02-s3-compatible-artifact-storage.md
public class S3CompatibleObjectClient {
    static final String EMPTY_PAYLOAD_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final DateTimeFormatter AMZ_DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private final S3ObjectStorageConfig config;
    private final HttpClient httpClient;
    private final Clock clock;

    public S3CompatibleObjectClient(S3ObjectStorageConfig config) {
        this(config, Clock.systemUTC());
    }

    public S3CompatibleObjectClient(S3ObjectStorageConfig config, Clock clock) {
        this.config = config;
        this.clock = clock;
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(config.connectTimeoutSeconds()))
                .build();
    }

    public S3ObjectStorageConfig config() {
        return config;
    }

    /** 拼装包含可选前缀的对象键，保证不产生多余斜杠或路径穿越。 */
    public String objectKey(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new IllegalArgumentException("object key relativePath must not be blank");
        }
        String cleaned = relativePath.replaceAll("^/+|/+$", "");
        for (String segment : cleaned.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("object key contains illegal segment");
            }
        }
        return config.prefix().isEmpty() ? cleaned : config.prefix() + "/" + cleaned;
    }

    /** 检查对象是否已存在；404 返回 false，非 2xx/404 显式抛出 IOException。 */
    public boolean exists(String key) throws IOException {
        URI uri = buildUri(key);
        SignedRequest signed = sign("HEAD", uri, EMPTY_PAYLOAD_SHA256, null);
        HttpRequest request = applySignedHeaders(HttpRequest.newBuilder(uri), signed)
                .timeout(Duration.ofSeconds(config.requestTimeoutSeconds()))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<Void> response = send(request, HttpResponse.BodyHandlers.discarding());
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return true;
        }
        if (status == 404) {
            return false;
        }
        throw new IOException("S3 HEAD failed with status " + status + " for key " + key);
    }

    /** 从本地暂存文件流式上传对象，携带真实 SHA-256 与内容长度以供远端校验。 */
    public void putObject(String key, Path file, long contentLength, String contentSha256) throws IOException {
        if (contentSha256 == null || !contentSha256.matches("[0-9a-f]{64}")) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        long actualLength = java.nio.file.Files.size(file);
        if (actualLength != contentLength) {
            throw new IOException("staging file length mismatch: expected=" + contentLength + ", actual=" + actualLength);
        }
        URI uri = buildUri(key);
        SignedRequest signed = sign("PUT", uri, contentSha256, "application/octet-stream");
        HttpRequest request = applySignedHeaders(HttpRequest.newBuilder(uri), signed)
                .timeout(Duration.ofSeconds(config.requestTimeoutSeconds()))
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofFile(file))
                .build();
        HttpResponse<Void> response = send(request, HttpResponse.BodyHandlers.discarding());
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw new IOException("S3 PUT failed with status " + status + " for key " + key);
        }
    }

    /** 打开远端对象流；404 映射为 RESOURCE_NOT_FOUND，其他错误及时关闭流并上抛。 */
    public InputStream getObject(String key) throws IOException {
        URI uri = buildUri(key);
        SignedRequest signed = sign("GET", uri, EMPTY_PAYLOAD_SHA256, null);
        HttpRequest request = applySignedHeaders(HttpRequest.newBuilder(uri), signed)
                .timeout(Duration.ofSeconds(config.requestTimeoutSeconds()))
                .GET()
                .build();
        HttpResponse<InputStream> response = send(request, HttpResponse.BodyHandlers.ofInputStream());
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return response.body();
        }
        closeQuietly(response.body());
        if (status == 404) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        throw new IOException("S3 GET failed with status " + status + " for key " + key);
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
        try {
            return httpClient.send(request, handler);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("S3 request interrupted", ex);
        }
    }

    private static HttpRequest.Builder applySignedHeaders(HttpRequest.Builder builder, SignedRequest signed) {
        // Java HttpClient 自动依据 URI 填充 Host 头且禁止手工设置，因此只写入除 host 外的已签头。
        builder.header("x-amz-date", signed.amzDate());
        builder.header("x-amz-content-sha256", signed.payloadSha256());
        builder.header("Authorization", signed.authorization());
        return builder;
    }

    URI buildUri(String key) {
        URI base = URI.create(config.endpoint());
        String basePath = base.getRawPath() == null ? "" : base.getRawPath().replaceAll("/+$", "");
        String encodedKey = encodePath(key);
        String host = config.pathStyle() ? base.getHost() : config.bucket() + "." + base.getHost();
        String fullPath = config.pathStyle()
                ? basePath + "/" + encodeSegment(config.bucket()) + "/" + encodedKey
                : basePath + "/" + encodedKey;
        int port = base.getPort();
        boolean isDefaultPort = port < 0
                || ("https".equalsIgnoreCase(base.getScheme()) && port == 443)
                || ("http".equalsIgnoreCase(base.getScheme()) && port == 80);
        String portPart = isDefaultPort ? "" : ":" + port;
        return URI.create(base.getScheme() + "://" + host + portPart + fullPath);
    }

    SignedRequest sign(String method, URI uri, String payloadSha256, String contentType) {
        Instant now = clock.instant();
        String amzDate = AMZ_DATE_FORMAT.format(now);
        String dateStamp = DATE_STAMP_FORMAT.format(now);
        String hostHeader = hostHeader(uri);
        String canonicalPath = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();

        Map<String, String> headers = new TreeMap<>();
        if (contentType != null && !contentType.isBlank()) {
            headers.put("content-type", contentType.trim());
        }
        headers.put("host", hostHeader);
        headers.put("x-amz-content-sha256", payloadSha256);
        headers.put("x-amz-date", amzDate);

        StringBuilder canonicalHeaders = new StringBuilder();
        StringBuilder signedHeaders = new StringBuilder();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            canonicalHeaders.append(entry.getKey()).append(':').append(entry.getValue()).append('\n');
            if (!signedHeaders.isEmpty()) {
                signedHeaders.append(';');
            }
            signedHeaders.append(entry.getKey());
        }

        String canonicalRequest = method + "\n"
                + canonicalPath + "\n"
                + "\n"
                + canonicalHeaders + "\n"
                + signedHeaders + "\n"
                + payloadSha256;

        String credentialScope = dateStamp + "/" + config.region() + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] signingKey = deriveSigningKey(config.secretKey(), dateStamp, config.region());
        String signature = HexFormat.of().formatHex(hmacSha256(signingKey, stringToSign));
        String authorization = "AWS4-HMAC-SHA256 Credential=" + config.accessKey() + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;

        return new SignedRequest(amzDate, payloadSha256, signedHeaders.toString(), authorization, canonicalRequest);
    }

    private static String hostHeader(URI uri) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port < 0
                || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443)
                || ("http".equalsIgnoreCase(uri.getScheme()) && port == 80)) {
            return host;
        }
        return host + ":" + port;
    }

    private static byte[] deriveSigningKey(String secretKey, String dateStamp, String region) {
        byte[] kSecret = ("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8);
        byte[] kDate = hmacSha256(kSecret, dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, "s3");
        return hmacSha256(kService, "aws4_request");
    }

    private static byte[] hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String encodePath(String key) {
        String[] parts = key.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(encodeSegment(parts[i]));
        }
        return sb.toString();
    }

    /** RFC 3986 非保留字符以外按大写十六进制百分号编码，满足 AWS SigV4 规范。 */
    private static String encodeSegment(String segment) {
        byte[] bytes = segment.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length);
        for (byte b : bytes) {
            int ch = b & 0xFF;
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
                    || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
                sb.append((char) ch);
            } else {
                sb.append('%')
                        .append(Character.toUpperCase(Character.forDigit((ch >> 4) & 0xF, 16)))
                        .append(Character.toUpperCase(Character.forDigit(ch & 0xF, 16)));
            }
        }
        return sb.toString();
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
            // 错误分支尽力回收连接流，不遮蔽原始异常。
        }
    }

    record SignedRequest(
            String amzDate,
            String payloadSha256,
            String signedHeaders,
            String authorization,
            String canonicalRequest
    ) { }
}
