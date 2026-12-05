package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.common.LogSafe;
import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.function.BooleanSupplier;

import com.arthur.jdragresume.agent.AgentLoop.Outcome;
import com.arthur.jdragresume.agent.AgentLoop.State;
import com.arthur.jdragresume.agent.AgentLoop.TurnOptions;
import com.arthur.jdragresume.agent.AgentLoop.DoneEvent;

final class TurnFinisher {
    private final AgentModel model;
    private final AgentLoopServices services;
    private final AgentTurnPromptBuilder promptBuilder;
    private final RecommendationSummaryFormatter recommendationFormatter;

    TurnFinisher(AgentModel model, AgentLoopServices services, AgentTurnPromptBuilder promptBuilder,
                 RecommendationSummaryFormatter recommendationFormatter) {
        this.model = model;
        this.services = services;
        this.promptBuilder = promptBuilder;
        this.recommendationFormatter = recommendationFormatter;
    }

    Outcome finishWithoutToolCalls(
            AgentModel.Reply reply,
            PlanProgress planned,
            AgentTurnPromptBuilder.StepContext stepContext,
            AgentEventSink sink,
            List<AgentMessage> transcript,
            int steps
    ) {
        if (stepContext.requiresExpiredVerification()) {
            return fail(sink, transcript, steps, State.FAILED, "AGENT_PLAN_INCOMPLETE",
                    "仍有高相关过期岗位需要重新核实，保留已获得的结果");
        }
        if (recommendationFormatter.recommendationAttempts(transcript) > 0
                || recommendationFormatter.resumeEvidenceRejected(transcript)) {
            return finishSubmittedRecommendations(sink, transcript, steps);
        }
        if (planned.unfinished() && !stepContext.allowsEarlyCompletion()) {
            return fail(sink, transcript, steps, State.FAILED, "AGENT_PLAN_INCOMPLETE",
                    "模型未完成计划中的步骤，保留已获得的结果");
        }
        String answer = recommendationFormatter.recommendationSafeAnswer(reply.content(), transcript);
        transcript.add(AgentMessage.assistant(answer, null, reply.reasoningContent()));
        sink.emit("message", Map.of("content", answer));
        return done(sink, State.COMPLETED, transcript, steps);
    }

    boolean isRecommendationFinished(TurnTranscript transcript) {
        JsonNode result = TurnTranscript.readEnvelope(services.objectMapper(), transcript.getLast().content());
        return (result.path("ok").asBoolean(false)
                && result.path("untrusted_data").path("accepted").asBoolean(false))
                || recommendationFormatter.recommendationAttempts(transcript) >= 2
                || transcript.remainingSteps() == 0;
    }

    /** Merge per-item decisions across the initial submission and at most one correction. */
    Outcome finishSubmittedRecommendations(AgentEventSink sink, List<AgentMessage> transcript, int steps) {
        closeOutstanding(transcript, "AGENT_RECOMMENDATIONS_FINISHED");
        String message = recommendationFormatter.formatSubmitted(transcript);
        transcript.add(AgentMessage.assistant(message, null));
        sink.emit("message", Map.of("content", message));
        return done(sink, State.COMPLETED, transcript, steps);
    }

    /** One final read-only call, within the existing wall-clock deadline. It can never execute a tool. */
    Outcome finishAtLimit(AgentEventSink sink, List<AgentMessage> transcript, int steps, String system,
                                  long deadline, BooleanSupplier cancelled, TurnOptions options, AgentToolContext context) {
        String answer = AgentLoop.LIMIT_FALLBACK;
        String reasoning = null;
        closeOutstanding(transcript, "AGENT_STEP_LIMIT");
        try {
            Duration timeout = services.callTimeout(deadline, cancelled);
            steps++;
            String closingInstruction = promptBuilder.buildClosingInstruction(system, transcript, services.searchContext(context));
            AgentModel.Reply reply = ToolCallIds.uniqueAgainst(transcript, model.next(closingInstruction,
                    List.copyOf(transcript), List.of(), timeout, options.reasoningEffort()));
            services.requireActive(deadline, cancelled);
            if (reply.hasToolCalls() || !recommendationFormatter.sanitizeAnswer(reply.content()).equals(reply.content())) {
                throw new BusinessException("AGENT_FINAL_ANSWER_INVALID", "收尾回答不是有效正文");
            }
            answer = reply.content();
            reasoning = reply.reasoningContent();
        } catch (AgentEventSink.ClientGoneException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            AgentLoop.log.warn("agent closing answer failed {}", LogSafe.describe(ex));
        }
        if (recommendationFormatter.recommendationAttempts(transcript) > 0) {
            return finishSubmittedRecommendations(sink, transcript, steps);
        }
        answer = recommendationFormatter.recommendationSafeAnswer(answer, transcript);
        sink.emit("error", Map.of("code", "AGENT_STEP_LIMIT", "message", "本轮查询已达到步骤上限，已根据已有结果收尾"));
        transcript.add(AgentMessage.assistant(answer, null, reasoning));
        sink.emit("message", Map.of("content", answer));
        return done(sink, State.STEP_LIMIT, transcript, steps);
    }

    static Outcome fail(AgentEventSink sink, List<AgentMessage> transcript, int steps, State state, String code, String message) {
        // A budget can expire mid-batch. Pair every outstanding call before returning a reusable transcript.
        closeOutstanding(transcript, code);
        sink.emit("error", Map.of("code", code, "message", message));
        String answer = message;
        transcript.add(AgentMessage.assistant(answer, null));
        sink.emit("message", Map.of("content", answer));
        return done(sink, state, transcript, steps);
    }

    private static void closeOutstanding(List<AgentMessage> transcript, String code) {
        outstandingCalls(transcript).values().forEach(call -> transcript.add(AgentMessage.tool(call.id(),
                ToolCallExecutor.rejectBeforeExecution(call.name(), code, "本轮停止，未执行此操作"))));
    }

    /** A new message may only follow a fully paired tool round; ids may repeat in later rounds. */
    static Map<String, AgentMessage.ToolCall> outstandingCalls(List<AgentMessage> transcript) {
        Map<String, AgentMessage.ToolCall> open = new LinkedHashMap<>();
        for (var missing : ToolCallPairs.unpaired(transcript)) {
            if (missing.insertBefore() != transcript.size()) {
                throw new IllegalStateException("message follows unanswered tool calls");
            }
            open.put(missing.call().id(), missing.call());
        }
        return open;
    }

    static Outcome cancelled(List<AgentMessage> transcript, int steps) {
        // The sink may have lost its run lease. Close the returned snapshot without checkpointing through it.
        List<AgentMessage> closed = new ArrayList<>(transcript);
        closeOutstanding(closed, "AGENT_CANCELLED");
        return new Outcome(State.CANCELLED, closed, steps);
    }

    static Outcome done(AgentEventSink sink, State state, List<AgentMessage> transcript, int steps) {
        Outcome outcome = new Outcome(state, transcript, steps);
        List<AgentMessage> partial = state == State.COMPLETED || state == State.AWAITING_CONFIRMATION
                || state == State.AWAITING_BROWSER ? List.of()
                : RecommendationSummaryFormatter.currentResults(transcript);
        sink.emit("done", new DoneEvent(state, steps, List.copyOf(transcript), null, null, partial));
        return outcome;
    }
}
