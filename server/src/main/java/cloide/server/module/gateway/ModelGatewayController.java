package cloide.server.module.gateway;

import cloide.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/model-gateway")
public class ModelGatewayController {
    private final ModelGatewayService service;

    public record Upsert(
            @NotNull UUID requestId,
            Integer expectedVersion,
            Boolean enabled,
            @NotBlank @Size(max=128) String model,
            @NotBlank @Size(max=512) String baseUrl,
            @Size(max=512) String apiKey,
            boolean allowInsecureHttp,
            @NotNull @Size(min=1, max=32) List<@NotBlank @Size(max=240) String> sourceFiles,
            @Min(1) @Max(10_000_000) int maxInputTokens,
            @Min(1) @Max(2_000_000) int maxOutputTokens,
            @Min(1) @Max(32) int maxRounds,
            @Min(5) @Max(300) int requestTimeoutSeconds,
            @Min(60) @Max(3600) int leaseTtlSeconds) {}

    @GetMapping
    public ApiResponse<ModelGatewayService.PolicyView> get(@PathVariable long projectId) {
        return ApiResponse.success(service.get(projectId));
    }

    @PutMapping
    public ApiResponse<ModelGatewayService.PolicyView> put(@PathVariable long projectId,
            @Valid @RequestBody Upsert body) {
        return ApiResponse.success(service.upsert(projectId, body));
    }
}
