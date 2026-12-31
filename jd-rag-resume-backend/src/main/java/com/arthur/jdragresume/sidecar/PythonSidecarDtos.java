package com.arthur.jdragresume.sidecar;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * Type-safe Java 21 record DTOs mirroring the Pydantic v2 HTTP contracts of ai-orchestrator-py.
 */
public final class PythonSidecarDtos {
    private PythonSidecarDtos() {
    }

    public record PdfLayoutRequest(
            String filename,
            @JsonProperty("pdf_base64") String pdfBase64,
            @JsonProperty("max_pages") int maxPages,
            @JsonProperty("strip_header_footer") boolean stripHeaderFooter
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PdfLayoutResponse(
            @JsonProperty("reconstructed_text") String reconstructedText,
            @JsonProperty("page_count") int pageCount,
            @JsonProperty("detected_layout") String detectedLayout,
            @JsonProperty("column_split_ratio") Double columnSplitRatio,
            @JsonProperty("detected_sections") List<String> detectedSections,
            @JsonProperty("page_layouts") List<String> pageLayouts,
            @JsonProperty("elapsed_ms") double elapsedMs
    ) {
    }

    public record SidecarJdInput(
            String title,
            String description,
            String requirements
    ) {
    }

    public record SidecarResumeChunk(
            @JsonProperty("chunk_id") String chunkId,
            String section,
            String text,
            @JsonProperty("raw_score") double rawScore
    ) {
    }

    public record SidecarRerankRequest(
            SidecarJdInput jd,
            List<SidecarResumeChunk> chunks,
            @JsonProperty("semantic_threshold") double semanticThreshold,
            @JsonProperty("top_k") int topK,
            @JsonProperty("hybrid_enabled") boolean hybridEnabled,
            @JsonProperty("keyword_boost") double keywordBoost,
            @JsonProperty("max_keyword_boosts") int maxKeywordBoosts
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SidecarFeatureBreakdown(
            @JsonProperty("raw_semantic") double rawSemantic,
            @JsonProperty("bm25f_interaction") double bm25fInteraction,
            @JsonProperty("char_ngram_alignment") double charNgramAlignment,
            @JsonProperty("skill_coverage_entropy") double skillCoverageEntropy,
            @JsonProperty("keyword_boost") double keywordBoost,
            @JsonProperty("section_bonus") double sectionBonus
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SidecarRerankedChunk(
            @JsonProperty("chunk_id") String chunkId,
            String section,
            String text,
            @JsonProperty("raw_score") double rawScore,
            @JsonProperty("boosted_score") double boostedScore,
            @JsonProperty("rerank_score") double rerankScore,
            @JsonProperty("section_bonus") double sectionBonus,
            @JsonProperty("matched_keywords") List<String> matchedKeywords,
            boolean kept,
            String status,
            @JsonProperty("boost_would_cross") boolean boostWouldCross,
            @JsonProperty("feature_breakdown") SidecarFeatureBreakdown featureBreakdown
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SidecarHardSkillSummary(
            List<String> required,
            List<String> matched,
            List<String> missing,
            List<String> preferred,
            @JsonProperty("score_cap") double scoreCap
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SidecarRerankResponse(
            @JsonProperty("semantic_threshold") double semanticThreshold,
            @JsonProperty("top_k") int topK,
            @JsonProperty("short_circuited") boolean shortCircuited,
            @JsonProperty("kept_count") int keptCount,
            @JsonProperty("over_topk_count") int overTopkCount,
            @JsonProperty("filtered_count") int filteredCount,
            @JsonProperty("boost_would_cross_count") int boostWouldCrossCount,
            List<SidecarRerankedChunk> chunks,
            @JsonProperty("hard_skills") SidecarHardSkillSummary hardSkills
    ) {
    }

    public record SidecarDiagnoseRequest(
            SidecarJdInput jd,
            List<SidecarResumeChunk> chunks,
            @JsonProperty("semantic_threshold") double semanticThreshold,
            @JsonProperty("top_k") int topK,
            @JsonProperty("hybrid_enabled") boolean hybridEnabled,
            @JsonProperty("keyword_boost") double keywordBoost,
            @JsonProperty("max_keyword_boosts") int maxKeywordBoosts,
            @JsonProperty("llm_mode") String llmMode,
            @JsonProperty("max_citation_repairs") int maxCitationRepairs
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SidecarCitationEvidence(
            @JsonProperty("chunk_id") String chunkId,
            String quote,
            String claim,
            boolean verified,
            String reason
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SidecarCitationVerification(
            @JsonProperty("total_submitted") int totalSubmitted,
            @JsonProperty("verified_count") int verifiedCount,
            @JsonProperty("rejected_count") int rejectedCount,
            @JsonProperty("repair_attempts") int repairAttempts,
            boolean degraded,
            @JsonProperty("rejected_reasons") List<String> rejectedReasons
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SidecarNodeTrace(
            @JsonProperty("step_name") String stepName,
            String status,
            @JsonProperty("duration_ms") double durationMs,
            Map<String, Object> detail
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SidecarDiagnoseResponse(
            @JsonProperty("match_score") double matchScore,
            String verdict,
            @JsonProperty("short_circuited") boolean shortCircuited,
            @JsonProperty("llm_calls") int llmCalls,
            String summary,
            List<String> strengths,
            List<String> gaps,
            List<String> suggestions,
            List<SidecarCitationEvidence> citations,
            @JsonProperty("hard_skills") SidecarHardSkillSummary hardSkills,
            @JsonProperty("citation_verification") SidecarCitationVerification citationVerification,
            List<SidecarNodeTrace> trace
    ) {
    }
}
