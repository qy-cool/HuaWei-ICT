package cloide.server.module.job;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.repository.MergeBuildService;
import cloide.server.module.repository.RepositoryService;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.module.job.ProjectRunService;
import cloide.server.module.job.ProjectRunStore;
import cloide.server.module.job.RunWakeupEvents;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** A4 合并策略、合并运行去重与作业派发：H2 夹具，不访问真实 GitHub。 */
class MergeBuildTests {
    private static final long PROJECT = 1L, REMOTE = 8L, NODE = 11L, EXECUTOR = 7L, ADMIN = 5L;
    private static final String SHA = "a".repeat(40);
    private static final String OTHER = "b".repeat(40);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T08:00:00Z"), ZoneOffset.UTC);
    private final ProjectAccess access = mock(ProjectAccess.class);
    private final RepositoryService repositories = mock(RepositoryService.class);
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private MergeBuildService merges;
    private ProjectRunService runs;
    private TransactionTemplate tx;

    @BeforeEach
    void open() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V39__create_project_runs.sql"),
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V51__repository_source_identity.sql"),
                new ClassPathResource("db/migration/V52__project_runs_sweep_index.sql"),
                new ClassPathResource("db/migration/V53__source_syncs.sql"),
                new ClassPathResource("db/migration/V54__snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V58__merge_build_runs.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var factory = new DefaultListableBeanFactory();
        runs = new ProjectRunService(new ProjectRunStore(jdbc), access,
                new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc)), clock,
                factory.getBeanProvider(RunWakeupEvents.class));
        factory.registerSingleton("projectRunService", runs);
        merges = new MergeBuildService(jdbc, access, repositories, factory.getBeanProvider(ProjectRunService.class),
                clock);
        var mergeFactory = new DefaultListableBeanFactory();
        mergeFactory.registerSingleton("mergeBuildService", merges);
        runs.attachMergeBuilds(mergeFactory.getBeanProvider(MergeBuildService.class));
        when(access.principal()).thenReturn(new AuthenticatedUser(ADMIN, "operator", "admin", "approved", null, null));
        when(access.canRun(EXECUTOR, PROJECT, NODE)).thenReturn(true);
        when(repositories.activeBinding(PROJECT, REMOTE))
                .thenReturn(new RepositoryService.ActiveBinding(PROJECT, REMOTE, "acme", "orders", "main", 17, 1));
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id,remote_id,owner_name,repo_name,default_branch,installation_id,generation,active,linked_by,linked_at)
                VALUES (?,?,?,?,?,?,?,1,?,CURRENT_TIMESTAMP(6))
                """, PROJECT, REMOTE, "acme", "orders", "main", 17, 1, ADMIN);
        jdbc.update("""
                INSERT INTO project_github_pulls
                  (project_id,remote_id,task_id,pr_number,head_sha,base_sha,pr_state,remote_updated,requested_by)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, PROJECT, REMOTE, UUID.randomUUID().toString(), 9, "c".repeat(40), "d".repeat(40), "open",
                "2026-12-01T07:00:00Z", EXECUTOR);
    }

    @AfterEach
    void close() {
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    private MergeBuildService.Policy enable() {
        return merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 0, true, "refs/heads/main", NODE, "orders", EXECUTOR);
    }

    private void merged(UUID delivery, String sha) throws Exception {
        var payload = Map.of(
                "installation", Map.of("id", 17),
                "repository", Map.of("id", REMOTE),
                "pull_request", Map.of(
                        "number", 9,
                        "merged", true,
                        "state", "closed",
                        "base", Map.of("ref", "main"),
                        "merge_commit_sha", sha == null ? "" : sha,
                        "updated_at", "2026-12-01T08:00:00Z"));
        // Jackson 不允许 Map 里的 null，空字符串表示尚未确认。
        if (sha == null) {
            payload = Map.of(
                    "installation", Map.of("id", 17),
                    "repository", Map.of("id", REMOTE),
                    "pull_request", Map.of(
                            "number", 9,
                            "merged", true,
                            "state", "closed",
                            "base", Map.of("ref", "main"),
                            "updated_at", "2026-12-01T08:00:00Z"));
        }
        merges.onMergedPull(delivery, json.valueToTree(payload));
    }

    private MergeBuildService.MergeRun run() {
        return jdbc.query("""
                SELECT id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,
                       target_ref,server_id,service,executor_id,status,delivery_id,job_id,snapshot_id,last_error,
                       CAST(created_at AS CHAR) AS created_at, CAST(updated_at AS CHAR) AS updated_at
                FROM project_merge_runs
                """, new org.springframework.jdbc.core.DataClassRowMapper<>(MergeBuildService.MergeRun.class))
                .getFirst();
    }

    @Test
    void policyIsVersionedAndIdempotentForTheSameRequest() {
        UUID request = UUID.randomUUID();
        var first = merges.upsert(PROJECT, REMOTE, request, 0, true, "refs/heads/main", NODE, "orders", EXECUTOR);
        assertEquals(1, first.policyVersion());
        assertEquals(1, first.enabled());
        assertEquals(first.id(), merges.upsert(PROJECT, REMOTE, request, 0, true, "refs/heads/main", NODE, "orders",
                EXECUTOR).id());
        assertEquals(ErrorCode.SOURCE_REQUEST_CONFLICT, assertThrows(BusinessException.class,
                () -> merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 0, true, "refs/heads/main", NODE, "orders",
                        EXECUTOR)).getErrorCode());
        var next = merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 1, false, "refs/heads/main", NODE, "orders",
                EXECUTOR);
        assertEquals(2, next.policyVersion());
        assertEquals(0, next.enabled());
        when(access.canRun(EXECUTOR, PROJECT, NODE)).thenReturn(false);
        assertEquals(ErrorCode.FORBIDDEN, assertThrows(BusinessException.class,
                () -> merges.upsert(PROJECT, REMOTE, UUID.randomUUID(), 2, true, "refs/heads/main", NODE, "orders",
                        EXECUTOR)).getErrorCode());
    }

    @Test
    void mergedWebhookWithoutPolicyOrUnregisteredPullIsIgnored() throws Exception {
        merged(UUID.randomUUID(), SHA);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_merge_runs", Integer.class));
        enable();
        jdbc.update("DELETE FROM project_github_pulls");
        merged(UUID.randomUUID(), SHA);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_merge_runs", Integer.class));
    }

    @Test
    void confirmedMergeDispatchesOneJobAndReplayDoesNotCreateAnother() throws Exception {
        enable();
        UUID delivery = UUID.randomUUID();
        merged(delivery, SHA);
        var first = run();
        assertEquals("dispatched", first.status());
        assertEquals(SHA, first.mergeSha());
        assertNotNull(first.jobId());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs", Integer.class));
        merged(UUID.randomUUID(), SHA);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_merge_runs", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs", Integer.class));
        assertEquals(first.jobId(), run().jobId());
        // 作业须先被节点领取，finish 才接受终态；失败输出保留且不得再派第二份作业。
        assertEquals("job.execute", tx.execute(ignored -> runs.next(NODE)).orElseThrow().type());
        tx.executeWithoutResult(ignored -> runs.accepted(NODE, first.jobId()));
        tx.executeWithoutResult(ignored -> runs.finish(NODE, first.jobId(), "failed", 1, "tests failed"));
        assertEquals("failed", run().status());
        assertEquals("failed", runs.read(PROJECT, first.jobId()).status());
        assertEquals("tests failed", runs.read(PROJECT, first.jobId()).output());
    }

    @Test
    void unconfirmedShaWaitsAndLaterDeliveryConfirmsOnce() throws Exception {
        enable();
        merged(UUID.randomUUID(), null);
        assertEquals("awaiting_confirmation", run().status());
        assertNull(run().mergeSha());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs", Integer.class));
        merged(UUID.randomUUID(), SHA);
        assertEquals("dispatched", run().status());
        assertEquals(SHA, run().mergeSha());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs", Integer.class));
        merged(UUID.randomUUID(), SHA);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs", Integer.class));
    }

    @Test
    void conflictingMergeShasPauseTheRunAndDoNotDispatchASecondJob() throws Exception {
        enable();
        merged(UUID.randomUUID(), SHA);
        String job = run().jobId();
        merged(UUID.randomUUID(), OTHER);
        assertEquals("paused", run().status());
        assertEquals("ambiguous_merge_sha", run().lastError());
        assertEquals(job, run().jobId());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs", Integer.class));
    }

    @Test
    void readySnapshotIsAttachedWhenPresentOnThePolicyNode() throws Exception {
        String snapshot = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO source_snapshots
                  (snapshot_id,project_id,remote_id,ref,commit_sha,tree_sha,binding_generation,policy_version,resolved_at,created_by)
                VALUES (?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6),?)
                """, snapshot, PROJECT, REMOTE, "refs/heads/main", SHA, "e".repeat(40), 1, 0, EXECUTOR);
        jdbc.update("""
                INSERT INTO source_syncs
                  (sync_id,project_id,repository_id,snapshot_id,server_id,created_by,binding_generation,commit_sha,tree_sha,
                   status,deadline,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,'ready',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), PROJECT, REMOTE, snapshot, NODE, EXECUTOR, 1, SHA, "e".repeat(40));
        enable();
        merged(UUID.randomUUID(), SHA);
        assertEquals(snapshot, run().snapshotId());
        assertEquals(snapshot, runs.read(PROJECT, run().jobId()).snapshotId());
        assertEquals("orders", runs.read(PROJECT, run().jobId()).repository());
        assertEquals(SHA, runs.read(PROJECT, run().jobId()).commitSha());
    }

    @Test
    void executorLosingRunPermissionBeforeDispatchPausesWithoutAJob() throws Exception {
        enable();
        // 登记时仍可执行，派发前一刻失去权限：记录暂停原因，不创建作业。
        when(access.canRun(EXECUTOR, PROJECT, NODE)).thenReturn(true, false);
        merged(UUID.randomUUID(), SHA);
        assertEquals("paused", run().status());
        assertEquals("forbidden", run().lastError());
        assertNull(run().jobId());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs", Integer.class));
    }
}
