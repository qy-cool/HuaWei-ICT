package cloide.server.module.acceptance;

import cloide.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 契约见 docs/openapi/openapi-acceptance.json。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/projects/{projectId}/acceptance-records")
public class AcceptanceController {
    public record Create(
            @NotNull UUID requestId,
            @NotNull UUID mergeRunId,
            @NotBlank @Size(max = 200) String requirementTitle,
            @Size(max = 4000) String requirementDetail,
            @Pattern(regexp = "[A-Za-z0-9._:/@+-]{1,128}") String declaredModel,
            @PositiveOrZero Long declaredInputTokens,
            @PositiveOrZero Long declaredOutputTokens,
            @DecimalMin("0") @Digits(integer = 10, fraction = 4) BigDecimal declaredCost,
            @Pattern(regexp = "[A-Z]{3}") String declaredCostCurrency,
            @Size(max = 255) String declaredCostBasis,
            @Size(max = 4000) String manualInterventions) {}

    public record SignOff(@NotNull @Pattern(regexp = "accepted|rejected") String decision,
            @Size(max = 1000) String comment) {}

    private final AcceptanceService service;

    @PostMapping
    public ApiResponse<AcceptanceService.Detail> create(@PathVariable long projectId, @Valid @RequestBody Create body) {
        return ApiResponse.success(service.create(projectId, body));
    }

    @GetMapping
    public ApiResponse<List<AcceptanceService.Summary>> list(@PathVariable long projectId) {
        return ApiResponse.success(service.list(projectId));
    }

    @GetMapping("/{recordId}")
    public ApiResponse<AcceptanceService.Detail> read(@PathVariable long projectId, @PathVariable UUID recordId) {
        return ApiResponse.success(service.read(projectId, recordId.toString()));
    }

    @PostMapping("/{recordId}/sign-off")
    public ApiResponse<AcceptanceService.Detail> signOff(@PathVariable long projectId, @PathVariable UUID recordId,
            @Valid @RequestBody SignOff body) {
        return ApiResponse.success(service.signOff(projectId, recordId.toString(), body));
    }
}
