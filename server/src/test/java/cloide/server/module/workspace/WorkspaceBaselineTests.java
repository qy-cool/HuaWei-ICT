package cloide.server.module.workspace;

import static org.junit.jupiter.api.Assertions.*;
import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.module.workspace.service.WorkspaceService;
import cloide.server.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

class WorkspaceBaselineTests {
    private static final long PROJECT = 50L, OWNER = 2L, NODE = 13L, REMOTE = 88L;
    private static final String COMMIT = "a".repeat(40);
    private static final String TREE = "b".repeat(40);
    private static final String SNAPSHOT = "11111111-1111-1111-1111-111111111111";
    private static final String SNAPSHOT_B = "22222222-2222-2222-2222-222222222222";
    private static final String KEY = "01234567890123456789012345678901";
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
    private JdbcTemplate jdbc;
    private ProjectAccess access;
    private WorkspaceService workspaces;
    private TransactionTemplate tx;

    @BeforeEach
    void open() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                CREATE TABLE users(id BIGINT PRIMARY KEY, role VARCHAR(20), review_status VARCHAR(20));
                CREATE TABLE servers(id BIGINT PRIMARY KEY, deleted INT);
                """);
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V38__project_members_environments_and_nodes.sql"),
                new ClassPathResource("db/migration/V41__browser_workspaces.sql"),
                new ClassPathResource("db/migration/V46__workspace_runtime.sql"),
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V51__repository_source_identity.sql"),
                new ClassPathResource("db/migration/V53__source_syncs.sql"),
                new ClassPathResource("db/migration/V56__workspace_snapshot_baselines.sql")).execute(db);
        jdbc.update("INSERT INTO users VALUES (1,'admin','approved'),(2,'user','approved'),(3,'user','approved'),(4,'user','approved')");
        jdbc.update("INSERT INTO servers VALUES (13,0)");
        jdbc.update("INSERT INTO projects(id,name) VALUES (50,'orders')");
        jdbc.update("INSERT INTO project_members VALUES (50,2,'developer'),(50,3,'owner'),(50,4,'developer')");
        jdbc.update("INSERT INTO project_nodes VALUES (13,50,'dev')");
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id, remote_id, owner_name, repo_name, default_branch, installation_id, generation, active, linked_by)
                VALUES (50,88,'acme','orders','main',17,1,1,5)
                """);
        insertSnapshot(SNAPSHOT, COMMIT);
        insertSnapshot(SNAPSHOT_B, "c".repeat(40));
        access = new ProjectAccess(jdbc);
        workspaces = new WorkspaceService(jdbc, access, clock, "ide.example.test",
                "https://console.example.test", KEY, false,
                new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc)));
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        login(1);
    }

    @AfterEach
    void close() {
        SecurityContextHolder.clearContext();
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    @Test
    void registerWithReadySnapshotBindsBaselineOnEmptyVolume() {
        insertSync(SNAPSHOT, "ready");
        var row = workspaces.register(PROJECT, NODE, OWNER, "Orders", "orders", true, SNAPSHOT);
        assertEquals(SNAPSHOT, row.snapshotId());
        assertEquals(COMMIT, row.commitSha());
        assertEquals(REMOTE, row.repositoryId());
        assertEquals(1L, row.bindingGeneration());
    }

    @Test
    void registerWithSnapshotRequiresManagedWorkspaceAndReadySync() {
        assertEquals(ErrorCode.INVALID_REQUEST_PARAMETER, assertThrows(BusinessException.class,
                () -> workspaces.register(PROJECT, NODE, OWNER, "Orders", "orders", false, SNAPSHOT)).getErrorCode());
        assertEquals(ErrorCode.SOURCE_SYNC_NOT_READY, assertThrows(BusinessException.class,
                () -> workspaces.register(PROJECT, NODE, OWNER, "Orders", "dev", true, SNAPSHOT)).getErrorCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM workspaces", Integer.class));
    }

    @Test
    void retargetRequiresCleanCurrentGenerationTreeWhenWorkspaceHasRun() {
        insertSync(SNAPSHOT, "ready");
        insertSync(SNAPSHOT_B, "ready");
        var row = workspaces.register(PROJECT, NODE, OWNER, "Orders", "orders", true, SNAPSHOT);
        login(2);
        workspaces.observe(NODE, row.id(), 1, "running");
        var missing = assertThrows(BusinessException.class,
                () -> tx.execute(s -> workspaces.retarget(PROJECT, row.id(), UUID.randomUUID(), 1, SNAPSHOT_B)));
        assertEquals(ErrorCode.WORKSPACE_BASELINE_BLOCKED, missing.getErrorCode());
        assertEquals("git_status_required", ((Map<?, ?>) missing.getData()).get("reason"));

        workspaces.reportWorkingTree(NODE, row.id(), 1, COMMIT, false, 2, List.of("orders.txt"));
        var dirty = assertThrows(BusinessException.class,
                () -> tx.execute(s -> workspaces.retarget(PROJECT, row.id(), UUID.randomUUID(), 1, SNAPSHOT_B)));
        assertEquals("working_tree_dirty", ((Map<?, ?>) dirty.getData()).get("reason"));

        workspaces.reportWorkingTree(NODE, row.id(), 1, COMMIT, true, 0, List.of());
        var mismatch = assertThrows(BusinessException.class,
                () -> tx.execute(s -> workspaces.retarget(PROJECT, row.id(), UUID.randomUUID(), 2, SNAPSHOT_B)));
        assertEquals("generation_mismatch", ((Map<?, ?>) mismatch.getData()).get("reason"));

        UUID request = UUID.randomUUID();
        var updated = tx.execute(s -> workspaces.retarget(PROJECT, row.id(), request, 1, SNAPSHOT_B));
        assertEquals(SNAPSHOT_B, updated.snapshotId());
        assertEquals(2L, updated.generation());
        assertEquals("c".repeat(40), updated.commitSha());
        var replay = tx.execute(s -> workspaces.retarget(PROJECT, row.id(), request, 1, SNAPSHOT_B));
        assertEquals(updated.id(), replay.id());
        assertEquals(2L, replay.generation());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM workspace_baseline_requests", Integer.class));

        workspaces.reportWorkingTree(NODE, row.id(), 2, "c".repeat(40), true, 0, List.of());
        UUID later = UUID.randomUUID();
        var second = tx.execute(s -> workspaces.retarget(PROJECT, row.id(), later, 2, SNAPSHOT));
        assertEquals(SNAPSHOT, second.snapshotId());
        assertEquals(3L, second.generation());
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> tx.execute(s -> workspaces.retarget(PROJECT, row.id(), request, 1, SNAPSHOT_B))).getErrorCode());
    }

    @Test
    void revokedBindingDoesNotCreateWorkspace() {
        jdbc.update("UPDATE project_repository_bindings SET active=NULL WHERE remote_id=?", REMOTE);
        insertSync(SNAPSHOT, "ready");
        var error = assertThrows(BusinessException.class,
                () -> workspaces.register(PROJECT, NODE, OWNER, "Orders", "revoked", true, SNAPSHOT));
        assertEquals(ErrorCode.SOURCE_BINDING_INACTIVE, error.getErrorCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM workspaces", Integer.class));
    }

    @Test
    void otherDeveloperCannotRetargetSomeoneElsesWorkspace() {
        insertSync(SNAPSHOT, "ready");
        insertSync(SNAPSHOT_B, "ready");
        var row = workspaces.register(PROJECT, NODE, OWNER, "Orders", "orders", true, SNAPSHOT);
        login(4);
        assertEquals(ErrorCode.FORBIDDEN, assertThrows(BusinessException.class,
                () -> workspaces.retarget(PROJECT, row.id(), UUID.randomUUID(), 1, SNAPSHOT_B)).getErrorCode());
    }

    @Test
    void projectOwnerCanRetargetEmptyWorkspaceWithoutWorkingTree() {
        insertSync(SNAPSHOT_B, "ready");
        var row = workspaces.register(PROJECT, NODE, OWNER, "Orders", "empty", true, null);
        login(3);
        var updated = tx.execute(s -> workspaces.retarget(PROJECT, row.id(), UUID.randomUUID(), 1, SNAPSHOT_B));
        assertEquals(SNAPSHOT_B, updated.snapshotId());
        assertEquals(2L, updated.generation());
        assertEquals("c".repeat(40), updated.commitSha());
    }

    private void insertSnapshot(String id, String commit) {
        jdbc.update("""
                INSERT INTO source_snapshots
                  (snapshot_id, project_id, remote_id, ref, commit_sha, tree_sha, binding_generation, policy_version, resolved_at, created_by)
                VALUES (?,?,88,'refs/heads/main',?,?,1,1,CURRENT_TIMESTAMP(6),5)
                """, id, PROJECT, commit, TREE);
    }

    private void insertSync(String snapshotId, String status) {
        String commit = jdbc.queryForObject("SELECT commit_sha FROM source_snapshots WHERE snapshot_id=?",
                String.class, snapshotId);
        jdbc.update("""
                INSERT INTO source_syncs
                  (sync_id, project_id, repository_id, snapshot_id, server_id, created_by, binding_generation,
                   commit_sha, tree_sha, status, deadline, created_at, updated_at)
                VALUES (?,?,88,?,?,5,1,?,?,?,'2099-01-01 00:00:00',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), PROJECT, snapshotId, NODE, commit, TREE, status);
    }

    private void login(long id) {
        String role = id == 1 ? "admin" : "user";
        var principal = new AuthenticatedUser(id, "user-" + id, role, "approved", null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }
}
