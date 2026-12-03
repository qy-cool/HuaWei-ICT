package cloide.server.module.coding;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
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
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class CodingBaselineTests {
    private static final long PROJECT = 2L, USER = 3L, NODE = 4L, REMOTE = 88L;
    private static final String COMMIT = "a".repeat(40);
    private static final String TREE = "b".repeat(40);
    private static final String SNAPSHOT = "11111111-1111-1111-1111-111111111111";
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
    private final ProjectAccess access = org.mockito.Mockito.mock(ProjectAccess.class);
    private JdbcTemplate jdbc;
    private CodingService service;
    private TransactionTemplate tx;

    @BeforeEach
    void open() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V43__project_coding_tasks.sql"),
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V51__repository_source_identity.sql"),
                new ClassPathResource("db/migration/V53__source_syncs.sql"),
                new ClassPathResource("db/migration/V55__coding_snapshot_baselines.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        service = new CodingService(jdbc, access, new ObjectMapper(), clock,
                new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc)), null);
        when(access.principal()).thenReturn(new AuthenticatedUser(USER, "dev", "user", "approved", null, null));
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
    void snapshotTaskStoresResolvedSourceAndDispatchOmitsSnapshotId() {
        insertSync("ready");
        var created = tx.execute(s -> service.create(PROJECT, snapshotCreate(UUID.randomUUID(), null, null)));
        assertEquals(SNAPSHOT, created.snapshotId());
        assertEquals("orders", created.repository());
        assertEquals(COMMIT, created.baseSha());
        var dispatch = tx.execute(s -> service.poll(NODE, new CodingNodeController.Poll(UUID.randomUUID(), PROJECT, "orders", null)));
        assertEquals("start", dispatch.get("action"));
        assertEquals(COMMIT, dispatch.get("baseSha"));
        assertFalse(dispatch.containsKey("snapshotId"));
        assertFalse(dispatch.containsKey("snapshot_id"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks WHERE snapshot_id=?", Integer.class, SNAPSHOT));
    }

    @Test
    void unsyncedOrRevokedSnapshotDoesNotInsertATask() {
        var missing = assertThrows(BusinessException.class,
                () -> tx.execute(s -> service.create(PROJECT, snapshotCreate(UUID.randomUUID(), null, null))));
        assertEquals(ErrorCode.SOURCE_SYNC_NOT_READY, missing.getErrorCode());
        assertEquals("missing", ((Map<?, ?>) missing.getData()).get("state"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class));

        insertSync("preparing");
        assertEquals(ErrorCode.SOURCE_SYNC_NOT_READY, assertThrows(BusinessException.class,
                () -> tx.execute(s -> service.create(PROJECT, snapshotCreate(UUID.randomUUID(), null, null)))).getErrorCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class));

        jdbc.update("DELETE FROM source_syncs");
        insertSync("ready");
        jdbc.update("UPDATE project_repository_bindings SET active=NULL WHERE remote_id=?", REMOTE);
        assertEquals(ErrorCode.SOURCE_BINDING_INACTIVE, assertThrows(BusinessException.class,
                () -> tx.execute(s -> service.create(PROJECT, snapshotCreate(UUID.randomUUID(), null, null)))).getErrorCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class));
    }

    @Test
    void inconsistentLegacyFieldsAreRejectedAndConsistentReplayWorks() {
        insertSync("ready");
        var conflict = assertThrows(BusinessException.class,
                () -> tx.execute(s -> service.create(PROJECT, snapshotCreate(UUID.randomUUID(), "orders", "c".repeat(40)))));
        assertEquals(ErrorCode.SOURCE_BASELINE_CONFLICT, conflict.getErrorCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class));

        UUID requestId = UUID.randomUUID();
        var first = tx.execute(s -> service.create(PROJECT, snapshotCreate(requestId, null, null)));
        var second = tx.execute(s -> service.create(PROJECT, snapshotCreate(requestId, "orders", COMMIT)));
        assertEquals(first.taskId(), second.taskId());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class));
    }

    private CodingController.Create snapshotCreate(UUID requestId, String repository, String baseSha) {
        return new CodingController.Create(requestId, NODE, repository, baseSha, "edit", null, false, SNAPSHOT);
    }

    private void insertSync(String status) {
        jdbc.update("""
                INSERT INTO source_syncs
                  (sync_id, project_id, repository_id, snapshot_id, server_id, created_by, binding_generation,
                   commit_sha, tree_sha, status, deadline, created_at, updated_at)
                VALUES (?,?,?,?,?,5,1,?,?,?,'2099-01-01 00:00:00',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), PROJECT, REMOTE, SNAPSHOT, NODE, COMMIT, TREE, status);
    }
}
