package cloide.server.module.middleware;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Set;

public record MiddlewareOperation(String operationId, String requestId, long projectId, long serverId, long instanceId,
        long actorId, String action, String kind, String mode, String archivePath, String targetPath,
        String pointLabel, String baseId, String pointName, String status, String outcome, String outcomeMessage,
        JsonNode evidence, String lastError, String createdAt, String deadline, String updatedAt,
        String acceptedAt, String finishedAt) {

    static final Set<String> TERMINAL = Set.of("succeeded", "failed", "cancelled", "uncertain");

    static String outcome(String action, String status) {
        if (!"succeeded".equals(status)) {
            return null;
        }
        return "backup".equals(action) ? "backup_created" : "restored_verified";
    }

    static String outcomeMessage(String action, String status) {
        if (!"succeeded".equals(status)) {
            return null;
        }
        return "backup".equals(action) ? "备份已生成" : "已恢复并核验";
    }
}
