package cloide.server.module.acceptance;

import static cloide.server.module.acceptance.AcceptanceFixture.A;
import static cloide.server.module.acceptance.AcceptanceFixture.ADMIN;
import static cloide.server.module.acceptance.AcceptanceFixture.B;
import static cloide.server.module.acceptance.AcceptanceFixture.DEVELOPER;
import static cloide.server.module.acceptance.AcceptanceFixture.MERGE_SHA;
import static cloide.server.module.acceptance.AcceptanceFixture.OWNER;
import static cloide.server.module.acceptance.AcceptanceFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** A5 企业签收账本：证据由库内事实汇总，申报值单列，签收时冻结且职责分离。 */
class AcceptanceServiceTests {
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
    private AcceptanceFixture fx;
    private AcceptanceService service;

    @BeforeEach
    void open() {
        fx = new AcceptanceFixture();
        service = new AcceptanceService(fx.jdbc, new ProjectAccess(fx.jdbc), new ObjectMapper(), clock);
    }

    @AfterEach
    void close() {
        fx.shutdown();
    }

    private AcceptanceController.Create request(UUID requestId, String mergeRunId, String title) {
        return new AcceptanceController.Create(requestId, UUID.fromString(mergeRunId), title, "已发货订单拒绝取消",
                "enterprise-model-1", 1200L, 800L, new BigDecimal("1.50"), "CNY", "企业计价单 2026-12",
                "审批 1 次，无手工改码");
    }

    @Test
    void developerRecordsAndAnotherOwnerSignsOffWithFrozenEvidence() {
        fx.completeChain("template");
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "订单取消"));
        assertEquals("open", created.status());
        assertFalse(created.evidenceFrozen());
        var evidence = created.evidence();
        assertEquals("template", evidence.entryMode());
        assertEquals("acme/order-template", evidence.repository().templateFullName());
        assertEquals(9L, evidence.pull().number());
        assertEquals(fx.taskId, evidence.codingTask().taskId());
        assertEquals(1, evidence.codingTask().approvals().size());
        assertEquals(OWNER, evidence.codingTask().approvals().getFirst().actorId());
        assertEquals(MERGE_SHA, evidence.mergeRun().mergeSha());
        assertEquals(0, evidence.job().exitCode());
        assertEquals(fx.artifactId, evidence.artifacts().getFirst().artifactId());
        assertEquals(java.util.Set.of("test", "prod"),
                evidence.releases().stream().map(r -> r.environment()).collect(java.util.stream.Collectors.toSet()));
        assertEquals(List.of(), evidence.gaps());
        assertEquals("enterprise-model-1", created.declared().model());
        assertEquals(0, new BigDecimal("1.5").compareTo(created.declared().cost()));

        login(OWNER);
        var signed = service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", "业务验收通过"));
        assertEquals("accepted", signed.status());
        assertTrue(signed.evidenceFrozen());
        assertEquals(OWNER, signed.signedBy());
        assertEquals("2026-12-01T10:00", signed.signedAt());
        String stored = fx.jdbc.queryForObject(
                "SELECT evidence_json FROM project_acceptance_records WHERE id=?", String.class, created.id());
        assertEquals(AcceptanceService.sha256(stored), signed.evidenceSha256());

        // 冻结后上游数据变化（例如生产被回滚、作业被改写）不影响已签收证据。
        fx.jdbc.update("UPDATE project_releases SET status='failed' WHERE id=?", fx.prodReleaseId);
        fx.jdbc.update("UPDATE project_runs SET status='failed', exit_code=1 WHERE job_id=?", fx.jobId);
        login(DEVELOPER);
        var reread = service.read(A, created.id());
        assertEquals(signed.evidenceSha256(), reread.evidenceSha256());
        assertEquals("succeeded", reread.evidence().job().status());
        assertEquals(List.of(), reread.evidence().gaps());
    }

    @Test
    void replayReturnsTheSameRecordAndChangedParametersConflict() {
        fx.completeChain("import");
        login(DEVELOPER);
        UUID key = UUID.randomUUID();
        var first = service.create(A, request(key, fx.mergeRunId, "订单取消"));
        var replay = service.create(A, new AcceptanceController.Create(key, UUID.fromString(fx.mergeRunId),
                " 订单取消 ", "已发货订单拒绝取消", "enterprise-model-1", 1200L, 800L, new BigDecimal("1.5000"),
                "CNY", "企业计价单 2026-12", "审批 1 次，无手工改码"));
        assertEquals(first.id(), replay.id());
        assertCode(ErrorCode.RESOURCE_CONFLICT, () -> service.create(A, request(key, fx.mergeRunId, "订单取消 v2")));
        login(OWNER);
        assertCode(ErrorCode.RESOURCE_CONFLICT,
                () -> service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "重复登记")));
        assertCode(ErrorCode.RESOURCE_NOT_FOUND,
                () -> service.create(A, request(UUID.randomUUID(), UUID.randomUUID().toString(), "不存在的合并运行")));
        assertEquals(1, fx.count("project_acceptance_records"));
        assertEquals("import", service.read(A, first.id()).evidence().entryMode());
    }

    @Test
    void mergeRunOfAnotherProjectIsNotFound() {
        fx.completeChain("template");
        fx.jdbc.update("INSERT INTO project_members VALUES (51,2,'developer')");
        login(DEVELOPER);
        assertCode(ErrorCode.RESOURCE_NOT_FOUND,
                () -> service.create(B, request(UUID.randomUUID(), fx.mergeRunId, "跨项目登记")));
        assertEquals(0, fx.count("project_acceptance_records"));
    }

    @Test
    void recorderCannotSignOwnRecordButAdminCan() {
        fx.completeChain("template");
        login(OWNER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "负责人自己登记"));
        assertCode(ErrorCode.ACCEPTANCE_SELF_SIGN_OFF,
                () -> service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null)));
        login(ADMIN);
        assertEquals("accepted",
                service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null)).status());
    }

    @Test
    void blockingGapsPreventAcceptanceButRejectionFreezesThem() {
        fx.completeChain("template");
        fx.jdbc.update("UPDATE project_runs SET status='failed', exit_code=1 WHERE job_id=?", fx.jobId);
        fx.jdbc.update("DELETE FROM project_releases");
        fx.jdbc.update("DELETE FROM project_artifacts");
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "失败测试"));
        assertEquals(List.of("job_not_succeeded", "artifact_missing", "test_release_missing", "prod_release_missing"),
                created.evidence().gaps());
        login(OWNER);
        assertCode(ErrorCode.ACCEPTANCE_EVIDENCE_INCOMPLETE,
                () -> service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null)));
        var rejected = service.signOff(A, created.id(), new AcceptanceController.SignOff("rejected", "测试未通过"));
        assertEquals("rejected", rejected.status());
        assertEquals(1, rejected.evidence().job().exitCode());
        assertTrue(rejected.evidence().gaps().contains("job_not_succeeded"));
    }

    @Test
    void signedRecordIsImmutableExceptForTheSameReplay() {
        fx.completeChain("template");
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "订单取消"));
        login(OWNER);
        var signed = service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", "通过"));
        var replay = service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", "再次提交"));
        assertEquals(signed.evidenceSha256(), replay.evidenceSha256());
        assertEquals("通过", replay.signComment());
        assertCode(ErrorCode.RESOURCE_CONFLICT,
                () -> service.signOff(A, created.id(), new AcceptanceController.SignOff("rejected", null)));
        login(ADMIN);
        assertCode(ErrorCode.RESOURCE_CONFLICT,
                () -> service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null)));
    }

    @Test
    void unconfirmedMergeMismatchedArtifactAndMissingTaskAreReported() {
        fx.completeChain(null);
        fx.jdbc.update("UPDATE project_merge_runs SET merge_sha=NULL, status='awaiting_confirmation' WHERE id=?",
                fx.mergeRunId);
        fx.jdbc.update("DELETE FROM project_github_pulls");
        login(DEVELOPER);
        var created = service.create(A, new AcceptanceController.Create(UUID.randomUUID(),
                UUID.fromString(fx.mergeRunId), "历史仓库", null, null, null, null, null, null, null, null));
        var evidence = created.evidence();
        assertEquals("unknown", evidence.entryMode());
        assertNull(evidence.pull());
        assertNull(evidence.codingTask());
        assertEquals(List.of("coding_task_missing", "merge_sha_unconfirmed", "declared_model_missing",
                "declared_cost_missing"), evidence.gaps());
        login(OWNER);
        assertCode(ErrorCode.ACCEPTANCE_EVIDENCE_INCOMPLETE,
                () -> service.signOff(A, created.id(), new AcceptanceController.SignOff("accepted", null)));

        fx.jdbc.update("UPDATE project_merge_runs SET merge_sha=?, status='succeeded' WHERE id=?",
                "f".repeat(40), fx.mergeRunId);
        assertTrue(service.read(A, created.id()).evidence().gaps().contains("artifact_commit_mismatch"));
    }

    @Test
    void deniedApprovalIsReportedAsMissingApproval() {
        fx.completeChain("template");
        fx.jdbc.update("UPDATE project_coding_decisions SET allowed=FALSE");
        login(DEVELOPER);
        var created = service.create(A, request(UUID.randomUUID(), fx.mergeRunId, "审批被拒"));
        assertEquals(List.of("approval_missing"), created.evidence().gaps());
    }

    @Test
    void costRequiresCurrency() {
        fx.completeChain("template");
        login(DEVELOPER);
        assertCode(ErrorCode.INVALID_REQUEST_PARAMETER, () -> service.create(A, new AcceptanceController.Create(
                UUID.randomUUID(), UUID.fromString(fx.mergeRunId), "缺币种", null, null, null, null,
                BigDecimal.ONE, null, null, null)));
    }

    private static void assertCode(ErrorCode code, Executable call) {
        assertEquals(code, assertThrows(BusinessException.class, call).getErrorCode());
    }
}
