package com.arthur.jdragresume.sidecar;

import com.arthur.jdragresume.common.LogSafe;
import com.arthur.jdragresume.service.PromptRedactor;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.PdfLayoutRequest;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.PdfLayoutResponse;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarDiagnoseRequest;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarDiagnoseResponse;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarJdInput;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarRerankRequest;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarRerankResponse;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarResumeChunk;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * Zero-extra-dependency JDK 21 HTTP bridge to the optional Python AI sidecar (ai-orchestrator-py).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Uses {@link ProxySelector#of(java.net.InetSocketAddress)} with {@code null} (DIRECT, bypassing system proxies).</li>
 *   <li>Strict connect &amp; read timeouts so sidecar outages can never stall core Spring Boot flows.</li>
 *   <li>Redacts outbound text copies via {@link PromptRedactor} before calling LLM diagnosis endpoints.</li>
 *   <li>Swallows all transport/protocol errors safely with {@link LogSafe#describe(Throwable)} and returns {@link Optional#empty()}.</li>
 * </ul>
 */
@Component
public class PythonSidecarClient {
    private static final Logger log = LoggerFactory.getLogger(PythonSidecarClient.class);
    private static final int DEFAULT_MAX_PDF_PAGES = 12;

    private final PythonSidecarProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public PythonSidecarClient(PythonSidecarProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        int connectMs = Math.max(100, properties.getConnectTimeoutMs());
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .proxy(ProxySelector.of(null))
                .connectTimeout(Duration.ofMillis(connectMs))
                .build();
    }

    public Optional<PdfLayoutResponse> parsePdfLayout(String filename, byte[] pdfBytes) {
        if (!properties.isEnabled() || !properties.isPdfLayoutEnabled()) {
            return Optional.empty();
        }
        if (pdfBytes == null || pdfBytes.length == 0) {
            return Optional.empty();
        }
        String safeName = (filename == null || filename.isBlank()) ? "resume.pdf" : filename.trim();
        PdfLayoutRequest payload = new PdfLayoutRequest(
                safeName,
                Base64.getEncoder().encodeToString(pdfBytes),
                DEFAULT_MAX_PDF_PAGES,
                true
        );
        return postJson("/v1/parse/pdf-layout", payload, PdfLayoutResponse.class, properties.getReadTimeoutMs());
    }

    public Optional<SidecarRerankResponse> rerankChunks(SidecarRerankRequest request) {
        if (!properties.isEnabled() || !properties.isRerankEnabled() || request == null) {
            return Optional.empty();
        }
        return postJson("/v1/rerank", request, SidecarRerankResponse.class, properties.getReadTimeoutMs());
    }

    public Optional<SidecarDiagnoseResponse> diagnoseMatch(SidecarDiagnoseRequest request) {
        if (!properties.isEnabled() || request == null) {
            return Optional.empty();
        }
        // Always redact outbound copies before crossing the AI diagnosis boundary.
        SidecarDiagnoseRequest redactedOutbound = redactOutboundDiagnoseRequest(request);
        return postJson("/v1/diagnose", redactedOutbound, SidecarDiagnoseResponse.class, properties.getDiagnoseTimeoutMs());
    }

    public boolean checkHealth() {
        if (!properties.isEnabled()) {
            return false;
        }
        String baseUrl = properties.normalizedBaseUrl();
        if (baseUrl.isEmpty()) {
            return false;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/health"))
                    .GET()
                    .timeout(Duration.ofMillis(Math.max(200, properties.getConnectTimeoutMs())))
                    .header("Accept", "application/json")
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return response.statusCode() == 200;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Python sidecar health check interrupted: {}", LogSafe.describe(ex));
            return false;
        } catch (Exception ex) {
            log.warn("Python sidecar health check failed: {}", LogSafe.describe(ex));
            return false;
        }
    }

    private <T> Optional<T> postJson(String path, Object payload, Class<T> responseType, int readTimeoutMs) {
        String baseUrl = properties.normalizedBaseUrl();
        if (baseUrl.isEmpty()) {
            return Optional.empty();
        }
        try {
            String bodyJson = objectMapper.writeValueAsString(payload);
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                    .timeout(Duration.ofMillis(Math.max(200, readTimeoutMs)))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                log.warn("Python sidecar {} returned non-200 status={}", path, response.statusCode());
                return Optional.empty();
            }
            String responseBody = response.body();
            if (responseBody == null || responseBody.isBlank()) {
                log.warn("Python sidecar {} returned empty body", path);
                return Optional.empty();
            }
            return Optional.ofNullable(objectMapper.readValue(responseBody, responseType));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Python sidecar {} interrupted: {}", path, LogSafe.describe(ex));
            return Optional.empty();
        } catch (Exception ex) {
            log.warn("Python sidecar {} failed and will fall back: {}", path, LogSafe.describe(ex));
            return Optional.empty();
        }
    }

    private static SidecarDiagnoseRequest redactOutboundDiagnoseRequest(SidecarDiagnoseRequest request) {
        SidecarJdInput jd = request.jd();
        SidecarJdInput redactedJd = jd == null ? null : new SidecarJdInput(
                PromptRedactor.redact(jd.title()),
                PromptRedactor.redact(jd.description()),
                PromptRedactor.redact(jd.requirements())
        );
        List<SidecarResumeChunk> redactedChunks = request.chunks() == null ? List.of() : request.chunks().stream()
                .map(chunk -> new SidecarResumeChunk(
                        chunk.chunkId(),
                        chunk.section(),
                        PromptRedactor.redact(chunk.text()),
                        chunk.rawScore()
                ))
                .toList();
        return new SidecarDiagnoseRequest(
                redactedJd,
                redactedChunks,
                request.semanticThreshold(),
                request.topK(),
                request.hybridEnabled(),
                request.keywordBoost(),
                request.maxKeywordBoosts(),
                request.llmMode(),
                request.maxCitationRepairs()
        );
    }
}
