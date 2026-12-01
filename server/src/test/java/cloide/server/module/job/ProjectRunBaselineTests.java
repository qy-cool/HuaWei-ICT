package cloide.server.module.job;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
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
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class ProjectRunBaselineTests {
    private static final long PROJECT = 2L, USER = 3L, NODE = 4L, REMOTE = 88L;
    private static final String COMMIT = "a".repeat(40);
    private static final String TREE = "b".repeat(40);
    private static final String SNAPSHOT = "11111111-1111-1111-1111-111111111111";
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
    private final ProjectAccess access = mock(ProjectAccess.class);
    private JdbcTemplate jdbc;
    private ProjectRunService service;
    private TransactionTemplate tx;

    @BeforeEach
    void open() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V39__create_project_runs.sql"),
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V51__repository_source_identity.sql"),
                new ClassPathResource("db/migration/V52__project_runs_sweep_index.sql"),
                new ClassPathResource("db/migration/V53__source_syncs.sql"),
                new ClassPathResource("db/migration/V54__snapshot_baselines.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        service = new ProjectRunService(new ProjectRunStore(jdbc), access,
                new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc)), clock,
                new DefaultListableBeanFactory().getBeanProvider(RunWakeupEvents.class));
        when(access.canRun(USER, PROJECT, NODE)).thenReturn(true);
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id, remote_id, owner_name, repo_name, default_branch, installation_id, generation, active, linked_by)
                VALUES (?,?, 'acme', 'orders', 'main', 17, 1, 1, 5)
                """, PROJECT, REMOTE);
        jdbc.update("""
                INSERT INTO source_snapshots
                  (snapshot_id, project_id, remote_id, ref, commit_sha, tree_sha, binding_generation, policy_version, resolved_at, created_by)
                VALUES (?,?,?,'refs/heads/main',?,?,1,1,CURRENT_TIMESTAMP(6),5)
                """, SNAPSHOT, PROJECT, REMOTE, COMMIT, TREE);
    }

    @AfterEach
    void close() {
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    @Test
    void snapshotRunStoresResolvedSourceAndKeepsV1Dispatch() {
        insertSync("ready");
        var request = new RunRequest(NODE, null, null, UUID.randomUUID(), SNAPSHOT);
        var run = tx.execute(status -> service.create(PROJECT, USER, request));
        assertEquals(SNAPSHOT, run.snapshotId());
        assertEquals("orders", run.repository());
        assertEquals(COMMIT, run.commitSha());
        var dispatch = tx.execute(status -> service.next(NODE)).orElseThrow();
        assertEquals("job.execute", dispatch.type());
        assertEquals("orders", dispatch.payload().get("repository"));
        assertEquals(COMMIT, dispatch.payload().get("commit_sha"));
        assertFalse(dispatch.payload().containsKey("snapshot_id"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs WHERE snapshot_id=?", Integer.class, SNAPSHOT));
    }

    @Test
    void unsyncedSnapshotDoesNotInsertARun() {
        var request = new RunRequest(NODE, null, null, UUID.randomUUID(), SNAPSHOT);
        var error = assertThrows(BusinessException.class,
                () -> tx.execute(status -> service.create(PROJECT, USER, request)));
        assertEquals(ErrorCode.SOURCE_SYNC_NOT_READY, error.getErrorCode());
        assertEquals("missing", ((Map<?, ?>) error.getData()).get("state"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs", Integer.class));
    }

    @Test
    void idempotentSnapshotRequestReplaysTheSameJob() {
        insertSync("ready");
        UUID requestId = UUID.randomUUID();
        var first = tx.execute(status -> service.create(PROJECT, USER, new RunRequest(NODE, null, null, requestId, SNAPSHOT)));
        var second = tx.execute(status -> service.create(PROJECT, USER, new RunRequest(NODE, "orders", COMMIT, requestId, SNAPSHOT)));
        assertEquals(first.jobId(), second.jobId());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs", Integer.class));
    }

    private void insertSync(String status) {
        jdbc.update("""
                INSERT INTO source_syncs
                  (sync_id, project_id, repository_id, snapshot_id, server_id, created_by, binding_generation,
                   commit_sha, tree_sha, status, deadline, created_at, updated_at)
                VALUES ('33333333-3333-3333-3333-333333333333',?,?,?,?,5,1,?,?,?,'2099-01-01 00:00:00',
                        CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, PROJECT, REMOTE, SNAPSHOT, NODE, COMMIT, TREE, status);
    }
}
