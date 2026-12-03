package cloide.server.module.acceptance;

import cloide.server.security.AuthenticatedUser;
import java.util.List;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * A5 两项目夹具：项目 A(50) 与 B(51)，A 的 viewer/developer/owner、平台管理员、B 的开发者与未审核用户；
 * 一条从合并运行到测试/生产发布的完整证据链。只用 H2，不访问网络。
 */
final class AcceptanceFixture {
    static final long A = 50L, B = 51L, NODE_A = 13L, NODE_B = 14L, PROD_NODE = 15L, REMOTE = 88L, PULL = 9L;
    static final long ADMIN = 1L, DEVELOPER = 2L, VIEWER = 3L, B_USER = 4L, OWNER = 6L, PENDING = 7L;
    static final String MERGE_SHA = "a".repeat(40);
    static final String TREE = "b".repeat(40);
    static final String SNAPSHOT = "11111111-1111-1111-1111-111111111111";

    final JdbcDataSource db = new JdbcDataSource();
    final JdbcTemplate jdbc;
    final String taskId = UUID.randomUUID().toString();
    final String jobId = UUID.randomUUID().toString();
    final String mergeRunId = UUID.randomUUID().toString();
    String artifactId;
    String testReleaseId;
    String prodReleaseId;

    AcceptanceFixture() {
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                CREATE TABLE users(id BIGINT PRIMARY KEY, role VARCHAR(20), review_status VARCHAR(20));
                CREATE TABLE servers(id BIGINT PRIMARY KEY, deleted INT);
                """);
        new ResourceDatabasePopulator(
                script("V38__project_members_environments_and_nodes.sql"),
                script("V39__create_project_runs.sql"),
                script("V41__browser_workspaces.sql"),
                script("V42__project_artifacts_and_releases.sql"),
                script("V43__project_coding_tasks.sql"),
                script("V44__project_github_repositories.sql"),
                script("V46__workspace_runtime.sql"),
                script("V50__artifact_build_origin.sql"),
                script("V51__repository_source_identity.sql"),
                script("V52__project_runs_sweep_index.sql"),
                script("V53__source_syncs.sql"),
                script("V54__snapshot_baselines.sql"),
                script("V55__coding_snapshot_baselines.sql"),
                script("V56__workspace_snapshot_baselines.sql"),
                script("V58__merge_build_runs.sql"),
                script("V59__repository_entry_origin.sql"),
                script("V60__project_acceptance_records.sql")).execute(db);
        jdbc.update("""
                INSERT INTO users VALUES (1,'admin','approved'),(2,'user','approved'),(3,'user','approved'),
                  (4,'user','approved'),(6,'user','approved'),(7,'user','pending')
                """);
        jdbc.update("INSERT INTO servers VALUES (13,0),(14,0),(15,0)");
        jdbc.update("INSERT INTO projects(id,name) VALUES (50,'orders'),(51,'orders-b')");
        jdbc.update("""
                INSERT INTO project_members VALUES (50,2,'developer'),(50,3,'viewer'),(50,6,'owner'),
                  (51,4,'developer'),(50,7,'developer')
                """);
        jdbc.update("INSERT INTO project_nodes VALUES (13,50,'test'),(14,51,'test'),(15,50,'prod')");
    }

    void shutdown() {
        SecurityContextHolder.clearContext();
        jdbc.execute("SHUTDOWN");
    }

    /** 模板新建入口、已批准的编码任务、合并后成功作业、对应制品与测试/生产健康发布。 */
    void completeChain(String entryMode) {
        jdbc.update("""
                INSERT INTO project_github_repositories
                  (project_id, remote_id, owner_name, repo_name, default_branch, installation_id, linked_by)
                VALUES (50,88,'acme','orders','main',17,1)
                """);
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id, remote_id, owner_name, repo_name, default_branch, installation_id, generation, active,
                   linked_by, entry_mode, template_full_name, creation_request_id)
                VALUES (50,88,'acme','orders','main',17,1,1,1,?,?,?)
                """, entryMode, "template".equals(entryMode) ? "acme/order-template" : null,
                "template".equals(entryMode) ? UUID.randomUUID().toString() : null);
        jdbc.update("""
                INSERT INTO project_coding_tasks
                  (task_id, project_id, server_id, created_by, request_id, repository, base_sha, prompt, permission_mode,
                   plan_only, status)
                VALUES (?,50,13,2,?,'orders',?,'订单增加取消功能','guarded',FALSE,'completed')
                """, taskId, UUID.randomUUID().toString(), "c".repeat(40));
        jdbc.update("""
                INSERT INTO project_coding_decisions (task_id, approval_id, actor_id, allowed, decided_at)
                VALUES (?,?,6,TRUE,TIMESTAMP '2026-12-01 09:00:00')
                """, taskId, UUID.randomUUID().toString());
        jdbc.update("""
                INSERT INTO project_github_pulls
                  (project_id,remote_id,task_id,pr_number,head_sha,base_sha,pr_state,remote_updated,requested_by)
                VALUES (50,88,?,9,?,?,'merged','2026-12-01T09:30:00Z',2)
                """, taskId, "d".repeat(40), "c".repeat(40));
        insertRun("succeeded", 0);
        jdbc.update("""
                INSERT INTO project_merge_runs
                  (id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,target_ref,
                   server_id,service,executor_id,status,delivery_id,job_id,snapshot_id,created_at,updated_at)
                VALUES (?,50,88,1,9,?,1,1,'refs/heads/main',13,'orders',2,'succeeded',?,?,?,
                  CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, mergeRunId, MERGE_SHA, UUID.randomUUID().toString(), jobId, SNAPSHOT);
        artifactId = insertArtifact(MERGE_SHA);
        testReleaseId = insertRelease("test", NODE_A, 1, "healthy");
        prodReleaseId = insertRelease("prod", PROD_NODE, 1, "healthy");
    }

    void insertRun(String status, Integer exitCode) {
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id,project_id,server_id,created_by,repository,commit_sha,snapshot_id,status,exit_code,output,
                   request_id,created_at)
                VALUES (?,50,13,2,'orders',?,?,?,?,'report',?,CURRENT_TIMESTAMP(6))
                """, jobId, MERGE_SHA, SNAPSHOT, status, exitCode, UUID.randomUUID().toString());
    }

    String insertArtifact(String commit) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_artifacts
                  (id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at,source_node_id)
                VALUES (?,50,?,'orders',?,'static-tar',?,4,2,CURRENT_TIMESTAMP(6),13)
                """, id, jobId, commit, "e".repeat(64));
        return id;
    }

    String insertRelease(String environment, long serverId, long generation, String status) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                MERGE INTO release_targets (project_id,environment,service,generation) KEY (project_id,environment,service)
                VALUES (50,?,'orders',?)
                """, environment, generation);
        jdbc.update("""
                INSERT INTO project_releases
                  (id,request_id,project_id,environment,service,server_id,generation,action,artifact_id,status,
                   evidence,requested_by,created_at)
                VALUES (?,?,50,?,'orders',?,?,'deploy',?,?,'signed',1,CURRENT_TIMESTAMP(6))
                """, id, UUID.randomUUID().toString(), environment, serverId, generation, artifactId, status);
        return id;
    }

    int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    static void login(long id) {
        String role = id == ADMIN ? "admin" : "user";
        String review = id == PENDING ? "pending" : "approved";
        var principal = new AuthenticatedUser(id, "user-" + id, role, review, null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }

    private static ClassPathResource script(String name) {
        return new ClassPathResource("db/migration/" + name);
    }
}
