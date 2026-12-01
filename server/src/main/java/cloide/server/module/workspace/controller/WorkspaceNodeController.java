package cloide.server.module.workspace.controller;

import cloide.server.common.ApiResponse;
import cloide.server.module.workspace.service.WorkspaceService;
import cloide.server.websocket.AgentAuthenticationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/workspace-agent")
public class WorkspaceNodeController {
    public record Observation(@Positive long generation,@NotNull @Pattern(regexp="running|sleeping|failed") String state) { }
    public record WorkingTreeReport(@Positive long generation,
            @NotBlank @Pattern(regexp="[0-9a-f]{40}") String headSha,
            boolean clean, @Min(0) int untrackedCount,
            java.util.List<@Size(max=256) String> dirtyPaths) { }
    private final AgentAuthenticationService auth;
    private final WorkspaceService workspaces;

    @GetMapping("/{id}/runtime")
    public ResponseEntity<ApiResponse<WorkspaceService.Runtime>> desired(@RequestParam long serverId,@PathVariable UUID id,
            @RequestHeader(value="X-Agent-Token",required=false) String token) {
        auth.authenticate(serverId,token);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(workspaces.runtime(serverId,id.toString())));
    }
    @PostMapping("/{id}/observations")
    public ApiResponse<Void> observe(@RequestParam long serverId,@PathVariable UUID id,
            @RequestHeader(value="X-Agent-Token",required=false) String token,@Valid @RequestBody Observation body) {
        auth.authenticate(serverId,token);
        workspaces.observe(serverId,id.toString(),body.generation,body.state);
        return ApiResponse.success(null);
    }

    @PostMapping("/{id}/working-tree")
    public ApiResponse<Void> workingTree(@RequestParam long serverId, @PathVariable UUID id,
            @RequestHeader(value="X-Agent-Token",required=false) String token,
            @Valid @RequestBody WorkingTreeReport body) {
        auth.authenticate(serverId,token);
        workspaces.reportWorkingTree(serverId, id.toString(), body.generation(), body.headSha(),
                body.clean(), body.untrackedCount(), body.dirtyPaths());
        return ApiResponse.success(null);
    }
}
