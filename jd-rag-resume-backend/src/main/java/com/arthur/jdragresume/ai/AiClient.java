package com.arthur.jdragresume.ai;

import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.service.PromptRedactor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.function.Supplier;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class AiClient {
    private final AiProperties aiProperties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final ChatGptPlanClient chatGptPlanClient;
    private final Supplier<String> localToken;

    @Autowired
    public AiClient(AiProperties aiProperties, ObjectMapper objectMapper) {
        this(aiProperties, objectMapper, null);
    }

    /** Explicit opt-in for a local, single-user developer process, not shared web credentials. */
    public static AiClient forLocalChatGpt(AiProperties properties, ObjectMapper mapper, Supplier<String> token) {
        return new AiClient(properties, mapper, java.util.Objects.requireNonNull(token));
    }

    private AiClient(AiProperties aiProperties, ObjectMapper objectMapper, Supplier<String> localToken) {
        this.aiProperties = aiProperties;
        this.objectMapper = objectMapper;
        this.localToken = localToken;
        this.chatGptPlanClient = localToken == null ? null : new ChatGptPlanClient(objectMapper, timeout());
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(timeout())
                .build();
    }

    /**
     * A complete report measured 1100-1200 completion tokens with deepseek-flash, so the former 1200 cut most replies
     * off mid-JSON (finish_reason=length). 3000 leaves room for the longest reports seen so far.
     */
    public static final int ANALYSIS_MAX_TOKENS = 3000;

    /**
     * An analysis reply plus the provider's bookkeeping about it. {@code content} is empty, never null, when the
     * provider sent no text; {@code finishReason} "length" means the reply was cut off at {@link #ANALYSIS_MAX_TOKENS};
     * the token counts are null when the provider does not report usage.
     */
    public record Completion(String content, String finishReason, Integer promptTokens, Integer completionTokens) {
    }

    public String chat(String systemPrompt, String userPrompt) {
        Completion completion = complete(systemPrompt, userPrompt);
        if (completion.content().isBlank()) {
            throw new BusinessException("AI_RESPONSE_EMPTY",
                    "AI response content is empty (finish_reason=" + completion.finishReason() + ")");
        }
        return completion.content();
    }

    public Completion complete(String systemPrompt, String userPrompt) {
        if (aiProperties.isMockEnabled()) {
            return new Completion(mockAnalysisResponse(), "stop", null, null);
        }
        validateConfig();
        Map<String, Object> body = Map.of(
                "model", aiProperties.getModel(),
                "temperature", 0.2,
                "thinking", Map.of("type", "disabled"),
                "response_format", Map.of("type", "json_object"),
                "max_tokens", ANALYSIS_MAX_TOKENS,
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userPrompt)
                )
        );
        JsonNode response = post(body, timeout());
        JsonNode choice = response.path("choices").path(0);
        String finishReason = choice.path("finish_reason").isTextual() ? choice.path("finish_reason").asText() : null;
        // An empty reply is returned, not thrown, so the caller still logs its usage and treats it as model output.
        // Only a JSON string counts as text: a null content must not turn into the four characters "null".
        JsonNode content = choice.path("message").path("content");
        JsonNode usage = response.path("usage");
        return new Completion(content.isTextual() ? content.asText() : "", finishReason,
                intOrNull(usage.path("prompt_tokens")), intOrNull(usage.path("completion_tokens")));
    }

    private static Integer intOrNull(JsonNode node) {
        return node.canConvertToInt() ? node.asInt() : null;
    }

    /**
     * Function-calling round used by the agent loop. Returns the raw assistant message
     * ({@code content} may be null when the model only emits {@code tool_calls}).
     * No JSON response_format here: tool calls and the final natural-language answer
     * would both be distorted by it. The caller passes the remaining turn budget as timeout.
     */
    public JsonNode chatWithTools(List<Map<String, Object>> messages, List<Map<String, Object>> tools, Duration timeout) {
        return chatWithTools(messages, tools, timeout, ReasoningEffort.HIGH);
    }

    public JsonNode chatWithTools(List<Map<String, Object>> messages, List<Map<String, Object>> tools, Duration timeout,
                                  ReasoningEffort effort) {
        validateConfig();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", aiProperties.getModel());
        if (chatGptPlanClient != null) {
            if (effort != ReasoningEffort.DEFAULT && effort != ReasoningEffort.OFF) {
                body.put("reasoning_effort", effort.providerValue());
            }
        } else if (effort == ReasoningEffort.OFF) {
            body.put("temperature", 0.2);
            body.put("thinking", Map.of("type", "disabled"));
            body.put("max_tokens", 1500);
        } else {
            if (effort == ReasoningEffort.DEFAULT || effort == ReasoningEffort.MEDIUM || effort == ReasoningEffort.XHIGH) {
                throw new BusinessException("AI_REQUEST_FAILED", "Unsupported reasoning effort for the API Key model");
            }
            body.put("thinking", Map.of("type", "enabled"));
            body.put("reasoning_effort", effort.providerValue());
            // Reasoning and the answer share this budget; the old 1500 limit could exhaust it before a tool call.
            body.put("max_tokens", 16384);
        }
        body.put("messages", messages);
        if (!tools.isEmpty()) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }
        JsonNode message = send(body, timeout);
        if (message.isMissingNode() || !message.isObject()) {
            throw new BusinessException("AI_RESPONSE_EMPTY", "AI response message is empty");
        }
        return message;
    }

    private JsonNode send(Map<String, Object> body, Duration requestTimeout) {
        return post(body, requestTimeout).path("choices").path(0).path("message");
    }

    private JsonNode post(Map<String, Object> body, Duration requestTimeout) {
        if (chatGptPlanClient != null) {
            long started = System.nanoTime();
            String token = localToken.get();
            Duration remaining = requestTimeout.minusNanos(System.nanoTime() - started);
            if (remaining.isZero() || remaining.isNegative()) {
                throw new BusinessException("AI_TIMEOUT", "ChatGPT authorization exceeded request budget");
            }
            return chatGptPlanClient.complete(outboundBody(body), token, remaining);
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(resolveChatCompletionsUrl()))
                    .timeout(requestTimeout)
                    .header("Authorization", "Bearer " + aiProperties.getApiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(
                            outboundBody(body))))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw providerException(response.statusCode());
            }
            return objectMapper.readTree(response.body());
        } catch (BusinessException ex) {
            throw ex;
        } catch (HttpTimeoutException ex) {
            throw new BusinessException("AI_TIMEOUT", "AI service timed out", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException("AI_REQUEST_INTERRUPTED", "AI request was interrupted", ex);
        } catch (Exception ex) {
            throw new BusinessException("AI_REQUEST_ERROR", "failed to call AI service", ex);
        }
    }

    private JsonNode outboundBody(Map<String, Object> body) {
        ObjectNode copy = objectMapper.valueToTree(body);
        // Redact data, preserving protocol identifiers (model, roles, call ids, function names).
        for (JsonNode value : copy.path("messages")) {
            ObjectNode message = (ObjectNode) value;
            for (String field : List.of("content", "reasoning_content")) {
                if (message.has(field)) message.set(field, PromptRedactor.redact(message.get(field)));
            }
            for (JsonNode call : message.path("tool_calls")) {
                ObjectNode function = (ObjectNode) call.get("function");
                function.set("arguments", PromptRedactor.redact(function.get("arguments")));
            }
        }
        if (copy.has("tools")) copy.set("tools", PromptRedactor.redact(copy.get("tools")));
        return copy;
    }

    /** Per-request ceiling from configuration; the agent loop never waits longer than this per model call. */
    public Duration timeout() {
        long seconds = aiProperties.getTimeoutSeconds() <= 0 ? 60 : aiProperties.getTimeoutSeconds();
        return Duration.ofSeconds(seconds);
    }

    private BusinessException providerException(int statusCode) {
        return switch (statusCode) {
            case 401, 403 -> new BusinessException("AI_AUTH_FAILED", "AI credentials were rejected");
            case 402 -> new BusinessException("AI_BALANCE_INSUFFICIENT", "AI account balance is insufficient");
            case 408, 504 -> new BusinessException("AI_TIMEOUT", "AI service timed out");
            case 429 -> new BusinessException("AI_RATE_LIMITED", "AI service rate limit was reached");
            default -> statusCode >= 500
                    ? new BusinessException("AI_SERVICE_UNAVAILABLE", "AI service is temporarily unavailable")
                    : new BusinessException("AI_REQUEST_FAILED", "AI service rejected the request with status " + statusCode);
        };
    }

    /** Public so callers that stream can refuse up front instead of failing mid-stream. */
    public void validateConfig() {
        if (chatGptPlanClient != null) {
            if (isBlank(aiProperties.getModel())) {
                throw new BusinessException("AI_NOT_CONFIGURED", "Select a model from the ChatGPT account catalog");
            }
            return;
        }
        if (isBlank(aiProperties.getApiKey()) || isBlank(aiProperties.getBaseUrl()) || isBlank(aiProperties.getModel())) {
            throw new BusinessException("AI_NOT_CONFIGURED", "AI_API_KEY, AI_BASE_URL and AI_MODEL must be configured");
        }
    }

    private String resolveChatCompletionsUrl() {
        String baseUrl = aiProperties.getBaseUrl().trim();
        if (baseUrl.endsWith("/chat/completions")) {
            return baseUrl;
        }
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return trimmed + "/v1/chat/completions";
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private String mockAnalysisResponse() {
        return """
                {
                  "matchScore": 86.50,
                  "strengths": [
                    {"title": "Java 后端技术栈", "detail": "你的简历体现了岗位所需的 Java、Spring Boot、MySQL、JWT 与 REST API 实践。", "chunks": [0], "category": "TECH_STACK"}
                  ],
                  "missingSkills": [
                    {"title": "高并发调优", "detail": "你的简历还没有体现高并发场景下的性能调优经验。", "chunks": [], "category": "ENGINEERING"},
                    {"title": "自动化测试与部署", "detail": "你的简历尚未展示自动化测试和生产部署的实践。", "chunks": [], "category": "ENGINEERING"}
                  ],
                  "improvementSuggestions": ["补充项目指标、API 规模和数据库设计细节", "写清你在项目中承担的具体职责"],
                  "interviewQuestions": ["请说明 JWT 鉴权流程。", "Spring Boot 如何统一处理异常？", "数据表如何实现用户数据隔离？"],
                  "summary": "你和 Java 后端及 RAG 工程岗位的匹配度较高，但还需要补充工程化和生产环境方面的经验。"
                }
                """;
    }
}
