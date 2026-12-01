package cloide.server.module.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.NodeCapabilities;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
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

class MiddlewareRedisRabbitTests {
    private static final long PROJECT = 50L, NODE = 13L;
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private MiddlewareService middleware;
    private TransactionTemplate tx;
    private long redisId;
    private long cacheId;
    private long rabbitId;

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
                new ClassPathResource("db/migration/V48__node_job_capabilities.sql"),
                new ClassPathResource("db/migration/V54__middleware_operations.sql")).execute(db);
        jdbc.update("INSERT INTO users VALUES (1,'admin','approved'),(2,'user','approved')");
        jdbc.update("INSERT INTO servers VALUES (13,0)");
        jdbc.update("INSERT INTO projects(id,name) VALUES (50,'orders')");
        jdbc.update("INSERT INTO project_members VALUES (50,2,'developer')");
        jdbc.update("INSERT INTO project_nodes VALUES (13,50,'dev')");
        putCapabilities("middleware.ops.v1");
        var access = new ProjectAccess(jdbc);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        middleware = new MiddlewareService(new MiddlewareStore(jdbc, json), access,
                new NodeCapabilities(jdbc, json, access), json, clock, tx,
                new DefaultListableBeanFactory().getBeanProvider(MiddlewareChannel.class));
        var principal = new AuthenticatedUser(2L, "dev", "user", "approved", null, null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
        redisId = middleware.register(PROJECT, "orders-redis", NODE, "redis-persistent", "/srv/cloide/orders-redis", null).id();
        cacheId = middleware.register(PROJECT, "orders-cache", NODE, "redis-cache", "/srv/cloide/orders-cache", null).id();
        rabbitId = middleware.register(PROJECT, "orders-mq", NODE, "rabbitmq", "/srv/cloide/orders-mq", null).id();
    }

    @AfterEach
    void close() {
        SecurityContextHolder.clearContext();
        if (jdbc != null) {
            jdbc.execute("SHUTDOWN");
        }
    }

    @Test
    void redisPersistentRestoreRequiresKeyAndRemainingTtl() {
        var created = middleware.create(PROJECT, UUID.randomUUID(), redisId, "restore", "logical",
                "/mnt/backup/redis-1", "/srv/cloide/orders-redis-verify", null, null, null);
        ObjectNode missingTtl = json.createObjectNode();
        missingTtl.putArray("keys").add("order:117");
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded", missingTtl, "bad")))
                .getErrorCode());
        ObjectNode evidence = json.createObjectNode();
        evidence.putArray("keys").add("order:117");
        evidence.putObject("ttlSeconds").put("order:117", 580);
        tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded", evidence, "ok"));
        var done = middleware.read(PROJECT, created.operationId());
        assertEquals("restored_verified", done.outcome());
        assertEquals(580, done.evidence().path("ttlSeconds").path("order:117").asInt());
    }

    @Test
    void redisCacheRestoreRecordsEmptyCacheContract() {
        var created = middleware.create(PROJECT, UUID.randomUUID(), cacheId, "restore", "logical",
                "/mnt/backup/cache-1", "/srv/cloide/orders-cache-verify", null, null, null);
        ObjectNode evidence = json.createObjectNode().put("emptyCache", true).put("sourceOfTruth", "application");
        tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded", evidence, "ok"));
        assertEquals("restored_verified", middleware.read(PROJECT, created.operationId()).outcome());
    }

    @Test
    void rabbitRestoreSeparatesTopologyAndBusinessMessages() {
        var created = middleware.create(PROJECT, UUID.randomUUID(), rabbitId, "restore", "logical",
                "/mnt/backup/mq-1", "/srv/cloide/orders-mq-verify", null, null, null);
        ObjectNode topologyOnly = json.createObjectNode().put("topologyVerified", true);
        assertEquals(ErrorCode.RESOURCE_CONFLICT, assertThrows(BusinessException.class,
                () -> tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded", topologyOnly, "bad")))
                .getErrorCode());
        ObjectNode evidence = json.createObjectNode().put("topologyVerified", true);
        evidence.putArray("messageIds").add("order-117").add("order-118");
        tx.executeWithoutResult(s -> middleware.finish(NODE, created.operationId(), "succeeded", evidence, "ok"));
        var done = middleware.read(PROJECT, created.operationId());
        assertEquals("已恢复并核验", done.outcomeMessage());
        assertEquals(2, done.evidence().path("messageIds").size());
    }

    private void putCapabilities(String... actions) {
        var details = json.createObjectNode();
        details.put("os", "linux").put("arch", "amd64").put("cpus", 2);
        details.putArray("toolchains");
        details.putArray("repositories");
        var listed = details.putArray("actions");
        for (String action : actions) {
            listed.add(action);
        }
        jdbc.update("DELETE FROM node_job_capabilities WHERE server_id=?", NODE);
        jdbc.update("INSERT INTO node_job_capabilities(server_id,details_json) VALUES (?, ? FORMAT JSON)",
                NODE, details.toString());
    }
}
