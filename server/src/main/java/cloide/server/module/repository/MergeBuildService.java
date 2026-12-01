package cloide.server.module.repository;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.job.ProjectRun;
import cloide.server.module.job.ProjectRunService;
import cloide.server.module.job.RunRequest;
import cloide.server.module.project.service.ProjectAccess;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 仓库合并后的自动重测策略与可对账合并运行。
 * Note: 决策见 .agents/notes/implemented/architecture/2026-12-01-merge-build-and-release-provenance.md
 */
@Service
@RequiredArgsConstructor
public class MergeBuildService {
    private static final Pattern SERVICE = Pattern.compile("[a-z][a-z0-9-]{0,62}");
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");
    private static final DataClassRowMapper<Policy> POLICY = new DataClassRowMapper<>(Policy.class);
    private static final DataClassRowMapper<MergeRun> RUN = new DataClassRowMapper<>(MergeRun.class);

    public record Policy(String id, long projectId, long remoteId, long policyVersion, int enabled,
            String targetRef, long serverId, String service, long executorId, long authorizedBy,
            String requestId, String createdAt) {}

    public record MergeRun(String id, long projectId, long remoteId, long bindingGeneration, long pullNumber,
            String mergeSha, long policyId, long policyVersion, String targetRef, long serverId, String service,
            long executorId, String status, String deliveryId, String jobId, String snapshotId,
            String lastError, String createdAt, String updatedAt) {}

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final RepositoryService repositories;
    private final ObjectProvider<ProjectRunService> runs;
    private final Clock clock;

    @Transactional
    public Policy upsert(long projectId, long remoteId, UUID requestId, long expectedVersion, boolean enabled,
            String targetRef, long serverId, String service, long executorId) {
        access.requireAdmin();
        access.requireRead(projectId);
        var binding = repositories.activeBinding(projectId, remoteId);
        if (requestId == null || expectedVersion < 0 || !SERVICE.matcher(service == null ? "" : service).matches()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String ref = SourceIdentityService.checkedRef(targetRef);
        if (!access.canRun(executorId, projectId, serverId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        long actor = access.principal().id();
        var replay = findByRequest(projectId, actor, requestId.toString());
        if (replay.isPresent()) {
            Policy existing = replay.get();
            if (existing.remoteId() != remoteId || (existing.enabled() == 1) != enabled || !existing.targetRef().equals(ref)
                    || existing.serverId() != serverId || !existing.service().equals(service)
                    || existing.executorId() != executorId) {
                throw new BusinessException(ErrorCode.SOURCE_REQUEST_CONFLICT);
            }
            return existing;
        }
        Policy current = current(projectId, remoteId).orElse(null);
        long currentVersion = current == null ? 0L : current.policyVersion();
        if (currentVersion != expectedVersion) {
            throw new BusinessException(ErrorCode.SOURCE_REQUEST_CONFLICT);
        }
        long next = expectedVersion + 1;
        LocalDateTime now = now();
        try {
            jdbc.update("""
                    INSERT INTO project_merge_build_policies
                      (project_id,remote_id,policy_version,enabled,target_ref,server_id,service,executor_id,
                       authorized_by,request_id,created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """, projectId, remoteId, next, enabled ? 1 : 0, ref, serverId, service, executorId, actor,
                    requestId.toString(), now);
        } catch (DuplicateKeyException e) {
            var raced = findByRequest(projectId, actor, requestId.toString());
            if (raced.isPresent()) {
                return raced.get();
            }
            throw new BusinessException(ErrorCode.SOURCE_REQUEST_CONFLICT, e);
        }
        return current(projectId, remoteId).orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_CONFLICT));
    }

    public Optional<Policy> current(long projectId, long remoteId) {
        access.requireRead(projectId);
        return latest(projectId, remoteId);
    }

    Optional<Policy> latest(long projectId, long remoteId) {
        return jdbc.query("""
                SELECT CAST(id AS CHAR) AS id, project_id, remote_id, policy_version, CAST(enabled AS INT) AS enabled, target_ref, server_id,
                       service, executor_id, authorized_by, request_id, CAST(created_at AS CHAR) AS created_at
                FROM project_merge_build_policies
                WHERE project_id=? AND remote_id=?
                ORDER BY policy_version DESC LIMIT 1
                """, POLICY, projectId, remoteId).stream().findFirst();
    }

    /**
     * 在已验证、已去重的 pull_request 投递上登记合并运行。无启用策略或未登记 PR 时忽略。
     * 不向 GitHub 发起网络请求：合并 SHA 必须出现在已签名 payload 的 merge_commit_sha 中，
     * 否则进入 awaiting_confirmation。
     */
    @Transactional
    public void onMergedPull(UUID delivery, JsonNode data) {
        var pull = data.path("pull_request");
        if (!pull.path("merged").asBoolean(false)) {
            return;
        }
        long remoteId = data.path("repository").path("id").asLong();
        long number = pull.path("number").asLong();
        if (remoteId <= 0 || number <= 0 || delivery == null) {
            return;
        }
        var registered = jdbc.query("""
                SELECT project_id FROM project_github_pulls WHERE remote_id=? AND pr_number=?
                """, (rs, i) -> rs.getLong("project_id"), remoteId, number);
        if (registered.isEmpty()) {
            return;
        }
        long projectId = registered.getFirst();
        var binding = jdbc.query("""
                SELECT generation FROM project_repository_bindings
                WHERE project_id=? AND remote_id=? AND active=1
                """, (rs, i) -> rs.getLong("generation"), projectId, remoteId);
        if (binding.isEmpty()) {
            return;
        }
        Optional<Policy> policy = latest(projectId, remoteId);
        if (policy.isEmpty() || policy.get().enabled() != 1) {
            return;
        }
        Policy current = policy.get();
        String baseRef = normalizeRef(pull.path("base").path("ref").asText());
        if (!current.targetRef().equals(baseRef)) {
            return;
        }
        boolean allowed = access.canRun(current.executorId(), projectId, current.serverId());
        String payloadSha = text(pull, "merge_commit_sha");
        String mergeSha = payloadSha != null && COMMIT.matcher(payloadSha).matches() ? payloadSha : null;
        String status;
        String error;
        if (!allowed) {
            status = "paused";
            error = "executor_cannot_run";
        } else if (mergeSha == null) {
            status = "awaiting_confirmation";
            error = "merge_sha_unconfirmed";
        } else {
            status = "queued";
            error = null;
        }
        var existing = findRun(remoteId, binding.getFirst(), number, current.policyVersion());
        if (existing.isPresent()) {
            reconcileExisting(existing.get(), projectId, remoteId, current, mergeSha);
            return;
        }
        String id = UUID.randomUUID().toString();
        try {
            jdbc.update("""
                    INSERT INTO project_merge_runs
                      (id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,
                       target_ref,server_id,service,executor_id,status,delivery_id,last_error,created_at,updated_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, id, projectId, remoteId, binding.getFirst(), number, mergeSha, Long.parseLong(current.id()),
                    current.policyVersion(), current.targetRef(), current.serverId(), current.service(),
                    current.executorId(), status, delivery.toString(), error, now(), now());
        } catch (DuplicateKeyException e) {
            // 并发投递已抢先插入时，按已有行确认或暂停，避免「后到且带 SHA」被直接丢掉。
            var raced = findRun(remoteId, binding.getFirst(), number, current.policyVersion());
            raced.ifPresent(row -> reconcileExisting(row, projectId, remoteId, current, mergeSha));
            return;
        }
        if (mergeSha != null && "queued".equals(status)) {
            dispatch(id, projectId, remoteId, current, mergeSha);
        }
    }

    private void reconcileExisting(MergeRun row, long projectId, long remoteId, Policy current, String mergeSha) {
        if (row.mergeSha() != null && mergeSha != null && !row.mergeSha().equals(mergeSha)) {
            jdbc.update("""
                    UPDATE project_merge_runs SET status='paused', last_error='ambiguous_merge_sha', updated_at=?
                    WHERE id=? AND status NOT IN ('paused','cancelled')
                    """, now(), row.id());
            return;
        }
        if (row.mergeSha() == null && mergeSha != null
                && ("awaiting_confirmation".equals(row.status()) || "queued".equals(row.status()))) {
            int updated = jdbc.update("""
                    UPDATE project_merge_runs
                    SET merge_sha=?, status='queued', last_error=NULL, updated_at=?
                    WHERE id=? AND merge_sha IS NULL AND status IN ('awaiting_confirmation','queued')
                    """, mergeSha, now(), row.id());
            if (updated == 1) {
                dispatch(row.id(), projectId, remoteId, current, mergeSha);
            }
        }
    }

    public Optional<MergeRun> findByJob(long projectId, String jobId) {
        if (jobId == null) {
            return Optional.empty();
        }
        return jdbc.query("""
                SELECT id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,
                       target_ref,server_id,service,executor_id,status,delivery_id,job_id,snapshot_id,last_error,
                       CAST(created_at AS CHAR) AS created_at, CAST(updated_at AS CHAR) AS updated_at
                FROM project_merge_runs WHERE project_id=? AND job_id=?
                """, RUN, projectId, jobId).stream().findFirst();
    }

    public void refreshJobStatus(long projectId, String jobId, String jobStatus) {
        if (jobId == null || jobStatus == null) {
            return;
        }
        String mapped = switch (jobStatus) {
            case "succeeded" -> "succeeded";
            case "failed", "cancelled", "uncertain" -> "failed";
            default -> null;
        };
        if (mapped == null) {
            return;
        }
        jdbc.update("""
                UPDATE project_merge_runs SET status=?, updated_at=?
                WHERE project_id=? AND job_id=? AND status IN ('queued','dispatched')
                """, mapped, now(), projectId, jobId);
    }

    /** 作业终态兜底同步，供超时扫描在没有单条 finish 时更新合并运行。 */
    public void syncTerminalJobs() {
        LocalDateTime at = now();
        jdbc.update("""
                UPDATE project_merge_runs m
                SET m.status='succeeded', m.updated_at=?
                WHERE m.status IN ('queued','dispatched') AND m.job_id IS NOT NULL
                  AND EXISTS (
                    SELECT 1 FROM project_runs r
                    WHERE r.job_id=m.job_id AND r.project_id=m.project_id AND r.status='succeeded'
                  )
                """, at);
        jdbc.update("""
                UPDATE project_merge_runs m
                SET m.status='failed', m.updated_at=?
                WHERE m.status IN ('queued','dispatched') AND m.job_id IS NOT NULL
                  AND EXISTS (
                    SELECT 1 FROM project_runs r
                    WHERE r.job_id=m.job_id AND r.project_id=m.project_id
                      AND r.status IN ('failed','cancelled','uncertain')
                  )
                """, at);
    }

    private void dispatch(String runId, long projectId, long remoteId, Policy policy, String mergeSha) {
        ProjectRunService jobs = runs.getIfAvailable();
        if (jobs == null) {
            return;
        }
        var names = jdbc.query("""
                SELECT repo_name FROM project_repository_bindings
                WHERE project_id=? AND remote_id=? AND active=1
                """, (rs, i) -> rs.getString("repo_name"), projectId, remoteId);
        if (names.isEmpty()) {
            jdbc.update("UPDATE project_merge_runs SET last_error='binding_inactive', status='paused', updated_at=? WHERE id=?",
                    now(), runId);
            return;
        }
        String snapshot = findReadySnapshot(projectId, policy.serverId(), remoteId, mergeSha);
        // 作业幂等键与合并运行绑定，重复 delivery 不会再插入第二份作业。
        UUID request = UUID.nameUUIDFromBytes(("merge-run:" + runId).getBytes(StandardCharsets.UTF_8));
        try {
            ProjectRun job = jobs.createForExecutor(projectId, policy.executorId(),
                    new RunRequest(policy.serverId(), names.getFirst(), mergeSha, request, snapshot));
            jdbc.update("""
                    UPDATE project_merge_runs
                    SET job_id=?, snapshot_id=?, status='dispatched', updated_at=?
                    WHERE id=? AND job_id IS NULL
                    """, job.jobId(), snapshot, now(), runId);
        } catch (BusinessException e) {
            // 只吸收写库前的业务拒绝（如执行人刚失去权限）；createForExecutor 对此不标记回滚，
            // 暂停记录能随 webhook 事务提交。数据库等其他异常照常上抛，由 GitHub 重投。
            jdbc.update("UPDATE project_merge_runs SET last_error=?, status='paused', updated_at=? WHERE id=? AND job_id IS NULL",
                    clip(e.getErrorCode().name().toLowerCase(java.util.Locale.ROOT)), now(), runId);
        }
    }

    private String findReadySnapshot(long projectId, long serverId, long remoteId, String commitSha) {
        var rows = jdbc.query("""
                SELECT s.snapshot_id
                FROM source_snapshots s
                JOIN source_syncs y ON y.snapshot_id=s.snapshot_id AND y.project_id=s.project_id
                    AND y.server_id=? AND y.status='ready'
                WHERE s.project_id=? AND s.remote_id=? AND s.commit_sha=?
                ORDER BY s.resolved_at DESC
                LIMIT 1
                """, (rs, i) -> rs.getString("snapshot_id"), serverId, projectId, remoteId, commitSha);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private Optional<MergeRun> findRun(long remoteId, long generation, long pullNumber, long policyVersion) {
        return jdbc.query("""
                SELECT id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,
                       target_ref,server_id,service,executor_id,status,delivery_id,job_id,snapshot_id,last_error,
                       CAST(created_at AS CHAR) AS created_at, CAST(updated_at AS CHAR) AS updated_at
                FROM project_merge_runs
                WHERE remote_id=? AND binding_generation=? AND pull_number=? AND policy_version=?
                """, RUN, remoteId, generation, pullNumber, policyVersion).stream().findFirst();
    }

    private Optional<Policy> findByRequest(long projectId, long actor, String requestId) {
        return jdbc.query("""
                SELECT CAST(id AS CHAR) AS id, project_id, remote_id, policy_version, CAST(enabled AS INT) AS enabled, target_ref, server_id,
                       service, executor_id, authorized_by, request_id, CAST(created_at AS CHAR) AS created_at
                FROM project_merge_build_policies
                WHERE project_id=? AND authorized_by=? AND request_id=?
                """, POLICY, projectId, actor, requestId).stream().findFirst();
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    static String normalizeRef(String ref) {
        if (ref == null || ref.isBlank()) {
            return "";
        }
        return ref.startsWith("refs/") ? ref : "refs/heads/" + ref;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.textValue().isBlank() ? value.textValue() : null;
    }

    private static String clip(String message) {
        if (message == null || message.isBlank()) {
            return "dispatch_failed";
        }
        return message.length() > 128 ? message.substring(0, 128) : message;
    }

}
