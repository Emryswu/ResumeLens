package com.arthur.jdragresume.controller;

import com.arthur.jdragresume.common.ApiResponse;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.security.CurrentUserService;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter;
import com.arthur.jdragresume.sidecar.PythonSidecarProperties;
import com.arthur.jdragresume.sidecar.SidecarDiagnosisService;
import com.arthur.jdragresume.sidecar.SidecarDiagnosisService.SidecarDiagnoseResult;
import com.arthur.jdragresume.sidecar.SidecarDiagnosisService.SidecarStatusView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

@RestController
public class SidecarDiagnosisController {
    private static final String RATE_LIMIT_SCOPE = "sidecar-diagnose";

    private final SidecarDiagnosisService sidecarDiagnosisService;
    private final CurrentUserService currentUserService;
    private final SlidingWindowRateLimiter rateLimiter;
    private final ClientIpResolver clientIps;
    private final PythonSidecarProperties sidecarProperties;

    public SidecarDiagnosisController(
            SidecarDiagnosisService sidecarDiagnosisService,
            CurrentUserService currentUserService,
            SlidingWindowRateLimiter rateLimiter,
            ClientIpResolver clientIps,
            PythonSidecarProperties sidecarProperties
    ) {
        this.sidecarDiagnosisService = sidecarDiagnosisService;
        this.currentUserService = currentUserService;
        this.rateLimiter = rateLimiter;
        this.clientIps = clientIps;
        this.sidecarProperties = sidecarProperties;
    }

    @GetMapping("/api/sidecar/status")
    public ApiResponse<SidecarStatusView> status() {
        return ApiResponse.ok(sidecarDiagnosisService.getStatus());
    }

    @PostMapping("/api/resumes/{resumeId}/sidecar-diagnose")
    public ApiResponse<SidecarDiagnoseResult> diagnose(
            @PathVariable Long resumeId,
            @Valid @RequestBody SidecarDiagnoseApiRequest request,
            HttpServletRequest httpRequest
    ) {
        enforceRateLimit(httpRequest);
        return ApiResponse.ok(sidecarDiagnosisService.diagnose(
                resumeId,
                request.jobDescriptionId(),
                request.llmMode()
        ));
    }

    private void enforceRateLimit(HttpServletRequest httpRequest) {
        String ip = clientIps.resolve(httpRequest);
        long windowMs = Duration.ofMinutes(Math.max(1, sidecarProperties.getDiagnoseWindowMinutes())).toMillis();
        // Per AGENTS.md: check IP aggregate bucket first, then per-subject bucket.
        SlidingWindowRateLimiter.Key ipKey = new SlidingWindowRateLimiter.Key(RATE_LIMIT_SCOPE, ip, null);
        if (!rateLimiter.tryAcquire(ipKey, sidecarProperties.getDiagnoseIpMaxPerWindow(), windowMs)) {
            throw new BusinessException("RATE_LIMITED", "请求过于频繁，请稍后再试");
        }
        AppUser currentUser = currentUserService.getCurrentUser();
        SlidingWindowRateLimiter.Key userKey = new SlidingWindowRateLimiter.Key(
                RATE_LIMIT_SCOPE,
                ip,
                Long.toString(currentUser.getId())
        );
        if (!rateLimiter.tryAcquire(userKey, sidecarProperties.getDiagnoseMaxPerWindow(), windowMs)) {
            throw new BusinessException("RATE_LIMITED", "诊断请求过于频繁，请稍后再试");
        }
    }

    public record SidecarDiagnoseApiRequest(
            @NotNull(message = "jobDescriptionId 不能为空") Long jobDescriptionId,
            @Pattern(regexp = "^(mock|openai_compat)$", message = "llmMode 只能是 mock 或 openai_compat")
            String llmMode
    ) {
    }
}
