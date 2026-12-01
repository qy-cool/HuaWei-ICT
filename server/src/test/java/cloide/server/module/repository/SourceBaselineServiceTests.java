package cloide.server.module.repository;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class SourceBaselineServiceTests {
    private static final long PROJECT = 2L, NODE = 4L, REMOTE = 88L;
    private static final String COMMIT = "a".repeat(40);
    private static final String TREE = "b".repeat(40);
    private static final String SNAPSHOT = "11111111-1111-1111-1111-111111111111";
    private final ProjectAccess access = mock(ProjectAccess.class);
    private JdbcTemplate jdbc;
    private SourceBaselineService baselines;

    @BeforeEach
    void open() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V51__repository_source_identity.sql"),
                new ClassPathResource("db/migration/V53__source_syncs.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        baselines = new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc));
        bind(1, 1);
        snapshot(SNAPSHOT, PROJECT, 1);
    }

    @AfterEach
    void close() {
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    @Test
    void legacyFieldsPassThroughWithoutSync() {
        var resolved = baselines.resolve(PROJECT, NODE, null, "orders", COMMIT);
        assertNull(resolved.snapshotId());
        assertEquals("orders", resolved.repository());
        assertEquals(COMMIT, resolved.commitSha());
    }

    @Test
    void snapshotOnlyUsesBoundRepoNameWhenReady() {
        readySync(SNAPSHOT, NODE);
        var resolved = baselines.resolve(PROJECT, NODE, SNAPSHOT, null, null);
        assertEquals(SNAPSHOT, resolved.snapshotId());
        assertEquals("orders", resolved.repository());
        assertEquals(COMMIT, resolved.commitSha());
        assertEquals(REMOTE, resolved.repositoryId());
        assertNotNull(resolved.syncId());
    }

    @Test
    void consistentOldFieldsWithSnapshotAreAccepted() {
        readySync(SNAPSHOT, NODE);
        var resolved = baselines.resolve(PROJECT, NODE, SNAPSHOT, "orders", COMMIT);
        assertEquals("orders", resolved.repository());
        resolved = baselines.resolve(PROJECT, NODE, SNAPSHOT, Long.toString(REMOTE), COMMIT);
        assertEquals(Long.toString(REMOTE), resolved.repository());
    }

    @Test
    void conflictingCommitOrRepositoryIsRejected() {
        readySync(SNAPSHOT, NODE);
        var commit = assertThrows(BusinessException.class,
                () -> baselines.resolve(PROJECT, NODE, SNAPSHOT, "orders", "c".repeat(40)));
        assertEquals(ErrorCode.SOURCE_BASELINE_CONFLICT, commit.getErrorCode());
        assertEquals(COMMIT, ((Map<?, ?>) commit.getData()).get("expectedCommitSha"));
        var repo = assertThrows(BusinessException.class,
                () -> baselines.resolve(PROJECT, NODE, SNAPSHOT, "other", COMMIT));
        assertEquals(ErrorCode.SOURCE_BASELINE_CONFLICT, repo.getErrorCode());
        assertEquals("orders", ((Map<?, ?>) repo.getData()).get("expectedRepository"));
        assertEquals("other", ((Map<?, ?>) repo.getData()).get("providedRepository"));
    }

    @Test
    void missingOrInFlightSyncReturnsLocatableState() {
        var missing = assertThrows(BusinessException.class,
                () -> baselines.resolve(PROJECT, NODE, SNAPSHOT, null, null));
        assertEquals(ErrorCode.SOURCE_SYNC_NOT_READY, missing.getErrorCode());
        assertEquals("missing", ((Map<?, ?>) missing.getData()).get("state"));
        assertEquals(NODE, ((Map<?, ?>) missing.getData()).get("serverId"));

        insertSync("22222222-2222-2222-2222-222222222222", SNAPSHOT, NODE, "transferring");
        var inflight = assertThrows(BusinessException.class,
                () -> baselines.resolve(PROJECT, NODE, SNAPSHOT, null, null));
        assertEquals(ErrorCode.SOURCE_SYNC_NOT_READY, inflight.getErrorCode());
        assertEquals("transferring", ((Map<?, ?>) inflight.getData()).get("state"));
        assertEquals("22222222-2222-2222-2222-222222222222", ((Map<?, ?>) inflight.getData()).get("syncId"));
    }

    @Test
    void inactiveBindingIsRejectedEvenIfSyncIsReady() {
        readySync(SNAPSHOT, NODE);
        jdbc.update("UPDATE project_repository_bindings SET active=NULL WHERE remote_id=? AND generation=1", REMOTE);
        var revoked = assertThrows(BusinessException.class,
                () -> baselines.resolve(PROJECT, NODE, SNAPSHOT, null, null));
        assertEquals(ErrorCode.SOURCE_BINDING_INACTIVE, revoked.getErrorCode());
        assertEquals(false, ((Map<?, ?>) revoked.getData()).get("bindingActive"));
        assertEquals(1L, ((Map<?, ?>) revoked.getData()).get("bindingGeneration"));
    }

    @Test
    void foreignSnapshotIsNotFound() {
        readySync(SNAPSHOT, NODE);
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> baselines.resolve(99L, NODE, SNAPSHOT, null, null)).getErrorCode());
    }

    @Test
    void incompleteLegacySourceIsRejected() {
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> baselines.resolve(PROJECT, NODE, null, "orders", null)).getErrorCode());
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> baselines.resolve(PROJECT, NODE, "not-a-uuid", null, null)).getErrorCode());
    }

    private void bind(long generation, int active) {
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id, remote_id, owner_name, repo_name, default_branch, installation_id, generation, active, linked_by)
                VALUES (?,?, 'acme', 'orders', 'main', 17, ?, ?, 5)
                """, PROJECT, REMOTE, generation, active);
    }

    private void snapshot(String id, long project, long generation) {
        jdbc.update("""
                INSERT INTO source_snapshots
                  (snapshot_id, project_id, remote_id, ref, commit_sha, tree_sha, binding_generation, policy_version, resolved_at, created_by)
                VALUES (?,?,?,'refs/heads/main',?,?,?,1,CURRENT_TIMESTAMP(6),5)
                """, id, project, REMOTE, COMMIT, TREE, generation);
    }

    private void readySync(String snapshotId, long serverId) {
        insertSync("33333333-3333-3333-3333-333333333333", snapshotId, serverId, "ready");
    }

    private void insertSync(String syncId, String snapshotId, long serverId, String status) {
        jdbc.update("""
                INSERT INTO source_syncs
                  (sync_id, project_id, repository_id, snapshot_id, server_id, created_by, binding_generation,
                   commit_sha, tree_sha, status, deadline, created_at, updated_at)
                VALUES (?,?,?,?,?,5,1,?,?,?,'2099-01-01 00:00:00',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, syncId, PROJECT, REMOTE, snapshotId, serverId, COMMIT, TREE, status);
    }
}
