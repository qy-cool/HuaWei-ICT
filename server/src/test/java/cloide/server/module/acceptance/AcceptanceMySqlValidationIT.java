package cloide.server.module.acceptance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/**
 * 在显式隔离 MySQL 库中验证 V59 入口来源列、V60 签收账本的 DDL 与唯一键，
 * 以及证据汇总 SQL 在 MySQL 方言下的结果。
 */
@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = AcceptanceMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class AcceptanceMySqlValidationIT {
    private static final long PROJECT = 990050L;
    private static final long REMOTE = 990088L;
    private static final String MERGE_SHA = "a".repeat(40);
    private final String mergeRunId = UUID.randomUUID().toString();
    private final String jobId = UUID.randomUUID().toString();
    private final String taskId = UUID.randomUUID().toString();
    private final String artifactId = UUID.randomUUID().toString();

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private AcceptanceService acceptance;

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM project_acceptance_records WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_releases WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM release_targets WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_artifacts WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_merge_runs WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_runs WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_coding_decisions WHERE task_id = ?", taskId);
        jdbc.update("DELETE FROM project_coding_tasks WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_github_pulls WHERE project_id = ?", PROJECT);
        jdbc.update("DELETE FROM project_repository_bindings WHERE remote_id = ?", REMOTE);
    }

    @Test
    void v59AndV60ShouldCreateColumnsTableAndUniqueKeys() {
        Integer migrations = jdbc.queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history WHERE version IN ('59','60') AND success = 1
                """, Integer.class);
        assertEquals(2, migrations);
        List<String> columns = jdbc.queryForList("""
                SELECT COLUMN_NAME FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_repository_bindings'
                  AND COLUMN_NAME IN ('entry_mode','template_full_name','creation_request_id')
                """, String.class);
        assertEquals(3, columns.size());
        insertRecord(UUID.randomUUID().toString(), "11111111-1111-1111-1111-111111111111", 2L, mergeRunId);
        assertThrows(DuplicateKeyException.class, () -> insertRecord(UUID.randomUUID().toString(),
                "11111111-1111-1111-1111-111111111111", 2L, UUID.randomUUID().toString()));
        assertThrows(DuplicateKeyException.class, () -> insertRecord(UUID.randomUUID().toString(),
                "22222222-2222-2222-2222-222222222222", 3L, mergeRunId));
        String type = jdbc.queryForObject("""
                SELECT DATA_TYPE FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'project_acceptance_records' AND COLUMN_NAME = 'evidence_json'
                """, String.class);
        assertEquals("mediumtext", type);
    }

    @Test
    void evidenceQueriesResolveTheFullChainOnMySql() {
        jdbc.update("""
                INSERT INTO project_repository_bindings
                  (project_id, remote_id, owner_name, repo_name, default_branch, installation_id, generation, active,
                   linked_by, entry_mode, template_full_name, creation_request_id)
                VALUES (?,?,'acme','orders-validation','main',17,1,1,1,'template','acme/order-template',?)
                """, PROJECT, REMOTE, UUID.randomUUID().toString());
        jdbc.update("""
                INSERT INTO project_coding_tasks
                  (task_id, project_id, server_id, created_by, request_id, repository, base_sha, prompt, permission_mode,
                   plan_only, status)
                VALUES (?,?,13,2,?,'orders',?,'订单增加取消功能','guarded',FALSE,'completed')
                """, taskId, PROJECT, UUID.randomUUID().toString(), "c".repeat(40));
        jdbc.update("""
                INSERT INTO project_coding_decisions (task_id, approval_id, actor_id, allowed, decided_at)
                VALUES (?,?,6,TRUE,'2026-12-01 09:00:00')
                """, taskId, UUID.randomUUID().toString());
        jdbc.update("""
                INSERT INTO project_github_pulls
                  (project_id,remote_id,task_id,pr_number,head_sha,base_sha,pr_state,remote_updated,requested_by)
                VALUES (?,?,?,9,?,?,'merged','2026-12-01T09:30:00Z',2)
                """, PROJECT, REMOTE, taskId, "d".repeat(40), "c".repeat(40));
        jdbc.update("""
                INSERT INTO project_runs
                  (job_id,project_id,server_id,created_by,repository,commit_sha,status,exit_code,output,request_id,created_at)
                VALUES (?,?,13,2,'orders',?,'succeeded',0,'report',?,UTC_TIMESTAMP(6))
                """, jobId, PROJECT, MERGE_SHA, UUID.randomUUID().toString());
        jdbc.update("""
                INSERT INTO project_merge_runs
                  (id,project_id,remote_id,binding_generation,pull_number,merge_sha,policy_id,policy_version,target_ref,
                   server_id,service,executor_id,status,delivery_id,job_id,snapshot_id,created_at,updated_at)
                VALUES (?,?,?,1,9,?,1,1,'refs/heads/main',13,'orders',2,'succeeded',?,?,NULL,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, mergeRunId, PROJECT, REMOTE, MERGE_SHA, UUID.randomUUID().toString(), jobId);
        jdbc.update("""
                INSERT INTO project_artifacts
                  (id,project_id,run_id,repository,commit_sha,kind,sha256,byte_count,uploaded_by,created_at,source_node_id)
                VALUES (?,?,?,'orders',?,'static-tar',?,4,2,UTC_TIMESTAMP(6),13)
                """, artifactId, PROJECT, jobId, MERGE_SHA, "e".repeat(64));
        jdbc.update("INSERT INTO release_targets (project_id,environment,service,generation) VALUES (?,'test','orders',1)",
                PROJECT);
        jdbc.update("""
                INSERT INTO project_releases
                  (id,request_id,project_id,environment,service,server_id,generation,action,artifact_id,status,
                   evidence,requested_by,created_at)
                VALUES (?,?,?,'test','orders',13,1,'deploy',?,'healthy','signed',1,UTC_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString(), PROJECT, artifactId);

        var evidence = acceptance.collect(PROJECT, mergeRunId, new AcceptanceService.Declared("enterprise-model-1",
                1200L, 800L, new BigDecimal("1.5000"), "CNY", "企业计价单", null));
        assertEquals("template", evidence.entryMode());
        assertEquals("acme/order-template", evidence.repository().templateFullName());
        assertEquals(taskId, evidence.codingTask().taskId());
        assertEquals("2026-12-01T09:00", evidence.codingTask().approvals().getFirst().decidedAt());
        assertEquals(0, evidence.job().exitCode());
        assertEquals(artifactId, evidence.artifacts().getFirst().artifactId());
        assertEquals(List.of("prod_release_missing"), evidence.gaps());
        assertTrue(evidence.releases().stream().anyMatch(r -> "test".equals(r.environment())));
    }

    private void insertRecord(String id, String requestId, long createdBy, String runId) {
        jdbc.update("""
                INSERT INTO project_acceptance_records
                  (id, project_id, request_id, request_sha, created_by, merge_run_id, requirement_title, declared_cost,
                   declared_cost_currency, status, created_at)
                VALUES (?,?,?,?,?,?,'验收',1.5000,'CNY','open',UTC_TIMESTAMP(6))
                """, id, PROJECT, requestId, "f".repeat(64), createdBy, runId);
    }

    /** 与仓库模块的 MySQL IT 相同的防护：只允许本机、名称含 validation 的隔离库。 */
    static final class TargetDatabaseGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext applicationContext) {
            if (!"true".equalsIgnoreCase(System.getenv("RUN_MYSQL_VALIDATION_TESTS"))) {
                throw new IllegalStateException("MySQL validation requires RUN_MYSQL_VALIDATION_TESTS=true");
            }
            String host = System.getenv("DB_HOST");
            String database = System.getenv("DB_NAME");
            if (!("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))) {
                throw new IllegalStateException("MySQL validation requires a local DB_HOST");
            }
            if (database == null || database.isBlank() || "cloide".equalsIgnoreCase(database)
                    || !database.toLowerCase().contains("validation")) {
                throw new IllegalStateException("MySQL validation requires an isolated validation DB_NAME");
            }
        }
    }
}
