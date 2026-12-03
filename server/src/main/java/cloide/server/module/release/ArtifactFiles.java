package cloide.server.module.release;

import cloide.server.client.storage.S3CompatibleObjectClient;
import cloide.server.client.storage.S3ObjectStorageConfig;
import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.InputStreamResource;
import org.springframework.stereotype.Component;

/**
 * 制品内容寻址存储：支持默认本地目录（原子目录移动防覆盖）与可选 S3/华为云 OBS 兼容对象存储。
 *
 * <p>两种后端共用同一内容完整性契约：上传时按流计算 SHA-256 与体积上限，重复上传复核既有对象；
 * 读取时先完整校验体积与摘要再向调用方暴露流，篡改对象一律 fail-closed。</p>
 */
@Component
public class ArtifactFiles {
    private final Path root;
    private final long maxBytes;
    private final S3CompatibleObjectClient s3Client;

    /** 本地存储构造器：保持既有单测与独立调用方零改动兼容。 */
    public ArtifactFiles(String directory, long maxBytes) {
        this.root = Path.of(directory).toAbsolutePath().normalize();
        if (maxBytes <= 0) throw new IllegalArgumentException("artifact size limit must be positive");
        this.maxBytes = maxBytes;
        this.s3Client = null;
    }

    /** S3/OBS 兼容存储构造器：便于隔离测试注入自定义客户端与暂存目录。 */
    public ArtifactFiles(S3CompatibleObjectClient s3Client, Path stagingRoot, long maxBytes) {
        if (s3Client == null) throw new IllegalArgumentException("s3Client must not be null");
        if (maxBytes <= 0) throw new IllegalArgumentException("artifact size limit must be positive");
        this.root = stagingRoot.toAbsolutePath().normalize();
        this.maxBytes = maxBytes;
        this.s3Client = s3Client;
    }

    @Autowired
    public ArtifactFiles(
            @Value("${cloide.artifacts.storage:local}") String storage,
            @Value("${cloide.artifacts.directory:./data/artifacts}") String directory,
            @Value("${cloide.artifacts.max-bytes:134217728}") long maxBytes,
            @Value("${cloide.artifacts.s3.endpoint:}") String s3Endpoint,
            @Value("${cloide.artifacts.s3.region:cn-north-4}") String s3Region,
            @Value("${cloide.artifacts.s3.bucket:}") String s3Bucket,
            @Value("${cloide.artifacts.s3.prefix:artifacts}") String s3Prefix,
            @Value("${cloide.artifacts.s3.access-key:}") String s3AccessKey,
            @Value("${cloide.artifacts.s3.secret-key:}") String s3SecretKey,
            @Value("${cloide.artifacts.s3.path-style:false}") boolean s3PathStyle,
            @Value("${cloide.artifacts.s3.allow-insecure-http:false}") boolean s3AllowInsecureHttp,
            @Value("${cloide.artifacts.s3.connect-timeout-seconds:10}") int s3ConnectTimeoutSeconds,
            @Value("${cloide.artifacts.s3.request-timeout-seconds:120}") int s3RequestTimeoutSeconds
    ) {
        this.root = Path.of(directory).toAbsolutePath().normalize();
        if (maxBytes <= 0) throw new IllegalArgumentException("artifact size limit must be positive");
        this.maxBytes = maxBytes;
        String mode = storage == null ? "local" : storage.trim().toLowerCase(Locale.ROOT);
        if ("local".equals(mode)) {
            this.s3Client = null;
        } else if ("s3".equals(mode)) {
            var config = new S3ObjectStorageConfig(
                    s3Endpoint, s3Region, s3Bucket, s3Prefix, s3AccessKey, s3SecretKey,
                    s3PathStyle, s3AllowInsecureHttp, s3ConnectTimeoutSeconds, s3RequestTimeoutSeconds);
            this.s3Client = new S3CompatibleObjectClient(config);
        } else {
            throw new IllegalArgumentException("unsupported cloide.artifacts.storage: " + storage);
        }
    }

    public String storageBackend() {
        return s3Client == null ? "local" : "s3";
    }

    public long put(String sha, InputStream input) throws IOException {
        validateSha(sha);
        if (s3Client != null) {
            return putS3(sha, input);
        }
        return putLocal(sha, input);
    }

    public InputStreamResource open(String sha, long size) throws IOException {
        validateSha(sha);
        if (s3Client != null) {
            return openS3(sha, size);
        }
        return openLocal(sha, size);
    }

    private long putLocal(String sha, InputStream input) throws IOException {
        Path target = path(sha);
        Files.createDirectories(target.getParent());
        Path staging = Files.createTempDirectory(target.getParent(), ".upload-");
        Path blob = staging.resolve("blob");
        try {
            long size = streamAndVerify(input, blob, sha, maxBytes, ErrorCode.INVALID_REQUEST_PARAMETER);
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException duplicate) {
                if (!Files.isRegularFile(target.resolve("blob"), LinkOption.NOFOLLOW_LINKS)) throw duplicate;
                try (var verified = openLocal(sha, size).getInputStream()) {
                    // 使用同摘要的并发上传必须能重新校验原对象。
                }
            }
            return size;
        } finally {
            Files.deleteIfExists(blob);
            Files.deleteIfExists(staging);
        }
    }

    private InputStreamResource openLocal(String sha, long size) throws IOException {
        var channel = java.nio.channels.FileChannel.open(path(sha).resolve("blob"), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        try {
            var input = Channels.newInputStream(channel);
            var digest = digest();
            if (channel.size() != size || size > maxBytes) throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            try (var sink = new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest)) {
                input.transferTo(sink);
            }
            if (!sha.equals(HexFormat.of().formatHex(digest.digest()))) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            channel.position(0);
            return new InputStreamResource(input);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    private long putS3(String sha, InputStream input) throws IOException {
        Path stagingDir = stagingRoot();
        Files.createDirectories(stagingDir);
        Path stagingFile = Files.createTempFile(stagingDir, ".s3-upload-", ".blob");
        try {
            long size = streamAndVerify(input, stagingFile, sha, maxBytes, ErrorCode.INVALID_REQUEST_PARAMETER);
            String key = s3Key(sha);
            if (s3Client.exists(key)) {
                try (var verified = openS3(sha, size).getInputStream()) {
                    // 同摘要重复上传时必须复核远端对象未被篡改。
                }
                return size;
            }
            s3Client.putObject(key, stagingFile, size, sha);
            return size;
        } finally {
            Files.deleteIfExists(stagingFile);
        }
    }

    private InputStreamResource openS3(String sha, long size) throws IOException {
        if (size <= 0 || size > maxBytes) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        Path stagingDir = stagingRoot();
        Files.createDirectories(stagingDir);
        Path stagingFile = Files.createTempFile(stagingDir, ".s3-download-", ".blob");
        try {
            long downloaded;
            try (InputStream remote = s3Client.getObject(s3Key(sha))) {
                downloaded = streamAndVerify(remote, stagingFile, sha, size, ErrorCode.RESOURCE_CONFLICT);
            }
            if (downloaded != size) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            InputStream verifiedStream = new DeleteOnCloseInputStream(
                    Files.newInputStream(stagingFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
                    stagingFile);
            return new InputStreamResource(verifiedStream);
        } catch (IOException | RuntimeException ex) {
            Files.deleteIfExists(stagingFile);
            throw ex;
        }
    }

    private long streamAndVerify(InputStream input, Path destination, String expectedSha, long limitBytes,
            ErrorCode errorCode) throws IOException {
        MessageDigest digest = digest();
        long size = 0;
        byte[] buffer = new byte[65536];
        try (var outputChannel = java.nio.channels.FileChannel.open(destination,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
             var output = Channels.newOutputStream(outputChannel)) {
            for (int count; (count = input.read(buffer)) != -1;) {
                size += count;
                if (size > limitBytes) {
                    throw new BusinessException(errorCode);
                }
                digest.update(buffer, 0, count);
                output.write(buffer, 0, count);
            }
            outputChannel.force(true);
        }
        if (size == 0 || !expectedSha.equals(HexFormat.of().formatHex(digest.digest()))) {
            throw new BusinessException(errorCode);
        }
        return size;
    }

    private Path stagingRoot() {
        return root.resolve(".staging");
    }

    private String s3Key(String sha) {
        return s3Client.objectKey(sha.substring(0, 2) + "/" + sha + "/blob");
    }

    private Path path(String sha) {
        return root.resolve(sha.substring(0, 2)).resolve(sha);
    }

    private static void validateSha(String sha) {
        if (sha == null || !sha.matches("[0-9a-f]{64}")) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final class DeleteOnCloseInputStream extends FilterInputStream {
        private final Path tempFile;
        private boolean deleted;

        private DeleteOnCloseInputStream(InputStream in, Path tempFile) {
            super(in);
            this.tempFile = tempFile;
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                if (!deleted) {
                    deleted = true;
                    Files.deleteIfExists(tempFile);
                }
            }
        }
    }
}
