package cloide.server.module.gateway;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.ai.provider.AiEgressPolicy;
import cloide.server.module.coding.CodingNodeController;
import cloide.server.module.coding.CodingService;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.security.AuthenticatedUser;
import cloide.server.security.CredentialCipher;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;

class ModelGatewayTests {
    private static final long PROJECT_A = 50;
    private static final long PROJECT_B = 51;
    private static final long OWNER = 6;
    private static final long DEV = 2;
    private static final long VIEWER = 3;
    private static final long NODE = 13;
    private final ObjectMapper json = new ObjectMapper();
    private final ProjectAccess access = mock(ProjectAccess.class);
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T14:00:00Z"));
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ModelGatewayService gateways;
    private ModelProxyService proxy;
    private CodingService coding;
    private HttpServer upstream;
    private String upstreamUrl;
    private final AtomicInteger calls = new AtomicInteger();
    private volatile boolean streamMode;

    @BeforeEach
    void open() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V43__project_coding_tasks.sql"),
                new ClassPathResource("db/migration/V55__coding_snapshot_baselines.sql"),
                new ClassPathResource("db/migration/V61__project_model_gateway.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        SecretKey key = new SecretKeySpec("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8), "AES");
        var cipher = new CredentialCipher(key);
        var egress = mock(AiEgressPolicy.class);
        when(egress.check(any())).thenReturn(new AiEgressPolicy.Verdict(true, null));
        gateways = new ModelGatewayService(jdbc, access, json, clock, cipher, egress, "");
        proxy = new ModelProxyService(gateways, access, json);
        coding = new CodingService(jdbc, access, json, clock,
                new SourceBaselineService(jdbc, access, new SourceSyncStore(jdbc)), provider(gateways));
        login(OWNER);
        when(access.canRun(DEV, PROJECT_A, NODE)).thenReturn(true);
        when(access.canRun(DEV, PROJECT_B, NODE)).thenReturn(true);
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", ex -> {
            calls.incrementAndGet();
            byte[] body = streamMode ? streamBody() : jsonBody();
            String type = streamMode ? "text/event-stream" : "application/json";
            ex.getResponseHeaders().add("Content-Type", type);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        upstream.start();
        upstreamUrl = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void close() {
        if (upstream != null) upstream.stop(0);
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    @Test
    void upsertIsIdempotentAndMasksTheKey() {
        var first = commit(() -> gateways.upsert(PROJECT_A, policy("req-1", null, "enterprise-a", List.of("src/A.java"))));
        assertEquals(1, first.version());
        assertEquals("****-key", first.apiKeyMasked());
        assertEquals("enterprise-a", first.model());
        var replay = commit(() -> gateways.upsert(PROJECT_A, policy("req-1", null, "enterprise-a", List.of("src/A.java"))));
        assertEquals(1, replay.version());
        var conflict = policy("req-1", null, "other-model", List.of("src/A.java"));
        assertCode(ErrorCode.MODEL_GATEWAY_CONFLICT, () -> commit(() -> gateways.upsert(PROJECT_A, conflict)));
        var next = commit(() -> gateways.upsert(PROJECT_A, policy("req-2", 1, "enterprise-a", List.of("src/A.java", "README.md"))));
        assertEquals(2, next.version());
        assertEquals(List.of("src/A.java", "README.md"), next.sourceFiles());
        login(VIEWER);
        assertEquals("enterprise-a", gateways.get(PROJECT_A).model());
        login(DEV);
        doThrow(new BusinessException(ErrorCode.FORBIDDEN)).when(access).requireOwner(PROJECT_A);
        assertCode(ErrorCode.FORBIDDEN, () -> commit(() -> gateways.upsert(PROJECT_A, policy("req-3", 2, "x", List.of("src/A.java")))));
    }

    @Test
    void twoProjectsKeepDifferentModelsAndAllowlists() {
        commit(() -> gateways.upsert(PROJECT_A, policy("a", null, "model-a", List.of("src/A.java"))));
        commit(() -> gateways.upsert(PROJECT_B, policy("b", null, "model-b", List.of("src/B.java"))));
        var taskA = startTask(PROJECT_A, "task-a");
        var taskB = startTask(PROJECT_B, "task-b");
        assertEquals("model-a", taskA.get("model"));
        assertEquals(List.of("src/A.java"), taskA.get("files"));
        assertEquals("model-b", taskB.get("model"));
        assertEquals(List.of("src/B.java"), taskB.get("files"));
        assertNotEquals(taskA.get("modelToken"), taskB.get("modelToken"));
        assertEquals("/api/model-gateway/v1", taskA.get("modelProxyUrl"));
    }

    @Test
    void cancelledOrExpiredLeasesAreRejectedAndUsageSurvivesDisconnect() throws Exception {
        commit(() -> gateways.upsert(PROJECT_A, policy("a", null, "enterprise-a", List.of("src/A.java"))));
        var started = startTask(PROJECT_A, "keep");
        String token = (String) started.get("modelToken");
        String taskId = (String) started.get("taskId");
        streamMode = false;
        assertEquals(200, complete(token, "enterprise-a", false).getStatus());
        login(VIEWER);
        var usage = gateways.usage(PROJECT_A, UUID.fromString(taskId));
        assertEquals(1, usage.calls().size());
        assertEquals("succeeded", usage.calls().get(0).status());
        assertEquals("active", usage.leaseStatus());
        assertEquals(11, usage.budget().usedInputTokens());
        assertEquals(5, usage.budget().usedOutputTokens());

        clock.plus(Duration.ofMinutes(20));
        commit(() -> { gateways.expireStale(); return null; });
        assertHttp(ErrorCode.MODEL_GATEWAY_TOKEN_INVALID, complete(token, "enterprise-a", false));
        // 断线后续看：过期后用量仍在。
        var after = gateways.usage(PROJECT_A, UUID.fromString(taskId));
        assertEquals(1, after.calls().size());
        assertEquals(11, after.budget().usedInputTokens());
    }

    @Test
    void cancelRevokesTheLease() {
        commit(() -> gateways.upsert(PROJECT_A, policy("a", null, "enterprise-a", List.of("src/A.java"))));
        var started = startTask(PROJECT_A, "cancel-me");
        String token = (String) started.get("modelToken");
        login(DEV);
        when(access.principal()).thenReturn(new AuthenticatedUser(DEV, "dev", "user", "approved", null, null));
        commit(() -> coding.cancel(PROJECT_A, UUID.fromString((String) started.get("taskId"))));
        assertHttp(ErrorCode.MODEL_GATEWAY_TOKEN_INVALID, complete(token, "enterprise-a", false));
    }

    @Test
    void rotationIssuesANewTokenAndKeepsAGraceWindow() {
        commit(() -> gateways.upsert(PROJECT_A, tightLease("a")));
        var started = startTask(PROJECT_A, "rotate");
        String first = (String) started.get("modelToken");
        clock.plus(Duration.ofSeconds(50));
        var continued = commit(() -> coding.poll(NODE, new CodingNodeController.Poll(
                UUID.fromString(jdbc.queryForObject("SELECT worker_id FROM project_coding_tasks WHERE task_id=?",
                        String.class, started.get("taskId"))), PROJECT_A, "orders",
                UUID.fromString((String) started.get("taskId")))));
        assertEquals("continue", continued.get("action"));
        String second = (String) continued.get("modelToken");
        assertNotNull(second);
        assertNotEquals(first, second);
        assertEquals(200, complete(first, "enterprise-a", false).getStatus());
        clock.plus(ModelGatewayService.ROTATION_GRACE.plusSeconds(1));
        commit(() -> { gateways.expireStale(); return null; });
        assertHttp(ErrorCode.MODEL_GATEWAY_TOKEN_INVALID, complete(first, "enterprise-a", false));
        assertEquals(200, complete(second, "enterprise-a", false).getStatus());
    }

    @Test
    void budgetExhaustionBlocksTheNextCallAndADifferentModelIsForbidden() throws Exception {
        var tight = new ModelGatewayController.Upsert(UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"),
                null, true, "enterprise-a", upstreamUrl, "secret-key", true, List.of("src/A.java"),
                11, 5, 1, 15, 900);
        commit(() -> gateways.upsert(PROJECT_A, tight));
        var started = startTask(PROJECT_A, "budget");
        String token = (String) started.get("modelToken");
        assertEquals(200, complete(token, "enterprise-a", false).getStatus());
        // 本轮 11+5，已达或超过 12/6，下一轮在出站前拒绝。
        int before = calls.get();
        assertHttp(ErrorCode.MODEL_GATEWAY_BUDGET_EXHAUSTED, complete(token, "enterprise-a", false));
        assertEquals(before, calls.get());

        var other = startTask(PROJECT_A, "model-guard");
        assertHttp(ErrorCode.MODEL_GATEWAY_MODEL_FORBIDDEN, complete((String) other.get("modelToken"), "other-model", false));
    }

    @Test
    void mockEndpointStreamsAndRecordsUsage() throws Exception {
        commit(() -> gateways.upsert(PROJECT_A, policy("a", null, "enterprise-a", List.of("src/A.java"))));
        var started = startTask(PROJECT_A, "stream");
        streamMode = true;
        var response = complete((String) started.get("modelToken"), "enterprise-a", true);
        assertEquals(200, response.getStatus());
        assertTrue(content(response).contains("hello"));
        var usage = gateways.usage(PROJECT_A, UUID.fromString((String) started.get("taskId")));
        assertEquals(1, usage.calls().size());
        assertTrue(usage.calls().get(0).stream());
        assertEquals(8, usage.budget().usedInputTokens());
        assertEquals(3, usage.budget().usedOutputTokens());
    }

    @Test
    void pollWithoutGatewayKeepsLegacyPayload() {
        login(DEV);
        when(access.principal()).thenReturn(new AuthenticatedUser(DEV, "dev", "user", "approved", null, null));
        insertTask(PROJECT_A, "legacy", "queued");
        var poll = commit(() -> coding.poll(NODE, new CodingNodeController.Poll(UUID.randomUUID(), PROJECT_A, "orders", null)));
        assertEquals("start", poll.get("action"));
        assertFalse(poll.containsKey("modelToken"));
        assertFalse(poll.containsKey("modelProxyUrl"));
    }

    private Map<String, Object> startTask(long project, String suffix) {
        login(DEV);
        when(access.principal()).thenReturn(new AuthenticatedUser(DEV, "dev", "user", "approved", null, null));
        String taskId = insertTask(project, suffix, "queued");
        return commit(() -> coding.poll(NODE, new CodingNodeController.Poll(UUID.randomUUID(), project, "orders", null)));
    }

    private String insertTask(long project, String suffix, String status) {
        String taskId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO project_coding_tasks(task_id,project_id,server_id,created_by,request_id,repository,base_sha,prompt,
                  permission_mode,plan_only,status)
                VALUES (?,?,?,?,?,?,?,'do work','build',0,?)
                """, taskId, project, NODE, DEV, UUID.randomUUID().toString(), "orders", "a".repeat(40), status);
        return taskId;
    }

    private ModelGatewayController.Upsert policy(String request, Integer version, String model, List<String> files) {
        return new ModelGatewayController.Upsert(uuid(request), version, true, model, upstreamUrl, "secret-key",
                true, files, 1000, 1000, 12, 15, 900);
    }

    private ModelGatewayController.Upsert tightLease(String request) {
        return new ModelGatewayController.Upsert(uuid(request), null, true, "enterprise-a", upstreamUrl, "secret-key",
                true, List.of("src/A.java"), 1000, 1000, 12, 15, 60);
    }

    private UUID uuid(String seed) {
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8));
    }

    private MockHttpServletResponse complete(String token, String model, boolean stream) {
        try {
            var req = new MockHttpServletRequest();
            req.setMethod("POST");
            req.addHeader("Authorization", "Bearer " + token);
            req.setContent(json.writeValueAsBytes(Map.of("model", model, "stream", stream, "messages", List.of())));
            var res = new MockHttpServletResponse();
            tx.executeWithoutResult(s -> {
                try {
                    proxy.complete(req, res);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            return res;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private byte[] jsonBody() {
        return """
                {"id":"c1","choices":[{"message":{"role":"assistant","content":"ok"}}],
                 "usage":{"prompt_tokens":11,"completion_tokens":5}}
                """.getBytes(StandardCharsets.UTF_8);
    }

    private byte[] streamBody() {
        return """
                data: {"choices":[{"delta":{"content":"hello"}}]}

                data: {"usage":{"prompt_tokens":8,"completion_tokens":3}}

                data: [DONE]

                """.getBytes(StandardCharsets.UTF_8);
    }

    private void login(long user) {
        String name = user == OWNER ? "owner" : user == DEV ? "dev" : "viewer";
        when(access.principal()).thenReturn(new AuthenticatedUser(user, name, user == OWNER ? "user" : "user", "approved", null, null));
        doNothing().when(access).requireRead(any(Long.class));
        doNothing().when(access).requireRun(any(Long.class), any(Long.class));
        if (user == OWNER) {
            doNothing().when(access).requireOwner(any(Long.class));
        }
    }

    private <T> T commit(Supplier<T> call) {
        return tx.execute(s -> call.get());
    }

    private static void assertCode(ErrorCode code, Runnable call) {
        var ex = assertThrows(BusinessException.class, call::run);
        assertEquals(code, ex.getErrorCode());
    }

    private static void assertHttp(ErrorCode code, MockHttpServletResponse res) {
        assertEquals(code.getHttpStatus().value(), res.getStatus());
        try {
            assertTrue(res.getContentAsString().contains(String.valueOf(code.getCode())));
        } catch (java.io.UnsupportedEncodingException ex) {
            throw new RuntimeException(ex);
        }
    }

    private static String content(MockHttpServletResponse res) {
        try { return res.getContentAsString(); } catch (java.io.UnsupportedEncodingException ex) { throw new RuntimeException(ex); }
    }

    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return value; }
            @Override public T getObject(Object... args) { return value; }
            @Override public T getIfAvailable() { return value; }
            @Override public T getIfUnique() { return value; }
        };
    }

    static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant now) { this.now = now; }
        void plus(Duration d) { now = now.plus(d); }
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
