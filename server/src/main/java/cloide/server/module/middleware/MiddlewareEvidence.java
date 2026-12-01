package cloide.server.module.middleware;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.Set;

/** 中控在宣布“备份已生成 / 已恢复并核验”之前检查回执证据形状。 */
final class MiddlewareEvidence {
    private MiddlewareEvidence() {}

    static void requireValid(String action, String kind, String mode, JsonNode evidence) {
        if (evidence == null || !evidence.isObject()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        if ("backup".equals(action)) {
            String digest = text(evidence, "sha256");
            if (digest == null || !digest.matches("[0-9a-f]{64}") || !evidence.path("bytes").canConvertToLong()
                    || evidence.path("bytes").longValue() < 0) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            return;
        }
        switch (kind) {
            case "postgres" -> postgresRestore(mode, evidence);
            case "redis-persistent" -> redisPersistent(evidence);
            case "redis-cache" -> redisCache(evidence);
            case "rabbitmq" -> rabbit(evidence);
            default -> throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
    }

    private static void postgresRestore(String mode, JsonNode evidence) {
        if (!Boolean.TRUE.equals(bool(evidence, "sourceWritable"))) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        Set<Long> source = ids(evidence, "sourceOrders");
        Set<Long> restored = ids(evidence, "restoredOrders");
        if (source.isEmpty() || !source.containsAll(restored)) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        if ("pitr".equals(mode)) {
            if (text(evidence, "pointName") == null || text(evidence, "replayedLsn") == null) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            Set<Long> excluded = ids(evidence, "excludedOrders");
            if (excluded.isEmpty() || !source.containsAll(excluded) || intersects(restored, excluded)
                    || !source.equals(union(restored, excluded))) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
        }
    }

    private static void redisPersistent(JsonNode evidence) {
        JsonNode keys = evidence.path("keys");
        JsonNode ttls = evidence.path("ttlSeconds");
        if (!keys.isArray() || keys.isEmpty() || !ttls.isObject()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        for (JsonNode key : keys) {
            if (!key.isTextual() || key.textValue().isBlank()) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            JsonNode ttl = ttls.path(key.textValue());
            if (!ttl.canConvertToLong() || ttl.longValue() <= 0) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
        }
    }

    private static void redisCache(JsonNode evidence) {
        if (!Boolean.TRUE.equals(bool(evidence, "emptyCache"))
                || !"application".equals(text(evidence, "sourceOfTruth"))) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
    }

    private static void rabbit(JsonNode evidence) {
        if (!Boolean.TRUE.equals(bool(evidence, "topologyVerified"))) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        JsonNode ids = evidence.path("messageIds");
        if (!ids.isArray() || ids.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        for (JsonNode id : ids) {
            if (!id.isTextual() || id.textValue().isBlank()) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.textValue().isBlank() ? value.textValue() : null;
    }

    private static Boolean bool(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isBoolean() ? value.booleanValue() : null;
    }

    private static Set<Long> ids(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isArray()) {
            throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
        }
        Set<Long> ids = new HashSet<>();
        for (JsonNode item : value) {
            if (!item.canConvertToLong()) {
                throw new BusinessException(ErrorCode.RESOURCE_CONFLICT);
            }
            ids.add(item.longValue());
        }
        return ids;
    }

    private static boolean intersects(Set<Long> left, Set<Long> right) {
        for (Long value : left) {
            if (right.contains(value)) {
                return true;
            }
        }
        return false;
    }

    private static Set<Long> union(Set<Long> left, Set<Long> right) {
        Set<Long> all = new HashSet<>(left);
        all.addAll(right);
        return all;
    }
}
