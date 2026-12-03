package cloide.server.client.storage;

import java.net.URI;
import java.util.Locale;

/**
 * S3 兼容对象存储连接配置（支持华为云 OBS、MinIO、AWS S3 等）。
 *
 * <p>采用 fail-closed 启动校验：默认强制 HTTPS，禁止在 {@code toString()} 中输出密钥。</p>
 */
public record S3ObjectStorageConfig(
        String endpoint,
        String region,
        String bucket,
        String prefix,
        String accessKey,
        String secretKey,
        boolean pathStyle,
        boolean allowInsecureHttp,
        int connectTimeoutSeconds,
        int requestTimeoutSeconds
) {
    private static final String BUCKET_PATTERN = "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$";
    private static final String REGION_PATTERN = "^[a-z0-9-]+$";

    public S3ObjectStorageConfig {
        endpoint = requireNonBlank(endpoint, "cloide.artifacts.s3.endpoint").replaceAll("/+$", "");
        URI parsed = parseEndpoint(endpoint, allowInsecureHttp);
        endpoint = parsed.toString().replaceAll("/+$", "");

        region = requireNonBlank(region, "cloide.artifacts.s3.region").toLowerCase(Locale.ROOT);
        if (!region.matches(REGION_PATTERN)) {
            throw new IllegalArgumentException("cloide.artifacts.s3.region format is invalid");
        }

        bucket = requireNonBlank(bucket, "cloide.artifacts.s3.bucket").toLowerCase(Locale.ROOT);
        if (!bucket.matches(BUCKET_PATTERN) || bucket.contains("..")) {
            throw new IllegalArgumentException("cloide.artifacts.s3.bucket format is invalid");
        }

        prefix = normalizePrefix(prefix);
        accessKey = requireNonBlank(accessKey, "cloide.artifacts.s3.access-key");
        secretKey = requireNonBlank(secretKey, "cloide.artifacts.s3.secret-key");

        if (connectTimeoutSeconds <= 0 || connectTimeoutSeconds > 120) {
            throw new IllegalArgumentException("cloide.artifacts.s3.connect-timeout-seconds must be in 1..120");
        }
        if (requestTimeoutSeconds <= 0 || requestTimeoutSeconds > 600) {
            throw new IllegalArgumentException("cloide.artifacts.s3.request-timeout-seconds must be in 1..600");
        }
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank when artifact storage is s3");
        }
        return value.trim();
    }

    private static URI parseEndpoint(String raw, boolean allowInsecureHttp) {
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("cloide.artifacts.s3.endpoint must be a valid URI", ex);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !("http".equals(scheme) && allowInsecureHttp)) {
            throw new IllegalArgumentException("cloide.artifacts.s3.endpoint must use https unless allow-insecure-http=true");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("cloide.artifacts.s3.endpoint must contain a host");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("cloide.artifacts.s3.endpoint must not include userInfo, query or fragment");
        }
        return uri;
    }

    private static String normalizePrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim().replaceAll("^/+|/+$", "");
        if (trimmed.isEmpty()) {
            return "";
        }
        for (String segment : trimmed.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("cloide.artifacts.s3.prefix contains illegal path segment");
            }
        }
        return trimmed;
    }

    @Override
    public String toString() {
        return "S3ObjectStorageConfig[endpoint=" + endpoint
                + ", region=" + region
                + ", bucket=" + bucket
                + ", prefix=" + prefix
                + ", pathStyle=" + pathStyle
                + ", allowInsecureHttp=" + allowInsecureHttp
                + ", connectTimeoutSeconds=" + connectTimeoutSeconds
                + ", requestTimeoutSeconds=" + requestTimeoutSeconds + "]";
    }
}
