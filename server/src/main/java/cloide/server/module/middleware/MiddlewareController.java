package cloide.server.module.middleware;

import cloide.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/middleware")
public class MiddlewareController {
    public record InstanceRegistration(@NotBlank @Size(max = 100) String name, @Positive long serverId,
            @NotBlank @Pattern(regexp = "postgres|redis-persistent|redis-cache|rabbitmq") String kind,
            @NotBlank @Size(max = 512) String instancePath, @Size(max = 512) String vaultPath) {}

    public record OperationRequest(@NotNull UUID requestId, @Positive long instanceId,
            @NotBlank @Pattern(regexp = "backup|restore") String action,
            @Pattern(regexp = "logical|pitr") String mode, @NotBlank @Size(max = 512) String archivePath,
            @Size(max = 512) String targetPath, @Size(max = 100) String pointLabel, @Size(max = 64) String baseId,
            @Size(max = 128) String pointName) {}

    private final MiddlewareService middleware;

    @GetMapping("/instances")
    public ApiResponse<List<MiddlewareInstance>> listInstances(@PathVariable long projectId) {
        return ApiResponse.success(middleware.listInstances(projectId));
    }

    @PostMapping("/instances")
    public ApiResponse<MiddlewareInstance> register(@PathVariable long projectId,
            @Valid @RequestBody InstanceRegistration body) {
        return ApiResponse.success(middleware.register(projectId, body.name(), body.serverId(), body.kind(),
                body.instancePath(), body.vaultPath()));
    }

    @GetMapping("/operations")
    public ApiResponse<List<MiddlewareOperation>> listOperations(@PathVariable long projectId) {
        return ApiResponse.success(middleware.listOperations(projectId));
    }

    @PostMapping("/operations")
    public ApiResponse<MiddlewareOperation> create(@PathVariable long projectId,
            @Valid @RequestBody OperationRequest body) {
        return ApiResponse.success(middleware.create(projectId, body.requestId(), body.instanceId(), body.action(),
                body.mode(), body.archivePath(), body.targetPath(), body.pointLabel(), body.baseId(), body.pointName()));
    }

    @GetMapping("/operations/{operationId}")
    public ApiResponse<MiddlewareOperation> get(@PathVariable long projectId, @PathVariable UUID operationId) {
        return ApiResponse.success(middleware.read(projectId, operationId.toString()));
    }
}
