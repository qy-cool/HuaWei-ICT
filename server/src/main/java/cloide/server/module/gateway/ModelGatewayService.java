package cloide.server.module.gateway;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.ai.provider.AiEgressPolicy;
import cloide.server.module.coding.CodingService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.CredentialCipher;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ModelGatewayService {
    static final Duration ROTATION_GRACE = Duration.ofSeconds(30);
    private static final Set<String> LIVE_LEASE = Set.of("active", "grace");
    private static final Set<String> ACTIVE_TASK = Set.of("running", "awaiting_approval", "cancelling");
    private static final TypeReference<List<String>> FILES = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ObjectMapper json;
    private final Clock clock;
    private final CredentialCipher cipher;
    private final AiEgressPolicy egress;
    private final SecureRandom random = new SecureRandom();
    private final String publicBaseUrl;

    public ModelGatewayService(JdbcTemplate jdbc, ProjectAccess access, ObjectMapper json, Clock clock,
            CredentialCipher cipher, AiEgressPolicy egress,
            @Value("${cloide.model-gateway.public-base-url:}") String publicBaseUrl) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
        this.clock = clock;
        this.cipher = cipher;
        this.egress = egress;
        this.publicBaseUrl = publicBaseUrl == null ? "" : publicBaseUrl.trim();
    }

    public record PolicyView(long projectId, int version, String requestId, boolean enabled, String model,
            String baseUrl, String apiKeyMasked, boolean allowInsecureHttp, List<String> sourceFiles,
            int maxInputTokens, int maxOutputTokens, int maxRounds, int requestTimeoutSeconds,
            int leaseTtlSeconds, Instant updatedAt) {}
    public record Budget(int maxInputTokens, int maxOutputTokens, int maxRounds,
            int usedInputTokens, int usedOutputTokens, int usedRounds) {}
    public record CallView(String callId, boolean stream, int inputTokens, int outputTokens, String status,
            Integer errorCode, Instant startedAt, Instant finishedAt) {}
    public record UsageView(String taskId, String model, String leaseStatus, Instant leaseExpiresAt,
            Budget budget, List<CallView> calls) {}
    record Policy(long projectId, int version, String requestId, boolean enabled, String model, String baseUrl,
            String apiKeyCiphertext, boolean allowInsecureHttp, List<String> sourceFiles,
            int maxInputTokens, int maxOutputTokens, int maxRounds, int requestTimeoutSeconds,
            int leaseTtlSeconds) {}
    record Lease(String leaseId, long projectId, String taskId, String tokenHash, String status, String model,
            List<String> sourceFiles, int maxInputTokens, int maxOutputTokens, int maxRounds,
            int usedInputTokens, int usedOutputTokens, int usedRounds, Instant expiresAt, Instant graceUntil) {}
    public record IssuedLease(String token, String model, List<String> files, Instant expiresAt, boolean rotated) {}
    record ProxySession(Lease lease, Policy policy, String callId, String apiKey) {}

    public PolicyView get(long projectId) {
        access.requireRead(projectId);
        var row = policy(projectId);
        if (row == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        return view(row);
    }

    @Transactional
    public PolicyView upsert(long projectId, ModelGatewayController.Upsert body) {
        access.requireOwner(projectId);
        var files = normalizeFiles(body.sourceFiles());
        validateEndpoint(body.baseUrl(), body.allowInsecureHttp());
        var actor = access.principal().id();
        var existing = policy(projectId);
        if (existing != null && body.requestId().toString().equals(existing.requestId())) {
            if (!sameWrite(existing, body, files)) throw new BusinessException(ErrorCode.MODEL_GATEWAY_CONFLICT);
            return view(existing);
        }
        if (existing != null) {
            if (body.expectedVersion() == null || body.expectedVersion() != existing.version()) {
                throw new BusinessException(ErrorCode.MODEL_GATEWAY_CONFLICT);
            }
        } else if (body.expectedVersion() != null) {
            throw new BusinessException(ErrorCode.MODEL_GATEWAY_CONFLICT);
        }
        String ciphertext;
        if (body.apiKey() != null && !body.apiKey().isBlank()) {
            ciphertext = cipher.encryptForProject(projectId, body.apiKey().trim());
        } else if (existing != null) {
            ciphertext = existing.apiKeyCiphertext();
        } else {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        boolean enabled = body.enabled() == null || body.enabled();
        try {
            if (existing == null) {
                jdbc.update("""
                        INSERT INTO project_model_gateways(project_id,version,request_id,updated_by,enabled,model,base_url,
                          api_key_ciphertext,allow_insecure_http,source_files_json,max_input_tokens,max_output_tokens,max_rounds,
                          request_timeout_seconds,lease_ttl_seconds)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, projectId, 1, body.requestId().toString(), actor, enabled, body.model().trim(),
                        body.baseUrl().trim(), ciphertext, body.allowInsecureHttp(), writeFiles(files),
                        body.maxInputTokens(), body.maxOutputTokens(), body.maxRounds(),
                        body.requestTimeoutSeconds(), body.leaseTtlSeconds());
            } else {
                jdbc.update("""
                        UPDATE project_model_gateways SET version=?,request_id=?,updated_by=?,enabled=?,model=?,base_url=?,
                          api_key_ciphertext=?,allow_insecure_http=?,source_files_json=?,max_input_tokens=?,max_output_tokens=?,
                          max_rounds=?,request_timeout_seconds=?,lease_ttl_seconds=?
                        WHERE project_id=? AND version=?
                        """, existing.version() + 1, body.requestId().toString(), actor, enabled, body.model().trim(),
                        body.baseUrl().trim(), ciphertext, body.allowInsecureHttp(), writeFiles(files),
                        body.maxInputTokens(), body.maxOutputTokens(), body.maxRounds(),
                        body.requestTimeoutSeconds(), body.leaseTtlSeconds(), projectId, existing.version());
            }
        } catch (DuplicateKeyException conflict) {
            var winner = policy(projectId);
            if (winner != null && body.requestId().toString().equals(winner.requestId()) && sameWrite(winner, body, files)) {
                return view(winner);
            }
            throw new BusinessException(ErrorCode.MODEL_GATEWAY_CONFLICT);
        }
        return view(policy(projectId));
    }

    public UsageView usage(long projectId, UUID taskId) {
        access.requireRead(projectId);
        Integer found = jdbc.query("SELECT 1 FROM project_coding_tasks WHERE project_id=? AND task_id=?",
                (rs, i) -> 1, projectId, taskId.toString()).stream().findFirst().orElse(null);
        if (found == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        var lease = latestLease(projectId, taskId.toString());
        var calls = jdbc.query("""
                SELECT call_id,stream,input_tokens,output_tokens,status,error_code,started_at,finished_at
                FROM project_model_calls WHERE project_id=? AND task_id=? ORDER BY started_at,call_id
                """, (rs, i) -> new CallView(rs.getString("call_id"), rs.getBoolean("stream"),
                        rs.getInt("input_tokens"), rs.getInt("output_tokens"), rs.getString("status"),
                        (Integer) rs.getObject("error_code"), ts(rs, "started_at"), ts(rs, "finished_at")),
                projectId, taskId.toString());
        if (lease == null) {
            return new UsageView(taskId.toString(), null, "none", null,
                    new Budget(0, 0, 0, 0, 0, 0), calls);
        }
        return new UsageView(taskId.toString(), lease.model(), lease.status(), lease.expiresAt(),
                new Budget(lease.maxInputTokens(), lease.maxOutputTokens(), lease.maxRounds(),
                        lease.usedInputTokens(), lease.usedOutputTokens(), lease.usedRounds()), calls);
    }

    /**
     * 给编码节点 poll 响应附上短时令牌。未配置网关时原样返回，保持节点本地凭据可用。
     */
    @Transactional
    public Map<String, Object> attach(Map<String, Object> command, CodingService.Task task) {
        String action = String.valueOf(command.get("action"));
        if ("cancel".equals(action) || "stop".equals(action)) {
            revokeTask(task.taskId(), "task_" + action);
            return command;
        }
        if (!Set.of("start", "continue", "decision").contains(action)) return command;
        var policy = policy(task.projectId());
        if (policy == null || !policy.enabled()) return command;
        boolean replayStart = "start".equals(action);
        IssuedLease issued = issueOrRenew(task, policy, replayStart);
        var out = new LinkedHashMap<>(command);
        out.put("modelProxyUrl", proxyUrl());
        out.put("model", issued.model());
        out.put("files", issued.files());
        out.put("leaseExpiresAt", issued.expiresAt().toString());
        if (issued.token() != null) out.put("modelToken", issued.token());
        return out;
    }

    @Transactional
    public void revokeTask(String taskId, String reason) {
        Instant now = clock.instant();
        jdbc.update("""
                UPDATE project_model_leases SET status='revoked',revoked_at=?
                WHERE task_id=? AND status IN ('active','grace')
                """, Timestamp.from(now), taskId);
    }

    @Transactional
    public ProxySession openSession(String authorization, String requestedModel, boolean stream, RunCheck check) {
        var lease = authenticate(authorization);
        if (!taskAllowed(lease, check)) {
            revokeTask(lease.taskId(), "lost_permission");
            throw new BusinessException(ErrorCode.MODEL_GATEWAY_TOKEN_INVALID);
        }
        var policy = requiredPolicy(lease.projectId());
        String model = requestedModel == null || requestedModel.isBlank() ? lease.model() : requestedModel;
        String callId = beginCall(lease, stream, model);
        return new ProxySession(lease, policy, callId, decryptKey(lease.projectId(), policy.apiKeyCiphertext()));
    }

    Lease reloadLease(String leaseId) {
        return jdbc.query("""
                SELECT lease_id,project_id,task_id,token_hash,status,model,source_files_json,max_input_tokens,max_output_tokens,
                       max_rounds,used_input_tokens,used_output_tokens,used_rounds,expires_at,grace_until
                FROM project_model_leases WHERE lease_id=?
                """, (rs, i) -> lease(rs), leaseId).stream().findFirst().orElse(null);
    }

    @Scheduled(fixedDelay = 30000)
    @Transactional
    public void expireStale() {
        Instant now = clock.instant();
        jdbc.update("""
                UPDATE project_model_leases SET status='expired'
                WHERE status='active' AND expires_at<?
                """, Timestamp.from(now));
        jdbc.update("""
                UPDATE project_model_leases SET status='expired'
                WHERE status='grace' AND (grace_until IS NULL OR grace_until<?)
                """, Timestamp.from(now));
        jdbc.update("""
                UPDATE project_model_leases SET status='revoked',revoked_at=?
                WHERE status IN ('active','grace') AND task_id IN (
                    SELECT task_id FROM project_coding_tasks WHERE status NOT IN ('running','awaiting_approval','cancelling'))
                """, Timestamp.from(now));
    }

    IssuedLease issueOrRenew(CodingService.Task task, Policy policy, boolean forceNew) {
        Instant now = clock.instant();
        var current = jdbc.query("""
                SELECT lease_id,project_id,task_id,token_hash,status,model,source_files_json,max_input_tokens,max_output_tokens,
                       max_rounds,used_input_tokens,used_output_tokens,used_rounds,expires_at,grace_until
                FROM project_model_leases WHERE task_id=? AND status='active' ORDER BY issued_at DESC LIMIT 1 FOR UPDATE
                """, (rs, i) -> lease(rs), task.taskId()).stream().findFirst().orElse(null);
        Duration ttl = Duration.ofSeconds(policy.leaseTtlSeconds());
        Duration remain = current == null ? Duration.ZERO : Duration.between(now, current.expiresAt());
        boolean rotate = forceNew || current == null || remain.isNegative()
                || remain.compareTo(ttl.dividedBy(3).compareTo(Duration.ofSeconds(60)) < 0 ? Duration.ofSeconds(60) : ttl.dividedBy(3)) < 0;
        if (!rotate) {
            return new IssuedLease(null, current.model(), current.sourceFiles(), current.expiresAt(), false);
        }
        if (current != null) {
            jdbc.update("""
                    UPDATE project_model_leases SET status=?,grace_until=?,revoked_at=? WHERE lease_id=?
                    """, forceNew ? "revoked" : "grace",
                    forceNew ? null : Timestamp.from(now.plus(ROTATION_GRACE)),
                    forceNew ? Timestamp.from(now) : null, current.leaseId());
            if (forceNew) {
                // 派发回执丢失后重发 start：旧令牌从未交给节点，直接吊销。
            }
        }
        if (exhausted(current)) {
            throw new BusinessException(ErrorCode.MODEL_GATEWAY_BUDGET_EXHAUSTED);
        }
        String token = newToken();
        String leaseId = UUID.randomUUID().toString();
        Instant expires = now.plus(ttl);
        int usedIn = current == null ? 0 : current.usedInputTokens();
        int usedOut = current == null ? 0 : current.usedOutputTokens();
        int usedRounds = current == null ? 0 : current.usedRounds();
        // 轮换继承已用预算，避免换令牌后预算被重置。
        jdbc.update("""
                INSERT INTO project_model_leases(lease_id,project_id,task_id,token_hash,predecessor_id,status,model,source_files_json,
                  max_input_tokens,max_output_tokens,max_rounds,used_input_tokens,used_output_tokens,used_rounds,
                  expires_at,issued_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, leaseId, task.projectId(), task.taskId(), sha256(token),
                current == null ? null : current.leaseId(), "active", policy.model(), writeFiles(policy.sourceFiles()),
                policy.maxInputTokens(), policy.maxOutputTokens(), policy.maxRounds(),
                usedIn, usedOut, usedRounds, Timestamp.from(expires), Timestamp.from(now));
        return new IssuedLease(token, policy.model(), policy.sourceFiles(), expires, current != null);
    }

    Lease authenticate(String authorization) {
        String token = bearer(authorization);
        Instant now = clock.instant();
        var lease = jdbc.query("""
                SELECT lease_id,project_id,task_id,token_hash,status,model,source_files_json,max_input_tokens,max_output_tokens,
                       max_rounds,used_input_tokens,used_output_tokens,used_rounds,expires_at,grace_until
                FROM project_model_leases WHERE token_hash=? LIMIT 1 FOR UPDATE
                """, (rs, i) -> lease(rs), sha256(token)).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.MODEL_GATEWAY_TOKEN_INVALID));
        if ("revoked".equals(lease.status()) || "expired".equals(lease.status()) || "exhausted".equals(lease.status())) {
            throw new BusinessException("exhausted".equals(lease.status())
                    ? ErrorCode.MODEL_GATEWAY_BUDGET_EXHAUSTED : ErrorCode.MODEL_GATEWAY_TOKEN_INVALID);
        }
        if ("active".equals(lease.status()) && !now.isBefore(lease.expiresAt())) {
            jdbc.update("UPDATE project_model_leases SET status='expired' WHERE lease_id=?", lease.leaseId());
            throw new BusinessException(ErrorCode.MODEL_GATEWAY_TOKEN_INVALID);
        }
        if ("grace".equals(lease.status()) && (lease.graceUntil() == null || !now.isBefore(lease.graceUntil()))) {
            jdbc.update("UPDATE project_model_leases SET status='expired' WHERE lease_id=?", lease.leaseId());
            throw new BusinessException(ErrorCode.MODEL_GATEWAY_TOKEN_INVALID);
        }
        var policy = policy(lease.projectId());
        if (policy == null || !policy.enabled()) throw new BusinessException(ErrorCode.MODEL_GATEWAY_CONFLICT);
        if (exhausted(lease)) {
            jdbc.update("UPDATE project_model_leases SET status='exhausted' WHERE lease_id=?", lease.leaseId());
            throw new BusinessException(ErrorCode.MODEL_GATEWAY_BUDGET_EXHAUSTED);
        }
        return lease;
    }

    Policy requiredPolicy(long projectId) {
        var policy = policy(projectId);
        if (policy == null || !policy.enabled()) throw new BusinessException(ErrorCode.MODEL_GATEWAY_CONFLICT);
        return policy;
    }

    String decryptKey(long projectId, String ciphertext) {
        return cipher.decryptForProject(projectId, ciphertext);
    }

    String beginCall(Lease lease, boolean stream, String model) {
        if (!lease.model().equals(model)) throw new BusinessException(ErrorCode.MODEL_GATEWAY_MODEL_FORBIDDEN);
        if (lease.usedRounds() >= lease.maxRounds()) {
            jdbc.update("UPDATE project_model_leases SET status='exhausted' WHERE lease_id=?", lease.leaseId());
            throw new BusinessException(ErrorCode.MODEL_GATEWAY_BUDGET_EXHAUSTED);
        }
        String callId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_model_calls(call_id,lease_id,project_id,task_id,model,stream,status,started_at)
                VALUES (?,?,?,?,?,?, 'started', ?)
                """, callId, lease.leaseId(), lease.projectId(), lease.taskId(), model, stream, Timestamp.from(clock.instant()));
        return callId;
    }

    void finishCall(Lease lease, String callId, String status, int inputTokens, int outputTokens, ErrorCode error) {
        Instant now = clock.instant();
        jdbc.update("""
                UPDATE project_model_calls SET status=?,input_tokens=?,output_tokens=?,error_code=?,finished_at=?
                WHERE call_id=?
                """, status, inputTokens, outputTokens, error == null ? null : error.getCode(), Timestamp.from(now), callId);
        if ("succeeded".equals(status) || "budget_exhausted".equals(status)) {
            // CASE 必须写在赋值之前：MySQL 同句从左到右可见已更新列，若先累加再判断会把本轮 token 算两次。
            jdbc.update("""
                    UPDATE project_model_leases SET
                      status=CASE
                        WHEN used_input_tokens+?>=max_input_tokens OR used_output_tokens+?>=max_output_tokens
                          OR used_rounds+1>=max_rounds THEN 'exhausted'
                        ELSE status END,
                      used_input_tokens=used_input_tokens+?,used_output_tokens=used_output_tokens+?,
                      used_rounds=used_rounds+1
                    WHERE lease_id=?
                    """, inputTokens, outputTokens, inputTokens, outputTokens, lease.leaseId());
        }
    }

    private boolean exhausted(Lease lease) {
        if (lease == null) return false;
        return lease.usedInputTokens() >= lease.maxInputTokens()
                || lease.usedOutputTokens() >= lease.maxOutputTokens()
                || lease.usedRounds() >= lease.maxRounds();
    }

    Policy policy(long projectId) {
        return jdbc.query("""
                SELECT project_id,version,request_id,enabled,model,base_url,api_key_ciphertext,allow_insecure_http,
                       source_files_json,max_input_tokens,max_output_tokens,max_rounds,request_timeout_seconds,lease_ttl_seconds
                FROM project_model_gateways WHERE project_id=?
                """, (rs, i) -> new Policy(rs.getLong("project_id"), rs.getInt("version"), rs.getString("request_id"),
                        rs.getBoolean("enabled"), rs.getString("model"), rs.getString("base_url"),
                        rs.getString("api_key_ciphertext"), rs.getBoolean("allow_insecure_http"),
                        readFiles(rs.getString("source_files_json")), rs.getInt("max_input_tokens"),
                        rs.getInt("max_output_tokens"), rs.getInt("max_rounds"),
                        rs.getInt("request_timeout_seconds"), rs.getInt("lease_ttl_seconds")), projectId)
                .stream().findFirst().orElse(null);
    }

    private Lease latestLease(long projectId, String taskId) {
        return jdbc.query("""
                SELECT lease_id,project_id,task_id,token_hash,status,model,source_files_json,max_input_tokens,max_output_tokens,
                       max_rounds,used_input_tokens,used_output_tokens,used_rounds,expires_at,grace_until
                FROM project_model_leases WHERE project_id=? AND task_id=? ORDER BY issued_at DESC LIMIT 1
                """, (rs, i) -> lease(rs), projectId, taskId).stream().findFirst().orElse(null);
    }

    private Lease lease(ResultSet rs) throws SQLException {
        return new Lease(rs.getString("lease_id"), rs.getLong("project_id"), rs.getString("task_id"),
                rs.getString("token_hash"), rs.getString("status"), rs.getString("model"),
                readFiles(rs.getString("source_files_json")), rs.getInt("max_input_tokens"),
                rs.getInt("max_output_tokens"), rs.getInt("max_rounds"), rs.getInt("used_input_tokens"),
                rs.getInt("used_output_tokens"), rs.getInt("used_rounds"), ts(rs, "expires_at"), ts(rs, "grace_until"));
    }

    private PolicyView view(Policy row) {
        String plain = cipher.decryptForProject(row.projectId(), row.apiKeyCiphertext());
        return new PolicyView(row.projectId(), row.version(), row.requestId(), row.enabled(), row.model(),
                row.baseUrl(), mask(plain), row.allowInsecureHttp(), row.sourceFiles(), row.maxInputTokens(),
                row.maxOutputTokens(), row.maxRounds(), row.requestTimeoutSeconds(), row.leaseTtlSeconds(),
                instantOf(row.projectId()));
    }

    private Instant instantOf(long projectId) {
        return jdbc.query("SELECT updated_at FROM project_model_gateways WHERE project_id=?",
                (rs, i) -> ts(rs, "updated_at"), projectId).stream().findFirst().orElse(clock.instant());
    }

    private boolean sameWrite(Policy existing, ModelGatewayController.Upsert body, List<String> files) {
        boolean enabled = body.enabled() == null || body.enabled();
        boolean keySame = body.apiKey() == null || body.apiKey().isBlank()
                || cipher.decryptForProject(existing.projectId(), existing.apiKeyCiphertext()).equals(body.apiKey().trim());
        return existing.enabled() == enabled && existing.model().equals(body.model().trim())
                && existing.baseUrl().equals(body.baseUrl().trim()) && keySame
                && existing.allowInsecureHttp() == body.allowInsecureHttp()
                && existing.sourceFiles().equals(files)
                && existing.maxInputTokens() == body.maxInputTokens()
                && existing.maxOutputTokens() == body.maxOutputTokens()
                && existing.maxRounds() == body.maxRounds()
                && existing.requestTimeoutSeconds() == body.requestTimeoutSeconds()
                && existing.leaseTtlSeconds() == body.leaseTtlSeconds();
    }

    List<String> normalizeFiles(List<String> source) {
        if (source == null || source.isEmpty() || source.size() > 32) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        var out = new ArrayList<String>();
        for (String raw : source) {
            if (raw == null) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            String path = raw.trim().replace('\\', '/');
            if (path.isEmpty() || path.length() > 240 || path.startsWith("/") || path.contains("://")
                    || path.equals("..") || path.startsWith("../") || path.contains("/../") || path.endsWith("/..")
                    || path.contains("//")) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            if (out.contains(path)) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            out.add(path);
        }
        return List.copyOf(out);
    }

    void validateEndpoint(String baseUrl, boolean allowInsecureHttp) {
        URI uri;
        try {
            uri = URI.create(baseUrl);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (uri.getScheme() == null || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null || uri.getHost().isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        boolean loopback = isLoopback(uri.getHost());
        if ("https".equalsIgnoreCase(uri.getScheme())) {
            if (!loopback) {
                var verdict = egress.check(baseUrl);
                if (!verdict.allowed()) throw new BusinessException(ErrorCode.AI_PROVIDER_ENDPOINT_BLOCKED);
            }
            return;
        }
        if ("http".equalsIgnoreCase(uri.getScheme()) && allowInsecureHttp && loopback) return;
        throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
    }

    static boolean isLoopback(String host) {
        String h = host == null ? "" : host;
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        return "localhost".equalsIgnoreCase(h) || "127.0.0.1".equals(h) || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h);
    }

    String proxyUrl() {
        if (publicBaseUrl.isEmpty()) return "/api/model-gateway/v1";
        return publicBaseUrl.replaceAll("/+$", "") + "/api/model-gateway/v1";
    }

    private String writeFiles(List<String> files) {
        try {
            return json.writeValueAsString(files);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private List<String> readFiles(String source) {
        try {
            return json.readValue(source, FILES);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String newToken() {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        return "clg_" + HexFormat.of().formatHex(raw);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static String bearer(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new BusinessException(ErrorCode.MODEL_GATEWAY_TOKEN_INVALID);
        }
        String token = authorization.substring("Bearer ".length()).trim();
        if (!token.startsWith("clg_") || token.length() != 4 + 64) {
            throw new BusinessException(ErrorCode.MODEL_GATEWAY_TOKEN_INVALID);
        }
        return token;
    }

    static String mask(String secret) {
        if (secret == null || secret.length() < 4) return "****";
        return "****" + secret.substring(secret.length() - 4);
    }

    private static Instant ts(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    /** 供代理层复用的运行权限判断，避免在网关模块直接依赖过多作业类型。 */
    @FunctionalInterface
    public interface RunCheck {
        boolean allowed(long createdBy, long projectId, long serverId);
    }

    boolean taskAllowed(Lease lease, RunCheck check) {
        var row = jdbc.query("SELECT status,created_by,server_id,project_id FROM project_coding_tasks WHERE task_id=?",
                (rs, i) -> new long[] {rs.getLong("project_id"), rs.getLong("created_by"), rs.getLong("server_id")},
                lease.taskId()).stream().findFirst();
        var status = jdbc.query("SELECT status FROM project_coding_tasks WHERE task_id=?",
                (rs, i) -> rs.getString(1), lease.taskId()).stream().findFirst().orElse(null);
        if (row.isEmpty() || status == null || !ACTIVE_TASK.contains(status)) return false;
        long[] ids = row.get();
        return ids[0] == lease.projectId() && check.allowed(ids[1], ids[0], ids[2]);
    }
}
