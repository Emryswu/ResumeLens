package com.arthur.jdragresume.sidecar;

import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.entity.JobDescription;
import com.arthur.jdragresume.entity.Resume;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.exception.ResourceNotFoundException;
import com.arthur.jdragresume.rag.RagProperties;
import com.arthur.jdragresume.rag.ResumeRagService;
import com.arthur.jdragresume.rag.RetrievedChunk;
import com.arthur.jdragresume.repository.JobDescriptionRepository;
import com.arthur.jdragresume.repository.ResumeRepository;
import com.arthur.jdragresume.security.CurrentUserService;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarDiagnoseRequest;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarDiagnoseResponse;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarJdInput;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarResumeChunk;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Authenticated, user-scoped orchestration service bridging Spring Boot storage + local ONNX RAG
 * retrieval to the Python LangGraph diagnosis workflow (/v1/diagnose).
 */
@Service
public class SidecarDiagnosisService {
    private final CurrentUserService currentUserService;
    private final ResumeRepository resumeRepository;
    private final JobDescriptionRepository jobDescriptionRepository;
    private final ResumeRagService resumeRagService;
    private final RagProperties ragProperties;
    private final PythonSidecarClient pythonSidecarClient;
    private final PythonSidecarProperties pythonSidecarProperties;

    public SidecarDiagnosisService(
            CurrentUserService currentUserService,
            ResumeRepository resumeRepository,
            JobDescriptionRepository jobDescriptionRepository,
            ResumeRagService resumeRagService,
            RagProperties ragProperties,
            PythonSidecarClient pythonSidecarClient,
            PythonSidecarProperties pythonSidecarProperties
    ) {
        this.currentUserService = currentUserService;
        this.resumeRepository = resumeRepository;
        this.jobDescriptionRepository = jobDescriptionRepository;
        this.resumeRagService = resumeRagService;
        this.ragProperties = ragProperties;
        this.pythonSidecarClient = pythonSidecarClient;
        this.pythonSidecarProperties = pythonSidecarProperties;
    }

    public SidecarStatusView getStatus() {
        boolean enabled = pythonSidecarProperties.isEnabled();
        boolean healthy = enabled && pythonSidecarClient.checkHealth();
        return new SidecarStatusView(
                enabled,
                healthy,
                pythonSidecarProperties.isPdfLayoutEnabled(),
                pythonSidecarProperties.isRerankEnabled()
        );
    }

    @Transactional(readOnly = true)
    public SidecarDiagnoseResult diagnose(Long resumeId, Long jobDescriptionId, String llmMode) {
        AppUser user = currentUserService.getCurrentUser();
        // Enforce strict user ownership on BOTH resume and job description to prevent IDOR.
        Resume resume = resumeRepository.findByIdAndUserId(resumeId, user.getId())
                .orElseThrow(() -> new ResourceNotFoundException("resume", resumeId));
        JobDescription job = jobDescriptionRepository.findByIdAndUserId(jobDescriptionId, user.getId())
                .orElseThrow(() -> new ResourceNotFoundException("jobDescription", jobDescriptionId));

        if (!pythonSidecarProperties.isEnabled()) {
            throw new BusinessException(
                    "AI_SERVICE_UNAVAILABLE",
                    "Python AI sidecar is disabled (set app.python-sidecar.enabled=true to activate)"
            );
        }

        List<RetrievedChunk> retrieved = resumeRagService.retrieve(user, resume, job);
        List<SidecarResumeChunk> sidecarChunks = retrieved.stream()
                .map(chunk -> new SidecarResumeChunk(
                        "chunk-" + chunk.chunkIndex(),
                        chunk.section(),
                        chunk.content(),
                        Math.max(0.0, Math.min(1.0, chunk.rawSimilarity()))
                ))
                .toList();

        SidecarJdInput jdInput = new SidecarJdInput(
                nullToEmpty(job.getTitle()),
                nullToEmpty(job.getDescription()),
                nullToEmpty(job.getRequirements())
        );
        String resolvedMode = "openai_compat".equals(llmMode) ? "openai_compat" : "mock";
        SidecarDiagnoseRequest sidecarRequest = new SidecarDiagnoseRequest(
                jdInput,
                sidecarChunks,
                ragProperties.getMinSimilarity(),
                ragProperties.getTopK(),
                ragProperties.isHybridEnabled(),
                ragProperties.getKeywordBoost(),
                ragProperties.getMaxKeywordBoosts(),
                resolvedMode,
                1
        );

        SidecarDiagnoseResponse report = pythonSidecarClient.diagnoseMatch(sidecarRequest)
                .orElseThrow(() -> new BusinessException(
                        "AI_SERVICE_UNAVAILABLE",
                        "Python AI sidecar is currently unreachable or returned an invalid response"
                ));

        return new SidecarDiagnoseResult(resume.getId(), job.getId(), resolvedMode, report);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    public record SidecarStatusView(
            boolean enabled,
            boolean healthy,
            boolean pdfLayoutEnabled,
            boolean rerankEnabled
    ) {
    }

    public record SidecarDiagnoseResult(
            Long resumeId,
            Long jobDescriptionId,
            String llmMode,
            SidecarDiagnoseResponse report
    ) {
    }
}
