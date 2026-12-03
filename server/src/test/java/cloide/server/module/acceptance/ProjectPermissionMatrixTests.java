package cloide.server.module.acceptance;

import static cloide.server.module.acceptance.AcceptanceFixture.A;
import static cloide.server.module.acceptance.AcceptanceFixture.ADMIN;
import static cloide.server.module.acceptance.AcceptanceFixture.B_USER;
import static cloide.server.module.acceptance.AcceptanceFixture.DEVELOPER;
import static cloide.server.module.acceptance.AcceptanceFixture.MERGE_SHA;
import static cloide.server.module.acceptance.AcceptanceFixture.NODE_A;
import static cloide.server.module.acceptance.AcceptanceFixture.OWNER;
import static cloide.server.module.acceptance.AcceptanceFixture.PENDING;
import static cloide.server.module.acceptance.AcceptanceFixture.PROD_NODE;
import static cloide.server.module.acceptance.AcceptanceFixture.REMOTE;
import static cloide.server.module.acceptance.AcceptanceFixture.VIEWER;
import static cloide.server.module.acceptance.AcceptanceFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import cloide.server.common.BusinessException;
import cloide.server.module.coding.CodingService;
import cloide.server.module.job.ProjectRunService;
import cloide.server.module.job.RunRequest;
import cloide.server.module.job.ProjectRunTestSupport;
import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.release.ArtifactFiles;
import cloide.server.module.release.ArtifactService;
import cloide.server.module.release.ReleaseProvenanceService;
import cloide.server.module.release.ReleaseService;
import cloide.server.module.repository.GitHubApp;
import cloide.server.module.repository.MergeBuildService;
import cloide.server.module.repository.RepositoryService;
import cloide.server.module.repository.SourceBaselineService;
import cloide.server.module.repository.SourceSyncStore;
import cloide.server.module.workspace.service.WorkspaceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A5-01 两项目权限矩阵：用真实 ProjectAccess 与各模块服务，按角色核对 A 项目资源的实际业务码，
 * 并在每轮被拒操作后核对写入类表行数不变。B 项目用户与不存在的项目得到相同结果，不泄露 A 的存在。
 */
class ProjectPermissionMatrixTests {
    private static final String KEY = "01234567890123456789012345678901";
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
    @TempDir Path storage;
    private AcceptanceFixture fx;
    private ProjectRunService runs;
    private ArtifactService artifacts;
    private ReleaseService releases;
    private ReleaseProvenanceService provenance;
    private WorkspaceService workspaces;
    private CodingService coding;
    private RepositoryService repositories;
    private AcceptanceService acceptance;
    private String workspaceId;
    private String recordId;

    private enum Outcome { OK, FORBIDDEN, NOT_FOUND }

    @BeforeEach
    void open() {
        fx = new AcceptanceFixture();
        fx.completeChain("template");
        var access = new ProjectAccess(fx.jdbc);
        var baselines = new SourceBaselineService(fx.jdbc, access, new SourceSyncStore(fx.jdbc));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(fx.db));
        runs = ProjectRunTestSupport.service(fx.jdbc, access, baselines, clock);
        artifacts = new ArtifactService(fx.jdbc, access, runs, new ArtifactFiles(storage.toString(), 100), clock);
        releases = new ReleaseService(fx.jdbc, access, artifacts, clock);
        var factory = new DefaultListableBeanFactory();
        factory.registerSingleton("mergeBuildService", new MergeBuildService(fx.jdbc, access,
                mock(RepositoryService.class), factory.getBeanProvider(ProjectRunService.class), clock));
        provenance = new ReleaseProvenanceService(fx.jdbc, access, factory.getBeanProvider(MergeBuildService.class));
        workspaces = new WorkspaceService(fx.jdbc, access, clock, "ide.example.test",
                "https://console.example.test", KEY, false, baselines);
        coding = new CodingService(fx.jdbc, access, new ObjectMapper(), clock, baselines, null);
        repositories = new RepositoryService(fx.jdbc, access, mock(GitHubApp.class), null, null, new ObjectMapper(), tx);
        acceptance = new AcceptanceService(fx.jdbc, access, new ObjectMapper(), clock);
        login(ADMIN);
        workspaceId = workspaces.register(A, NODE_A, DEVELOPER, "dev-ide", "dev-ide", false, null).id();
        login(DEVELOPER);
        recordId = acceptance.create(A, new AcceptanceController.Create(UUID.randomUUID(),
                UUID.fromString(fx.mergeRunId), "订单取消", null, null, null, null, null, null, null, null)).id();
    }

    @AfterEach
    void close() {
        fx.shutdown();
    }

    /** 只读资源：A 的任何成员都可读，平台管理员可读；B 用户 404；未审核用户 403。 */
    @Test
    void readMatrixLetsMembersReadAndHidesProjectFromOthers() {
        Map<String, Call> reads = new LinkedHashMap<>();
        reads.put("job.read", p -> runs.read(p, fx.jobId));
        reads.put("job.logs", p -> runs.logs(p, fx.jobId, 0));
        reads.put("artifact.list", p -> artifacts.list(p));
        reads.put("release.list", p -> releases.list(p, "prod"));
        reads.put("release.provenance", p -> provenance.read(p, fx.prodReleaseId));
        reads.put("pull.list", p -> repositories.pulls(p, REMOTE));
        reads.put("coding.events", p -> coding.events(p, UUID.fromString(fx.taskId), 0));
        reads.put("acceptance.list", p -> acceptance.list(p));
        reads.put("acceptance.read", p -> acceptance.read(p, recordId));
        for (var entry : reads.entrySet()) {
            for (long actor : List.of(VIEWER, DEVELOPER, OWNER, ADMIN)) {
                expect(entry.getKey(), actor, Outcome.OK, A, entry.getValue());
            }
            expect(entry.getKey(), B_USER, Outcome.NOT_FOUND, A, entry.getValue());
            // 对 B 用户而言，A 与不存在的项目不可区分。
            expect(entry.getKey(), B_USER, Outcome.NOT_FOUND, 999L, entry.getValue());
            expect(entry.getKey(), PENDING, Outcome.FORBIDDEN, A, entry.getValue());
        }
        login(VIEWER);
        assertEquals("订单取消", acceptance.read(A, recordId).requirementTitle());
    }

    /** IDE 入场票据只发给工作区所有者本人；同项目其他角色与 B 用户都得到 404。 */
    @Test
    void ideTicketIsOnlyIssuedToTheWorkspaceOwner() {
        Call ticket = p -> workspaces.issue(p, workspaceId);
        expect("ide.ticket", DEVELOPER, Outcome.OK, A, ticket);
        for (long actor : List.of(VIEWER, OWNER, ADMIN, B_USER)) {
            expect("ide.ticket", actor, Outcome.NOT_FOUND, A, ticket);
        }
        expect("ide.ticket", PENDING, Outcome.FORBIDDEN, A, ticket);
    }

    /** 写操作：被拒时不产生任何行。普通开发者和项目负责人不能提升生产；只有平台管理员通过授权检查。 */
    @Test
    void writeMatrixDeniesWithoutSideEffects() {
        var before = counts();
        Call prodDeploy = p -> releases.deploy(p, "prod", new ReleaseService.Deploy(UUID.randomUUID(),
                UUID.fromString(fx.artifactId), PROD_NODE, "orders"));
        Call testDeploy = p -> releases.deploy(p, "test", new ReleaseService.Deploy(UUID.randomUUID(),
                UUID.fromString(fx.artifactId), NODE_A, "orders"));
        Call run = p -> runs.create(p, currentUser(), new RunRequest(NODE_A, "orders", MERGE_SHA,
                UUID.randomUUID(), null));
        Call record = p -> acceptance.create(p, new AcceptanceController.Create(UUID.randomUUID(),
                UUID.fromString(fx.mergeRunId), "越权登记", null, null, null, null, null, null, null, null));
        Call signOff = p -> acceptance.signOff(p, recordId, new AcceptanceController.SignOff("accepted", null));

        for (long actor : List.of(VIEWER, DEVELOPER, OWNER)) {
            expect("release.prod", actor, Outcome.FORBIDDEN, A, prodDeploy);
        }
        expect("release.prod", B_USER, Outcome.NOT_FOUND, A, prodDeploy);
        expect("release.prod", PENDING, Outcome.FORBIDDEN, A, prodDeploy);
        for (long actor : List.of(VIEWER, DEVELOPER)) {
            expect("release.test", actor, Outcome.FORBIDDEN, A, testDeploy);
        }
        expect("release.test", B_USER, Outcome.NOT_FOUND, A, testDeploy);
        expect("job.create", VIEWER, Outcome.FORBIDDEN, A, run);
        expect("job.create", B_USER, Outcome.FORBIDDEN, A, run);
        expect("job.create", PENDING, Outcome.FORBIDDEN, A, run);
        expect("acceptance.create", VIEWER, Outcome.FORBIDDEN, A, record);
        expect("acceptance.create", B_USER, Outcome.NOT_FOUND, A, record);
        expect("acceptance.create", PENDING, Outcome.FORBIDDEN, A, record);
        for (long actor : List.of(VIEWER, DEVELOPER)) {
            expect("acceptance.signOff", actor, Outcome.FORBIDDEN, A, signOff);
        }
        expect("acceptance.signOff", B_USER, Outcome.NOT_FOUND, A, signOff);
        expect("acceptance.signOff", PENDING, Outcome.FORBIDDEN, A, signOff);
        assertEquals(before, counts());
        login(DEVELOPER);
        assertEquals("open", acceptance.read(A, recordId).status());

        // 平台管理员可把已在测试环境健康、且有节点来源的同一制品提升到生产：只多出这一条发布请求。
        login(ADMIN);
        var promoted = (ReleaseService.Release) prodDeploy.call(A);
        assertEquals("queued", promoted.status());
        assertEquals(before.get("project_releases") + 1, fx.count("project_releases"));
    }

    private Map<String, Integer> counts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String table : List.of("project_releases", "project_runs", "project_acceptance_records", "workspaces")) {
            counts.put(table, fx.count(table));
        }
        return counts;
    }

    private static long currentUser() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return ((cloide.server.security.AuthenticatedUser) auth.getPrincipal()).id();
    }

    private static void expect(String operation, long actor, Outcome expected, long project, Call call) {
        login(actor);
        Outcome actual;
        try {
            call.call(project);
            actual = Outcome.OK;
        } catch (BusinessException e) {
            actual = switch (e.getErrorCode()) {
                case FORBIDDEN -> Outcome.FORBIDDEN;
                case RESOURCE_NOT_FOUND -> Outcome.NOT_FOUND;
                default -> throw new AssertionError(operation + " by user " + actor + " failed with " + e.getErrorCode(), e);
            };
        }
        assertEquals(expected, actual, operation + " by user " + actor + " on project " + project);
    }

    @FunctionalInterface
    private interface Call {
        Object call(long project);
    }
}
