package cloide.server.module.job;

import static org.junit.jupiter.api.Assertions.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.coding.CodingController;
import cloide.server.module.coding.CodingService;
import cloide.server.module.job.ProjectRunService;
import cloide.server.module.job.ProjectRunStore;
import cloide.server.module.job.RunRequest;
import cloide.server.module.job.RunWakeupEvents;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.module.workspace.service.WorkspaceService;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

class SourceBaselineGateTests {
    private static final long PROJECT = 50L, OTHER = 51L, OWNER = 2L, NODE = 13L, OTHER_NODE = 14L, REMOTE = 88L;
    private static final String COMMIT = "a".repeat(40);
    private static final String TREE = "b".repeat(40);
    private static final String SNAPSHOT = "11111111-1111-1111-1111-111111111111";
    private static final String KEY = "01234567890123456789012345678901";
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ProjectRunService runs;
    private CodingService coding;
    private WorkspaceService workspaces;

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
                new ClassPathResource("db/migration/V39__create_project_runs.sql"),
                new ClassPathResource("db/migration/V41__browser_workspaces.sql"),
                new ClassPathResource("db/migration/V43__project_coding_tasks.sql"),
                new ClassPathResource("db/migration/V44__project_github_repositories.sql"),
                new ClassPathResource("db/migration/V46__workspace_runtime.sql"),
                new ClassPathResource("db/migration/V51__repository_source_identity.sql"),
                new ClassPathResource("db/migration/V52__project_runs_sweep_index.sql"),
                new ClassPathResource("db/migration/V53__source_syncs.sql"),
                new ClassPathResource("db/migration/V54__snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V55__coding_snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V56__workspace_snapshot_baselines.sql")).execute(db);
        jdbc.update("INSERT INTO users VALUES (1,'admin','approved'),(2,'user','approved'),(4,'user','approved')");
        jdbc.update("INSERT INTO servers VALUES (13,0),(14,0)");
        jdbc.update("INSERT INTO projects(id,name) VALUES (50,'orders'),(51,'other')");
        jdbc.update("INSERT INTO project_members VALUES (50,2,'developer'),(51,4,'developer')");
        jdbc.update("INSERT INTO project_nodes VALUES (13,50,'dev'),(14,51,'dev')");
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id, remote_id, owner_name, repo_name, default_branch, installation_id, generation, active, linked_by)
                VALUES (50,88,'acme','orders','main',17,1,1,5)
                """);
        jdbc.update("""
                INSERT INTO source_snapshots
                  (snapshot_id, project_id, remote_id, ref, commit_sha, tree_sha, binding_generation, policy_version, resolved_at, created_by)
                VALUES (?,?,88,'refs/heads/main',?,?,1,1,CURRENT_TIMESTAMP(6),5)
                """, SNAPSHOT, PROJECT, COMMIT, TREE);
        var access = new ProjectAccess(jdbc);
        var baselines = new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc));
        runs = new ProjectRunService(new ProjectRunStore(jdbc), access, baselines, clock,
                new DefaultListableBeanFactory().getBeanProvider(RunWakeupEvents.class));
        coding = new CodingService(jdbc, access, new ObjectMapper(), clock, baselines, null);
        workspaces = new WorkspaceService(jdbc, access, clock, "ide.example.test",
                "https://console.example.test", KEY, false, baselines);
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
    void unsyncedSnapshotIsRejectedByRunsCodingAndWorkspaces() {
        assertGate(ErrorCode.SOURCE_SYNC_NOT_READY, "missing");
        assertNoRows();
    }

    @Test
    void revokedBindingIsRejectedByRunsCodingAndWorkspaces() {
        insertSync(NODE, "ready");
        jdbc.update("UPDATE project_repository_bindings SET active=NULL WHERE remote_id=?", REMOTE);
        assertGate(ErrorCode.SOURCE_BINDING_INACTIVE, null);
        assertNoRows();
    }

    @Test
    void inconsistentCommitIsRejectedByRunsAndCoding() {
        insertSync(NODE, "ready");
        var badRun = new RunRequest(NODE, "orders", "c".repeat(40), UUID.randomUUID(), SNAPSHOT);
        var badTask = new CodingController.Create(UUID.randomUUID(), NODE, "orders", "c".repeat(40),
                "edit", null, false, SNAPSHOT);
        assertEquals(ErrorCode.SOURCE_BASELINE_CONFLICT, assertThrows(BusinessException.class,
                () -> tx.execute(s -> runs.create(PROJECT, OWNER, badRun))).getErrorCode());
        assertEquals(ErrorCode.SOURCE_BASELINE_CONFLICT, assertThrows(BusinessException.class,
                () -> tx.execute(s -> coding.create(PROJECT, badTask))).getErrorCode());
        assertNoRows();
    }

    @Test
    void otherProjectCannotUseThisSnapshot() {
        insertSync(NODE, "ready");
        login(4);
        var run = new RunRequest(OTHER_NODE, null, null, UUID.randomUUID(), SNAPSHOT);
        var task = new CodingController.Create(UUID.randomUUID(), OTHER_NODE, null, null, "edit", null, false, SNAPSHOT);
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> tx.execute(s -> runs.create(OTHER, 4L, run))).getErrorCode());
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> tx.execute(s -> coding.create(OTHER, task))).getErrorCode());
        login(1);
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class,
                () -> workspaces.register(OTHER, OTHER_NODE, 4L, "Other", "other", true, SNAPSHOT)).getErrorCode());
        assertNoRows();
    }

    private void assertGate(ErrorCode expected, String state) {
        var run = new RunRequest(NODE, null, null, UUID.randomUUID(), SNAPSHOT);
        var task = new CodingController.Create(UUID.randomUUID(), NODE, null, null, "edit", null, false, SNAPSHOT);
        var runError = assertThrows(BusinessException.class, () -> tx.execute(s -> runs.create(PROJECT, OWNER, run)));
        var taskError = assertThrows(BusinessException.class, () -> tx.execute(s -> coding.create(PROJECT, task)));
        var workspaceError = assertThrows(BusinessException.class,
                () -> workspaces.register(PROJECT, NODE, OWNER, "Orders", "gate", true, SNAPSHOT));
        assertEquals(expected, runError.getErrorCode());
        assertEquals(expected, taskError.getErrorCode());
        assertEquals(expected, workspaceError.getErrorCode());
        if (state != null) {
            assertEquals(state, ((Map<?, ?>) runError.getData()).get("state"));
            assertEquals(state, ((Map<?, ?>) taskError.getData()).get("state"));
            assertEquals(state, ((Map<?, ?>) workspaceError.getData()).get("state"));
        }
    }

    private void assertNoRows() {
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_runs", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM project_coding_tasks", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM workspaces", Integer.class));
    }

    private void insertSync(long serverId, String status) {
        jdbc.update("""
                INSERT INTO source_syncs
                  (sync_id, project_id, repository_id, snapshot_id, server_id, created_by, binding_generation,
                   commit_sha, tree_sha, status, deadline, created_at, updated_at)
                VALUES (?,?,88,?,?,5,1,?,?,?,'2099-01-01 00:00:00',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), PROJECT, SNAPSHOT, serverId, COMMIT, TREE, status);
    }

    private void login(long id) {
        String role = id == 1 ? "admin" : "user";
        var principal = new AuthenticatedUser(id, "user-" + id, role, "approved", null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }
}
