package cloide.server.module.release;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.MergeBuildService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class ReleaseProvenanceService {
    public record NodeReceipt(long serverId, String status, String evidence) {}
    public record Provenance(String releaseId, String environment, String service, List<NodeReceipt> nodeReceipts,
            String artifactId, String artifactSha256, String producerJobId, Long sourceNodeId, String checkoutSha,
            String snapshotId, Long repositoryId, Long pullNumber, String mergeSha, String taskId, String testStatus,
            String source, String signatureEvidence, String probeEvidence) {}

    private final JdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ObjectProvider<MergeBuildService> merges;

    public ReleaseProvenanceService(JdbcTemplate jdbc, ProjectAccess access,
            ObjectProvider<MergeBuildService> merges) {
        this.jdbc = jdbc;
        this.access = access;
        this.merges = merges;
    }

    public Provenance read(long projectId, String releaseId) {
        access.requireRead(projectId);
        var releases = jdbc.query("""
                SELECT r.id, r.environment, r.service, r.artifact_id, r.status, r.evidence,
                       a.run_id, a.sha256, a.source_node_id, a.commit_sha, a.uploaded_by
                FROM project_releases r
                JOIN project_artifacts a ON a.id=r.artifact_id AND a.project_id=r.project_id
                WHERE r.project_id=? AND r.id=?
                """, (rs, i) -> Map.of(
                        "id", rs.getString("id"),
                        "environment", rs.getString("environment"),
                        "service", rs.getString("service"),
                        "artifactId", rs.getString("artifact_id"),
                        "releaseStatus", rs.getString("status"),
                        "evidence", rs.getString("evidence") == null ? "" : rs.getString("evidence"),
                        "runId", rs.getString("run_id") == null ? "" : rs.getString("run_id"),
                        "sha256", rs.getString("sha256"),
                        "sourceNodeId", rs.getObject("source_node_id") == null ? "" : String.valueOf(rs.getLong("source_node_id")),
                        "commitSha", rs.getString("commit_sha") == null ? "" : rs.getString("commit_sha")
                ), projectId, releaseId);
        if (releases.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        var row = releases.getFirst();
        List<NodeReceipt> receipts = new ArrayList<>();
        jdbc.query("""
                SELECT e.actor_id, e.status, e.detail
                FROM release_events e
                WHERE e.release_id=? AND e.actor_type='node'
                ORDER BY e.seq
                """, rs -> {
            Long actor = rs.getObject("actor_id", Long.class);
            receipts.add(new NodeReceipt(actor == null ? 0L : actor, rs.getString("status"), rs.getString("detail")));
        }, releaseId);
        String jobId = emptyToNull(row.get("runId"));
        String snapshotId = null, testStatus = null, taskId = null, mergeSha = null;
        Long repositoryId = null, pullNumber = null;
        Long sourceNodeId = row.get("sourceNodeId").isBlank() ? null : Long.parseLong(row.get("sourceNodeId"));
        if (jobId != null) {
            var jobs = jdbc.query("""
                    SELECT status, snapshot_id FROM project_runs WHERE project_id=? AND job_id=?
                    """, (rs, i) -> Map.of(
                            "status", rs.getString("status"),
                            "snapshotId", rs.getString("snapshot_id") == null ? "" : rs.getString("snapshot_id")
                    ), projectId, jobId);
            if (!jobs.isEmpty()) {
                testStatus = jobs.getFirst().get("status");
                snapshotId = emptyToNull(jobs.getFirst().get("snapshotId"));
            }
            var merge = merges.getIfAvailable();
            if (merge != null) {
                var run = merge.findByJob(projectId, jobId);
                if (run.isPresent()) {
                    mergeSha = run.get().mergeSha();
                    repositoryId = run.get().remoteId();
                    pullNumber = run.get().pullNumber();
                    if (snapshotId == null) {
                        snapshotId = run.get().snapshotId();
                    }
                    // A5：经合并运行的 PR 反查平台编码任务（即需求来源）；PR 不是平台任务发起的则保持为空。
                    taskId = jdbc.query("""
                            SELECT task_id FROM project_github_pulls WHERE project_id=? AND remote_id=? AND pr_number=?
                            """, (rs, i) -> rs.getString("task_id"), projectId, repositoryId, pullNumber)
                            .stream().findFirst().orElse(null);
                }
            }
        }
        String source = sourceNodeId == null
                ? "manual_upload_missing_node_origin"
                : (mergeSha == null ? "node_build_without_merge_run" : "merge_build");
        return new Provenance(row.get("id"), row.get("environment"), row.get("service"), receipts,
                row.get("artifactId"), row.get("sha256"), jobId, sourceNodeId,
                emptyToNull(row.get("commitSha")), snapshotId, repositoryId, pullNumber, mergeSha, taskId, testStatus,
                source, emptyToNull(row.get("evidence")), firstProbe(receipts));
    }

    private static String firstProbe(List<NodeReceipt> receipts) {
        for (var receipt : receipts) {
            if (receipt.evidence() != null && !receipt.evidence().isBlank()) {
                return receipt.evidence();
            }
        }
        return null;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
