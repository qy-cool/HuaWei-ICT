package cloide.server.module.release;

import cloide.server.common.ApiResponse;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/releases")
public class ReleaseProvenanceController {
    private final ReleaseProvenanceService provenance;

    @GetMapping("/{releaseId}/provenance")
    public ApiResponse<ReleaseProvenanceService.Provenance> get(@PathVariable long projectId,
            @PathVariable UUID releaseId) {
        return ApiResponse.success(provenance.read(projectId, releaseId.toString()));
    }
}
