package com.arthur.jdragresume.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What the current turn has spent of its budgets, rebuilt from the server-held transcript and
 * nothing else. A turn can pause for a confirmation or the browser and continue in a later request;
 * counting per request would hand every resume a fresh budget, so first and resumed requests alike
 * read the counts here.
 *
 * @param toolSteps            tool calls that took a step: every result except plan submissions and calls the
 *                             loop closed before stepping them ({@link #NOT_STEPPED}), plus every call still waiting
 *                             for the browser or a confirmation, which holds its step until its result replaces it
 * @param modelCalls           model replies; each one the turn continued from is an assistant message
 * @param corrections          plan protocol corrections given in this turn
 * @param correctionsSincePlan corrections since the last accepted plan, which reset the model-call budget
 * @param planAccepted         whether this turn has accepted a plan
 */
record TurnUsage(int toolSteps, int modelCalls, int corrections, int correctionsSincePlan, boolean planAccepted) {
    /**
     * Refusals the model answers by retrying the same step with other arguments: they take no tool step and do not
     * move the plan. Both sets derive from {@link PreExecutionRefusal}.
     */
    static final Set<String> RETRY_SAME_STEP = PreExecutionRefusal.RETRY_SAME_STEP;
    /** Codes of results the loop wrote before a tool step was taken. */
    static final Set<String> NOT_STEPPED = PreExecutionRefusal.NOT_STEPPED;
    /** Codes of a batch closed so the model can correct its plan protocol and try again. */
    static final Set<String> CORRECTION = Set.of("AGENT_PLAN_INVALID", "AGENT_PLAN_MISMATCH");

    static TurnUsage of(List<AgentMessage> transcript, ObjectMapper mapper) {
        return of(transcript, mapper, Set.of());
    }

    /**
     * {@code unreached} names calls of the batch being run that the loop has not come to yet; any other
     * call without a result was started and is waiting, so it already holds its step. Between requests
     * every call has been reached, so the transcript alone decides.
     */
    static TurnUsage of(List<AgentMessage> transcript, ObjectMapper mapper, Set<String> unreached) {
        if (transcript instanceof Source source) {
            return source.turnUsage(unreached);
        }
        Tracker tracker = new Tracker(mapper);
        tracker.acceptAll(transcript.subList(turnStart(transcript), transcript.size()));
        return tracker.snapshot(unreached);
    }

    interface Source {
        TurnUsage turnUsage(Set<String> unreached);

        default JsonNode parsedEnvelope(AgentMessage message) {
            return null;
        }

        default void cacheEnvelope(AgentMessage message, JsonNode envelope) {
        }
    }

    static final class Tracker {
        private final ObjectMapper mapper;
        private int toolSteps;
        private int modelCalls;
        private int corrections;
        private int correctionsSincePlan;
        private boolean planAccepted;
        private List<AgentMessage.ToolCall> batch = List.of();
        private final Set<String> open = new HashSet<>();
        private boolean corrected;

        Tracker(ObjectMapper mapper) {
            this.mapper = mapper;
        }

        void reset(List<AgentMessage> transcript) {
            toolSteps = 0;
            modelCalls = 0;
            corrections = 0;
            correctionsSincePlan = 0;
            planAccepted = false;
            batch = List.of();
            open.clear();
            corrected = false;
            acceptAll(transcript.subList(turnStart(transcript), transcript.size()));
        }

        void acceptAll(List<AgentMessage> messages) {
            for (AgentMessage message : messages) {
                accept(message, null);
            }
        }

        void accept(AgentMessage message, JsonNode parsedEnvelope) {
            if (AgentMessage.ASSISTANT.equals(message.role())) {
                // Only the last batch can still be running; ids are unique within a batch only.
                toolSteps += waiting(open, Set.of());
                modelCalls++;
                batch = message.hasToolCalls() ? message.toolCalls() : List.of();
                open.clear();
                for (AgentMessage.ToolCall call : batch) {
                    if (!AgentPlan.TOOL.equals(call.name())) open.add(call.id());
                }
                corrected = false;
                return;
            }
            if (!AgentMessage.TOOL.equals(message.role())) return;
            AgentMessage.ToolCall call = batch.stream()
                    .filter(item -> item.id().equals(message.toolCallId()))
                    .findFirst().orElse(null);
            if (call == null) return;
            open.remove(call.id());
            JsonNode result = parsedEnvelope != null ? parsedEnvelope : read(mapper, message.content());
            String code = result.path("error").path("code").asText();
            if (AgentPlan.TOOL.equals(call.name()) && result.path("planAccepted").asBoolean(false)) {
                planAccepted = true;
                correctionsSincePlan = 0;
            }
            if (CORRECTION.contains(code) && !corrected) {
                corrected = true;
                corrections++;
                correctionsSincePlan++;
            }
            if (!AgentPlan.TOOL.equals(call.name())
                    && (ToolEnvelope.executed(result) || !NOT_STEPPED.contains(code))) {
                toolSteps++;
            }
        }

        TurnUsage snapshot(Set<String> unreached) {
            return new TurnUsage(toolSteps + waiting(open, unreached), modelCalls,
                    corrections, correctionsSincePlan, planAccepted);
        }
    }

    private static int waiting(Set<String> open, Set<String> unreached) {
        return (int) open.stream().filter(id -> !unreached.contains(id)).count();
    }

    /** The current turn starts after the last user message; a resumed request never adds one. */
    static int turnStart(List<AgentMessage> transcript) {
        for (int index = transcript.size() - 1; index >= 0; index--) {
            if (AgentMessage.USER.equals(transcript.get(index).role())) return index + 1;
        }
        return 0;
    }

    private static JsonNode read(ObjectMapper mapper, String content) {
        try {
            JsonNode node = mapper.readTree(content);
            return node == null ? mapper.createObjectNode() : node;
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("invalid server tool envelope", ex);
        }
    }
}
