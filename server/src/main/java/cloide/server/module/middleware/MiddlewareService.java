package cloide.server.module.middleware;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.NodeCapabilities;
import cloide.server.module.project.service.ProjectAccess;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class MiddlewareService {
    static final String ACTION = "middleware.ops.v1";
    private static final Set<String> KINDS = Set.of("postgres", "redis-persistent", "redis-cache", "rabbitmq");
    private static final Duration DEADLINE = Duration.ofMinutes(60);
    private static final Duration GRACE = Duration.ofMinutes(5);
    private final MiddlewareStore store;
    private final ProjectAccess access;
    private final NodeCapabilities capabilities;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final ObjectProvider<MiddlewareChannel> channel;

    public MiddlewareService(MiddlewareStore store, ProjectAccess access, NodeCapabilities capabilities,
            ObjectMapper json, Clock clock, TransactionTemplate tx, ObjectProvider<MiddlewareChannel> channel) {
        this.store = store;
        this.access = access;
        this.capabilities = capabilities;
        this.json = json;
        this.clock = clock;
        this.tx = tx;
        this.channel = channel;
    }

    public MiddlewareInstance register(long projectId, String name, long serverId, String kind, String instancePath,
            String vaultPath) {
        access.requireDeveloper(projectId);
        access.requireRun(projectId, serverId);
        if (name == null || name.isBlank() || name.length() > 100 || !KINDS.contains(kind)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return store.insertInstance(projectId, serverId, name.strip(), kind, path(instancePath),
                vaultPath == null || vaultPath.isBlank() ? null : path(vaultPath),
                access.principal().id(), now());
    }

    public List<MiddlewareInstance> listInstances(long projectId) {
        access.requireRead(projectId);
        return store.listInstances(projectId);
    }

    @Transactional
    public MiddlewareOperation create(long projectId, UUID requestId, long instanceId, String action, String mode,
            String archivePath, String targetPath, String pointLabel, String baseId, String pointName) {
        access.requireDeveloper(projectId);
        if (requestId == null || (!"backup".equals(action) && !"restore".equals(action))) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String resolvedMode = mode == null || mode.isBlank() ? "logical" : mode;
        if (!"logical".equals(resolvedMode) && !"pitr".equals(resolvedMode)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        MiddlewareInstance instance = store.requireInstance(projectId, instanceId);
        access.requireRun(projectId, instance.serverId());
        if (!capabilities.supportsAction(projectId, instance.serverId(), ACTION)) {
            throw new BusinessException(ErrorCode.MIDDLEWARE_CAPABILITY_MISSING);
        }
        if ("pitr".equals(resolvedMode) && !"postgres".equals(instance.kind())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String archive = path(archivePath);
        String target = "restore".equals(action) ? path(targetPath) : null;
        if ("restore".equals(action) && (target == null || target.equals(instance.instancePath()))) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if ("backup".equals(action) && targetPath != null && !targetPath.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if ("pitr".equals(resolvedMode) && "restore".equals(action)
                && (blank(baseId) || blank(pointName) || baseId.length() > 64 || pointName.length() > 128)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if (pointLabel != null && (pointLabel.isBlank() || pointLabel.length() > 100)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String label = blank(pointLabel) ? null : pointLabel;
        String base = blank(baseId) ? null : baseId;
        String point = blank(pointName) ? null : pointName;
        long actor = access.principal().id();
        var existing = store.findByRequest(projectId, actor, requestId.toString());
        if (existing.isPresent()) {
            MiddlewareOperation row = existing.get();
            if (row.instanceId() != instanceId || !row.action().equals(action) || !row.mode().equals(resolvedMode)
                    || !row.archivePath().equals(archive) || !Objects.equals(row.targetPath(), target)
                    || !Objects.equals(row.pointLabel(), label) || !Objects.equals(row.baseId(), base)
                    || !Objects.equals(row.pointName(), point)) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return row;
        }
        LocalDateTime created = now();
        var row = new MiddlewareStore.MiddlewareOperationRow(UUID.randomUUID().toString(), requestId.toString(),
                projectId, instance.serverId(), instance.id(), actor, action, instance.kind(), resolvedMode,
                archive, target, label, base, point, "queued", created.plus(DEADLINE), created, created);
        try {
            store.insertOperation(row);
        } catch (DuplicateKeyException e) {
            var raced = store.findByRequest(projectId, actor, requestId.toString())
                    .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_CONFLICT));
            return raced;
        }
        MiddlewareOperation createdRow = store.read(projectId, row.operationId());
        wake(instance.serverId());
        return createdRow;
    }

    public List<MiddlewareOperation> listOperations(long projectId) {
        access.requireRead(projectId);
        return store.listOperations(projectId);
    }

    public MiddlewareOperation read(long projectId, String operationId) {
        access.requireRead(projectId);
        return store.read(projectId, checkedId(operationId));
    }

    public record Dispatch(String type, Map<String, Object> payload) {}

    @Transactional
    public Optional<Dispatch> next(long serverId) {
        var next = store.lockNext(serverId);
        if (next.isEmpty()) {
            return Optional.empty();
        }
        MiddlewareOperation row = next.get();
        if ("queued".equals(row.status()) && !access.canRun(row.actorId(), row.projectId(), serverId)) {
            // 与测试作业一致：尚未下发的操作在发起人失去执行权（撤权、降级、节点转出 dev/test）后直接取消，
            // 已被节点接收的操作仍按原 ID 重投，由节点账本去重并回报真实结果。
            // 取消后继续取下一条，避免同节点其余合法操作要等下一次唤醒；每轮都会终结一条 queued 行，循环有界。
            store.complete(row.operationId(), "cancelled", null, "actor_revoked", now());
            return next(serverId);
        }
        MiddlewareInstance instance = store.requireInstance(row.projectId(), row.instanceId());
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("operation_id", row.operationId());
        payload.put("project_id", row.projectId());
        payload.put("action", row.action());
        payload.put("kind", row.kind());
        payload.put("mode", row.mode());
        payload.put("instance_path", instance.instancePath());
        payload.put("archive_path", row.archivePath());
        payload.put("deadline", row.deadline() + "Z");
        if (row.targetPath() != null) {
            payload.put("target_path", row.targetPath());
        }
        if (row.pointLabel() != null) {
            payload.put("point_label", row.pointLabel());
        }
        if (row.baseId() != null) {
            payload.put("base_id", row.baseId());
        }
        if (row.pointName() != null) {
            payload.put("point_name", row.pointName());
        }
        return Optional.of(new Dispatch("middleware.execute", payload));
    }

    @Transactional
    public void accepted(long serverId, String operationId) {
        store.markAccepted(store.lockForNode(serverId, checkedId(operationId)).operationId(), now());
    }

    @Transactional
    public void finish(long serverId, String operationId, String status, JsonNode evidence, String output) {
        if (status == null || !MiddlewareOperation.TERMINAL.contains(status)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String note = output == null ? "" : output;
        if (note.length() > 512) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        MiddlewareOperation row = store.lockForNode(serverId, checkedId(operationId));
        String summary = note.substring(0, Math.min(note.length(), 64));
        if (row.status() != null && MiddlewareOperation.TERMINAL.contains(row.status())
                && !"uncertain".equals(row.status())) {
            if (!row.status().equals(status)) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            if ("succeeded".equals(status) && !sameEvidence(row.evidence(), evidence)) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            if (!"succeeded".equals(status) && !Objects.equals(row.lastError(), summary.isEmpty() ? null : summary)
                    && (row.lastError() == null || !summary.startsWith(row.lastError()))) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return;
        }
        if ("succeeded".equals(status)) {
            MiddlewareEvidence.requireValid(row.action(), row.kind(), row.mode(), evidence);
        }
        store.complete(row.operationId(), status, "succeeded".equals(status) ? write(evidence) : null,
                summary.isEmpty() ? null : summary, now());
    }

    @Scheduled(fixedDelay = 30000, initialDelay = 30000)
    public void expireStale() {
        LocalDateTime now = now();
        tx.executeWithoutResult(status -> store.expireStale(now.minus(GRACE), now));
    }

    private void wake(long serverId) {
        var ch = channel.getIfAvailable();
        if (ch == null) {
            return;
        }
        try {
            ch.wake(serverId);
        } catch (Exception ignored) {
            // 节点稍后 ready 时仍会拉取队列中的作业。
        }
    }

    private boolean sameEvidence(JsonNode stored, JsonNode incoming) {
        return stored != null && incoming != null && stored.equals(incoming);
    }

    private String write(JsonNode evidence) {
        try {
            return json.writeValueAsString(evidence);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    static String path(String value) {
        if (value == null || value.length() < 2 || value.length() > 512 || !value.startsWith("/")
                || value.contains("\0") || value.endsWith("/") || value.contains("//")) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        for (String part : value.split("/")) {
            if ("..".equals(part) || ".".equals(part)) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
        }
        return value;
    }

    static String checkedId(String id) {
        try {
            if (id != null && UUID.fromString(id).toString().equals(id)) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            // fall through
        }
        throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
