package cloide.server.module.release;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.MergeBuildService;
import java.time.LocalDateTime;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** 发布溯源只读：按已落库的制品、作业与合并运行拼证据，不为历史行回填虚构合并证明。 */
class ReleaseProvenanceTests {
    private final ProjectAccess access = mock(ProjectAccess.class);
    private JdbcTemplate jdbc;
    private ReleaseProvenanceService provenance;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V39__create_project_runs.sql"),
                new ClassPathResource("db/migration/V42__project_artifacts_and_releases.sql"),
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V50__artifact_build_origin.sql"),
                new ClassPathResource("db/migration/V52__project_runs_sweep_index.sql"),
                new ClassPathResource("db/migration/V54__snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V58__merge_build_runs.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        var factory = new DefaultListableBeanFactory();
        var merges = new MergeBuildService(jdbc, access, mock(cloide.server.module.repository.RepositoryService.class),
                factory.getBeanProvider(cloide.server.module.job.ProjectRunService.class),
                java.time.Clock.systemUTC());
        factory.registerSingleton("mergeBuildService", merges);
        provenance = new ReleaseProvenanceService(jdbc, access, factory.getBeanProvider(MergeBuildService.class));
    }

    @AfterEach
    void close() {
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    private String insertArtifact(String runId, Long sourceNode, String sha) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_artifacts
                  (id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at,source_node_id)
                VALUES (?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6),?)
                """, id, 1, runId, "orders", "a".repeat(40), "static-tar", sha, 4, 5, sourceNode);
        return id;
    }

    private String insertRelease(String artifactId, String evidence) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO release_targets (project_id,environment,service,generation) VALUES (1,'test','orders',1)
                """);
        jdbc.update("""
                INSERT INTO project_releases
                  (id,request_id,project_id,environment,service,server_id,generation,action,artifact_id,status,
                   evidence,requested_by,created_at)
                VALUES (?,?,1,'test','orders',11,1,'deploy',?,'healthy',?,5,CURRENT_TIMESTAMP(6))
                """, id, UUID.randomUUID().toString(), artifactId, evidence);
        jdbc.update("""
                INSERT INTO release_events (release_id,status,actor_type,actor_id,detail,created_at)
                VALUES (?,'healthy','node',11,?,CURRENT_TIMESTAMP(6))
                """, id, "probe healthy");
        return id;
    }

    @Test
    void missingReleaseIsNotFound() {
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> provenance.read(1, UUID.randomUUID().toString())).getErrorCode());
    }

    @Test
    void manualUploadDoesNotInventMergeEvidence() {
        String artifact = insertArtifact(UUID.randomUUID().toString(), null, "1".repeat(64));
        String release = insertRelease(artifact, "manual");
        var view = provenance.read(1, release);
        assertEquals("manual_upload_missing_node_origin", view.source());
        assertNull(view.mergeSha());
        assertNull(view.pullNumber());
        assertNull(view.sourceNodeId());
        assertEquals("probe healthy", view.probeEvidence());
        assertEquals(1, view.nodeReceipts().size());
    }

    @Test
    void mergeRunIsLinkedWhenTheProducerJobMatches() {
        String job = UUID.randomUUID().toString();
        String snapshot = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id,project_id,server_id,created_by,repository,commit_sha,snapshot_id,status,exit_code,output,request_id,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6))
                """, job, 1, 11, 7, "orders", "a".repeat(40), snapshot, "succeeded", 0, "ok", UUID.randomUUID().toString());
        String artifact = insertArtifact(job, 11L, "2".repeat(64));
        String release = insertRelease(artifact, "signed");
        jdbc.update("""
                INSERT INTO project_merge_runs
                  (id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,target_ref,
                   server_id,service,executor_id,status,delivery_id,job_id,snapshot_id,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), 1, 8, 1, 9, "a".repeat(40), 1, 1, "refs/heads/main", 11, "orders", 7,
                "succeeded", UUID.randomUUID().toString(), job, snapshot);
        String task = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_github_pulls
                  (project_id,remote_id,task_id,pr_number,head_sha,base_sha,pr_state,remote_updated,requested_by)
                VALUES (1,8,?,9,?,?,'merged','2026-12-01T10:00:00Z',7)
                """, task, "c".repeat(40), "d".repeat(40));
        var view = provenance.read(1, release);
        assertEquals(task, view.taskId());
        assertEquals("merge_build", view.source());
        assertEquals("a".repeat(40), view.mergeSha());
        assertEquals(8L, view.repositoryId());
        assertEquals(9L, view.pullNumber());
        assertEquals(job, view.producerJobId());
        assertEquals(11L, view.sourceNodeId());
        assertEquals(snapshot, view.snapshotId());
        assertEquals("succeeded", view.testStatus());
        assertEquals("signed", view.signatureEvidence());
    }
}
