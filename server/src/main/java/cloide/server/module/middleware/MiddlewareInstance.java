package cloide.server.module.middleware;

public record MiddlewareInstance(long id, long projectId, long serverId, String name, String kind,
        String instancePath, String vaultPath, long createdBy, String createdAt) {}
