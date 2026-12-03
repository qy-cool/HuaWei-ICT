package cloide.server.module.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

@ActiveProfiles("test")
@SpringBootTest(properties = "cloide.ai.enabled=false")
@ContextConfiguration(initializers = ModelGatewayMySqlValidationIT.TargetDatabaseGuard.class)
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_VALIDATION_TESTS", matches = "true")
class ModelGatewayMySqlValidationIT {
    private static final long PROJECT = 910000061L;
    private static final String LEASE = "61616161-6161-6161-6161-616161616161";
    private static final String TASK = "62626262-6262-6262-6262-626262626262";
    private static final String CALL = "63636363-6363-6363-6363-636363636363";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM project_model_calls WHERE project_id=?", PROJECT);
        jdbcTemplate.update("DELETE FROM project_model_leases WHERE project_id=?", PROJECT);
        jdbcTemplate.update("DELETE FROM project_model_gateways WHERE project_id=?", PROJECT);
    }

    @Test
    void v61ShouldCreateTablesAndUniqueKeys() {
        Integer migration = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history WHERE version='61' AND success=1
                """, Integer.class);
        Integer tables = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name IN
                  ('project_model_gateways','project_model_leases','project_model_calls')
                """, Integer.class);
        assertEquals(1, migration);
        assertEquals(3, tables);
        insertGateway("req-1");
        assertThrows(DuplicateKeyException.class, () -> insertGateway("req-2"));
        insertLease("hash-a");
        assertThrows(DuplicateKeyException.class, () -> insertLease("hash-b"));
        Integer tokenUnique = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='project_model_leases'
                  AND index_name='uk_project_model_leases_token'
                """, Integer.class);
        assertEquals(1, tokenUnique);
    }

    @Test
    void usageRollupAndLeaseStatusesUseMysqlTypes() {
        insertGateway("req-1");
        insertLease("a".repeat(64));
        jdbcTemplate.update("""
                INSERT INTO project_model_calls(call_id,lease_id,project_id,task_id,model,stream,input_tokens,output_tokens,status,started_at,finished_at)
                VALUES (?,?,?,?,'enterprise-a',0,11,5,'succeeded',NOW(),NOW())
                """, CALL, LEASE, PROJECT, TASK);
        jdbcTemplate.update("""
                UPDATE project_model_leases SET
                  status=CASE WHEN used_input_tokens+11>=max_input_tokens OR used_output_tokens+5>=max_output_tokens
                    OR used_rounds+1>=max_rounds THEN 'exhausted' ELSE status END,
                  used_input_tokens=used_input_tokens+11,used_output_tokens=used_output_tokens+5,
                  used_rounds=used_rounds+1
                WHERE lease_id=?
                """, LEASE);
        String status = jdbcTemplate.queryForObject(
                "SELECT status FROM project_model_leases WHERE lease_id=?", String.class, LEASE);
        Integer used = jdbcTemplate.queryForObject(
                "SELECT used_input_tokens FROM project_model_leases WHERE lease_id=?", Integer.class, LEASE);
        assertEquals("exhausted", status);
        assertEquals(11, used);
        assertTrue(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM project_model_calls WHERE call_id=?", Integer.class, CALL) == 1);
    }

    private void insertGateway(String requestId) {
        jdbcTemplate.update("""
                INSERT INTO project_model_gateways(project_id,version,request_id,updated_by,enabled,model,base_url,
                  api_key_ciphertext,allow_insecure_http,source_files_json,max_input_tokens,max_output_tokens,max_rounds,
                  request_timeout_seconds,lease_ttl_seconds)
                VALUES (?,?,?,?,1,'enterprise-a','http://127.0.0.1/v1','v1:dGVzdA==',1,'[\"src/A.java\"]',11,5,1,15,900)
                """, PROJECT, 1, java.util.UUID.nameUUIDFromBytes(requestId.getBytes()).toString(), 6L);
    }

    private void insertLease(String tokenHash) {
        jdbcTemplate.update("""
                INSERT INTO project_model_leases(lease_id,project_id,task_id,token_hash,status,model,source_files_json,
                  max_input_tokens,max_output_tokens,max_rounds,used_input_tokens,used_output_tokens,used_rounds,
                  expires_at,issued_at)
                VALUES (?,?,?,?,'active','enterprise-a','[\"src/A.java\"]',11,5,1,0,0,0,DATE_ADD(NOW(),INTERVAL 15 MINUTE),NOW())
                """, LEASE, PROJECT, TASK, tokenHash);
    }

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
            if (database == null || database.isBlank()
                    || "cloide".equalsIgnoreCase(database)
                    || !database.toLowerCase().contains("validation")) {
                throw new IllegalStateException("MySQL validation requires an isolated validation DB_NAME");
            }
        }
    }
}
