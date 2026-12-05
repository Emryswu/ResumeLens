package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.common.LogSafe;
import com.arthur.jdragresume.agent.tool.AgentTool;
import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.agent.tool.GetJobSearchPreferencesTool;
import com.arthur.jdragresume.agent.tool.GetResumeTool;
import com.arthur.jdragresume.agent.tool.ToolText;
import com.arthur.jdragresume.agent.tool.SubmitRecommendationsTool;
import com.arthur.jdragresume.agent.tool.ResumeEvidenceValidator;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.exception.ResourceNotFoundException;
import com.arthur.jdragresume.exception.ToolNotStartedException;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

import com.arthur.jdragresume.agent.AgentLoop.StepStartedEvent;
import com.arthur.jdragresume.agent.AgentLoop.StepEvent;
import com.arthur.jdragresume.agent.AgentLoop.PendingConfirmation;

final class ToolCallExecutor {
    private final AgentLoopServices services;

    ToolCallExecutor(AgentLoopServices services) {
        this.services = services;
    }

    /**
     * The single exit for a call refused before it ran: the result says executed=false, so JobSearchWorkflow
     * charges no attempt or page for it and the model may retry it. Never build such a result with
     * ToolEnvelope.error, which a budget counts as a call that ran.
     */
    static String rejectBeforeExecution(String tool, String code, String message) {
        return ToolEnvelope.notExecuted(tool, code, message);
    }

    void rejectBeforeExecution(AgentMessage.ToolCall call, AgentEventSink sink, List<AgentMessage> transcript,
                                       long latencyMs, String code, String message, String previewSource) {
        record(call, sink, transcript, latencyMs, rejectBeforeExecution(call.name(), code, message), false, code, previewSource);
    }

    /** A tool that ran and failed; only a caught failure fits here, never a refusal decided by the loop. */
    private static String executionFailure(String tool, ToolFailure failure) {
        return ToolEnvelope.error(tool, failure.code(), failure.message());
    }

    /**
     * A browser tool's failure counts as executed (a server-side collector may already have read pages),
     * unless the tool itself says it refused before doing anything.
     */
    void recordFailure(AgentMessage.ToolCall call, AgentEventSink sink, List<AgentMessage> transcript,
                               long latencyMs, RuntimeException ex) {
        // A failed event/checkpoint delivery is not a second result for a tool that already finished.
        if (ex instanceof AgentEventSink.ClientGoneException disconnected) throw disconnected;
        ToolFailure failure = ToolFailure.of(ex, call.name());
        if (ex instanceof ToolNotStartedException) {
            rejectBeforeExecution(call, sink, transcript, latencyMs, failure.code(), failure.message(), failure.message());
        } else {
            record(call, sink, transcript, latencyMs, executionFailure(call.name(), failure), false,
                    failure.code(), failure.message());
        }
    }

    void resolvePending(
            AgentMessage.ToolCall pending,
            boolean approved,
            List<AgentMessage> transcript,
            AgentToolContext context,
            AgentEventSink sink,
            long deadline,
            BooleanSupplier cancelled
    ) {
        if (approved) {
            execute(pending, services.registry().find(pending.name()).orElse(null), context, sink, transcript, deadline, cancelled);
        } else {
            rejectBeforeExecution(pending, sink, transcript, 0, "USER_REJECTED",
                    "用户拒绝了这次操作。除非用户再次明确要求，不要重试。", "用户拒绝执行");
        }
    }

    /** Serialized once: the tree goes into the envelope, its text feeds the size check and the preview. */
    void recordResult(AgentTool tool, AgentMessage.ToolCall call, Object result, AgentToolContext context,
            AgentEventSink sink, List<AgentMessage> transcript, long started) {
        JsonNode data = ToolEnvelope.toTree(services.objectMapper(), result);
        if (result instanceof SubmitRecommendationsTool.Result submission) {
            List<String> refusals = new ArrayList<>();
            for (JsonNode item : data.path("rejected")) {
                if (!item.path("notExecuted").asBoolean(false)) continue;
                String reason = item.path("reason").asText();
                refusals.add(reason);
                ((com.fasterxml.jackson.databind.node.ObjectNode) item).set("refusal",
                        TurnTranscript.readEnvelope(services.objectMapper(), rejectBeforeExecution(call.name(), ResumeEvidenceValidator.CODE, reason)));
            }
            if (!refusals.isEmpty() && submission.recommendations().isEmpty()
                    && refusals.size() == submission.rejected().size()) {
                String message = String.join("\n", refusals);
                rejectBeforeExecution(call, sink, transcript, services.clock().getAsLong() - started,
                        ResumeEvidenceValidator.CODE, message, message);
                return;
            }
        }
        String dataJson = data.toString();
        String content = ToolEnvelope.ok(call.name(), data, dataJson, tool.resultMaxChars(services.properties().getToolResultMaxChars()));
        record(call, sink, transcript, services.clock().getAsLong() - started, content, true, null, dataJson, tool.stepFacts(result));
        if (JobSearchWorkflow.TOOL.equals(call.name()) && context.run() != null && services.conversations() != null
                && JobSearchStopPolicy.haltReason(TurnTranscript.readEnvelope(services.objectMapper(), content)) == null) {
            JsonNode arguments = readArguments(call.arguments());
            services.conversations().updateSearchContext(context.run(), old -> old.collected(old.patch(arguments).asSearch()));
        }
    }

    /**
     * Validates and previews the write call now, so bad arguments or foreign ids go back to
     * the model as an error rather than in front of the user as something to approve.
     */
    PendingConfirmation prepareConfirmation(
            AgentMessage.ToolCall call,
            AgentTool tool,
            AgentToolContext context,
            AgentEventSink sink,
            List<AgentMessage> transcript
    ) {
        long started = services.clock().getAsLong();
        Prepared prepared = prepare(call, tool);
        if (prepared.error() != null) {
            record(call, sink, transcript, services.clock().getAsLong() - started, prepared.error(), false, prepared.errorCode(), prepared.errorMessage());
            return null;
        }
        try {
            Object preview = tool.preview(prepared.arguments(), context);
            return new PendingConfirmation(call.id(), call.name(), prepared.arguments(), preview);
        } catch (RuntimeException ex) {
            // The preview only checks the call; the tool has not run.
            ToolFailure failure = ToolFailure.of(ex, call.name());
            rejectBeforeExecution(call, sink, transcript, services.clock().getAsLong() - started,
                    failure.code(), failure.message(), failure.message());
            return null;
        }
    }

    void execute(
            AgentMessage.ToolCall call,
            AgentTool tool,
            AgentToolContext context,
            AgentEventSink sink,
            List<AgentMessage> transcript,
            long deadline,
            BooleanSupplier cancelled
    ) {
        long started = services.clock().getAsLong();
        if (tool == null) {
            String message = "未知工具 " + call.name() + "，可用工具：" + services.registry().names();
            rejectBeforeExecution(call, sink, transcript, 0, "UNKNOWN_TOOL", message, message);
            return;
        }
        Prepared prepared = prepare(call, tool);
        if (prepared.error() != null) {
            record(call, sink, transcript, 0, prepared.error(), false, prepared.errorCode(), prepared.errorMessage());
            return;
        }
        if (tool instanceof SubmitRecommendationsTool) {
            Long selected = selectedResume(transcript, context);
            if (selected != null && selected != prepared.arguments().path("resumeId").asLong()) {
                String message = "提交的 resumeId 与当前简历不一致；下一步调用 " + GetResumeTool.TOOL + "({\"resumeId\":"
                        + selected + "}) 重读当前简历原文，再使用该 resumeId 和引用重新提交。";
                rejectBeforeExecution(call, sink, transcript, 0, ResumeEvidenceValidator.CODE, message, message);
                return;
            }
        }
        // Cancellation or expiry can occur while arguments are being prepared, including on the approval path.
        services.requireActive(deadline, cancelled);
        // Only now is the tool certain to run: approval, budget, cancellation and deadline have all been checked.
        // Every step_started is followed by this call's step event, from the success or the failure branch below.
        sink.emit("step_started", new StepStartedEvent(call.id(), call.name(), call.arguments()));
        try {
            Object result = tool.execute(prepared.arguments(), context);
            recordSearchContextSideEffects(call.name(), result, context);
            recordResult(tool, call, result, context, sink, transcript, started);
        } catch (RuntimeException ex) {
            recordFailure(call, sink, transcript, services.clock().getAsLong() - started, ex);
        }
    }

    private void recordSearchContextSideEffects(String toolName, Object result, AgentToolContext context) {
        if (context.run() == null || services.conversations() == null) {
            return;
        }
        if (GetResumeTool.TOOL.equals(toolName)) {
            JsonNode data = ToolEnvelope.toTree(services.objectMapper(), result);
            if (data.path("resumeId").isIntegralNumber() && data.hasNonNull("text")) {
                long selected = data.path("resumeId").asLong();
                services.conversations().updateSearchContext(context.run(), old -> old.selectedResume(selected));
            }
        } else if (GetJobSearchPreferencesTool.TOOL.equals(toolName)) {
            services.conversations().updateSearchContext(context.run(), JobSearchContext::preferencesRead);
        }
    }

    private Long selectedResume(List<AgentMessage> transcript, AgentToolContext context) {
        Long selected = services.searchContext(context).resumeId();
        if (selected != null) {
            return selected;
        }
        // Without a persisted context, use the latest successful read from the server-held transcript.
        for (AgentMessage message : transcript.reversed()) {
            if (!AgentMessage.TOOL.equals(message.role())) {
                continue;
            }
            JsonNode result = transcript instanceof TurnUsage.Source source ? source.parsedEnvelope(message) : null;
            if (result == null) {
                result = TurnTranscript.readEnvelope(services.objectMapper(), message.content());
                if (transcript instanceof TurnUsage.Source source) {
                    source.cacheEnvelope(message, result);
                }
            }
            JsonNode data = result.path("untrusted_data");
            if (GetResumeTool.TOOL.equals(result.path("tool").asText()) && result.path("ok").asBoolean(false)
                    && data.path("resumeId").isIntegralNumber() && data.hasNonNull("text")) {
                return data.path("resumeId").asLong();
            }
        }
        return null;
    }

    JsonNode readArguments(String arguments) {
        try { return services.objectMapper().readTree(arguments); }
        catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("validated tool arguments changed", ex);
        }
    }

    Prepared prepare(AgentMessage.ToolCall call, AgentTool tool) {
        JsonNode arguments;
        try {
            arguments = services.objectMapper().readTree(call.arguments());
        } catch (Exception ex) {
            String message = "arguments 不是合法 JSON";
            return Prepared.failed(rejectBeforeExecution(call.name(), "INVALID_ARGUMENTS", message), message);
        }
        List<String> problems = tool.parameters().validate(arguments);
        if (!problems.isEmpty()) {
            String message = String.join("; ", problems);
            return Prepared.failed(rejectBeforeExecution(call.name(), "INVALID_ARGUMENTS", message), message);
        }
        return new Prepared(arguments, null, null, null);
    }

    void record(
            AgentMessage.ToolCall call,
            AgentEventSink sink,
            List<AgentMessage> transcript,
            long latencyMs,
            String content,
            boolean ok,
            String errorCode,
            String previewSource
    ) {
        record(call, sink, transcript, latencyMs, content, ok, errorCode, previewSource, null);
    }

    void record(
            AgentMessage.ToolCall call,
            AgentEventSink sink,
            List<AgentMessage> transcript,
            long latencyMs,
            String content,
            boolean ok,
            String errorCode,
            String previewSource,
            Object facts
    ) {
        transcript.add(AgentMessage.tool(call.id(), content));
        sink.emit("step", new StepEvent(
                call.id(),
                call.name(),
                call.arguments(),
                ok,
                errorCode,
                latencyMs,
                content.length(),
                Objects.requireNonNullElse(ToolText.clip(previewSource, services.properties().getResultPreviewChars()), ""),
                facts
        ));
    }

    record Prepared(JsonNode arguments, String error, String errorCode, String errorMessage) {
        static Prepared failed(String error, String message) {
            return new Prepared(null, error, "INVALID_ARGUMENTS", message);
        }
    }

    record ToolFailure(String code, String message) {
        static ToolFailure of(RuntimeException ex, String tool) {
            if (ex instanceof BusinessException business) {
                return new ToolFailure(business.getCode(), business.getMessage());
            }
            if (ex instanceof ResourceNotFoundException) {
                return new ToolFailure("NOT_FOUND", ex.getMessage() + "（id 必须来自工具结果）");
            }
            AgentLoop.log.warn("agent tool {} failed {}", tool, LogSafe.describe(ex));
            return new ToolFailure("TOOL_FAILED", "工具执行失败");
        }
    }
}
