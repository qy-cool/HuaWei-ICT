package cloide.server.module.gateway;

import cloide.server.common.ApiResponse;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/coding-tasks/{taskId}/model-usage")
public class ModelUsageController {
    private final ModelGatewayService service;

    @GetMapping
    public ApiResponse<ModelGatewayService.UsageView> get(@PathVariable long projectId, @PathVariable UUID taskId) {
        return ApiResponse.success(service.usage(projectId, taskId));
    }
}
