package cloide.server.module.repository;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 把可选的 A1 快照解析为作业、编码任务和工作区共用的仓库名与提交。
 * 只在请求携带快照时检查绑定与节点同步；旧路径不查 A2 记录。
 */
@Service
@RequiredArgsConstructor
public class SourceBaselineService {
    private static final Pattern SNAPSHOT =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern REPOSITORY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final SourceSyncStore syncs;

    public record Resolution(String snapshotId, long repositoryId, String repository, String commitSha,
            String treeSha, long generation, String syncId) { }

    /**
     * 解析调用方给出的快照或旧的仓库+提交。projectId 的读权限在读取快照前检查。
     * 不代替节点执行权限（由调用方先做 requireRun / 所有者检查）。
     */
    public Resolution resolve(long projectId, long serverId, String snapshotId, String repository, String commitSha) {
        String snapshot = normalize(snapshotId);
        String repo = normalize(repository);
        String commit = normalize(commitSha);
        if (snapshot == null) {
            if (repo == null || commit == null || !REPOSITORY.matcher(repo).matches() || !COMMIT.matcher(commit).matches()) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            return new Resolution(null, 0L, repo, commit, null, 0L, null);
        }
        if (!SNAPSHOT.matcher(snapshot).matches()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (repo != null && !REPOSITORY.matcher(repo).matches()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (commit != null && !COMMIT.matcher(commit).matches()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        access.requireRead(projectId);
        var snapshotRow = loadSnapshot(projectId, snapshot);
        if (!snapshotRow.bindingActive()) {
            throw new BusinessException(ErrorCode.SOURCE_BINDING_INACTIVE, Map.of(
                    "snapshotId", snapshot,
                    "bindingGeneration", snapshotRow.bindingGeneration(),
                    "bindingActive", false));
        }
        String boundName = repoName(snapshotRow.repositoryId(), snapshotRow.bindingGeneration());
        if (commit != null && !commit.equals(snapshotRow.commitSha())) {
            throw new BusinessException(ErrorCode.SOURCE_BASELINE_CONFLICT, conflictData(snapshot,
                    snapshotRow.commitSha(), commit, boundName, repo));
        }
        if (repo != null && !repoEqualsSnapshot(repo, boundName, snapshotRow.repositoryId())) {
            throw new BusinessException(ErrorCode.SOURCE_BASELINE_CONFLICT, conflictData(snapshot,
                    snapshotRow.commitSha(), commit == null ? snapshotRow.commitSha() : commit, boundName, repo));
        }
        var ready = syncs.findReady(projectId, snapshot, serverId);
        if (ready.isEmpty()) {
            var latest = syncs.findLatest(projectId, snapshot, serverId);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("snapshotId", snapshot);
            data.put("serverId", serverId);
            data.put("syncId", latest.map(SourceSync::syncId).orElse(null));
            data.put("state", latest.map(SourceSync::status).orElse("missing"));
            data.put("lastError", latest.map(SourceSync::lastError).orElse(null));
            throw new BusinessException(ErrorCode.SOURCE_SYNC_NOT_READY, data);
        }
        String resolvedRepo = repo != null ? repo : boundName;
        if (resolvedRepo == null || !REPOSITORY.matcher(resolvedRepo).matches()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        SourceSync sync = ready.get();
        return new Resolution(snapshot, snapshotRow.repositoryId(), resolvedRepo, snapshotRow.commitSha(),
                snapshotRow.treeSha(), snapshotRow.bindingGeneration(), sync.syncId());
    }

    private SourceIdentityService.Snapshot loadSnapshot(long projectId, String snapshotId) {
        var rows = jdbc.query("""
                SELECT s.snapshot_id,s.remote_id,s.ref,s.commit_sha,s.tree_sha,s.binding_generation,s.policy_version,
                       s.resolved_at,s.created_by,
                       CASE WHEN b.id IS NULL THEN 0 ELSE 1 END AS binding_active
                FROM source_snapshots s
                LEFT JOIN project_repository_bindings b
                    ON b.remote_id=s.remote_id AND b.generation=s.binding_generation AND b.active=1
                WHERE s.snapshot_id=? AND s.project_id=?
                """, (rs, i) -> new SourceIdentityService.Snapshot(
                        rs.getString("snapshot_id"),
                        rs.getLong("remote_id"),
                        rs.getString("ref"),
                        rs.getString("commit_sha"),
                        rs.getString("tree_sha"),
                        rs.getLong("binding_generation"),
                        rs.getLong("policy_version"),
                        rs.getObject("resolved_at", java.time.LocalDateTime.class)
                                .atOffset(java.time.ZoneOffset.UTC).toString(),
                        rs.getLong("created_by"),
                        rs.getInt("binding_active") == 1), snapshotId, projectId);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return rows.getFirst();
    }

    private String repoName(long remoteId, long generation) {
        var names = jdbc.query("""
                SELECT repo_name FROM project_repository_bindings
                WHERE remote_id=? AND generation=?
                """, (rs, i) -> rs.getString("repo_name"), remoteId, generation);
        return names.isEmpty() ? null : names.getFirst();
    }

    private static boolean repoEqualsSnapshot(String repository, String boundName, long remoteId) {
        return repository.equals(boundName) || repository.equals(Long.toString(remoteId));
    }

    private static Map<String, Object> conflictData(String snapshotId, String snapshotCommit, String providedCommit,
            String expectedRepository, String providedRepository) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("snapshotId", snapshotId);
        data.put("expectedCommitSha", snapshotCommit);
        data.put("providedCommitSha", providedCommit);
        data.put("expectedRepository", expectedRepository);
        data.put("providedRepository", providedRepository);
        return data;
    }

    private static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
