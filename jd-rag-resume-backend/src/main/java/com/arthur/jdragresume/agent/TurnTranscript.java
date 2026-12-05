package com.arthur.jdragresume.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/** Stamps each tool result with the turn's remaining steps, counted incrementally from the transcript. */
final class TurnTranscript extends ArrayList<AgentMessage> implements TurnUsage.Source {
    /** Calls of the batch being run that the loop has not come to yet; never meaningful across requests. */
    private final Set<String> unreached = new HashSet<>();
    private final AgentEventSink sink;
    private final AtomicReference<String> summary;
    private final TurnUsage.Tracker usageTracker;
    private final ObjectMapper objectMapper;
    private final AgentProperties properties;
    private final Map<AgentMessage, JsonNode> parsedEnvelopes = new IdentityHashMap<>();

    TurnTranscript(List<AgentMessage> messages, AgentEventSink sink, AtomicReference<String> summary,
                   ObjectMapper objectMapper, AgentProperties properties) {
        super(messages);
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.usageTracker = new TurnUsage.Tracker(objectMapper);
        this.sink = sink;
        this.summary = summary;
        usageTracker.reset(this);
    }

    @Override
    public TurnUsage turnUsage(Set<String> unreachedCalls) {
        return usageTracker.snapshot(unreachedCalls);
    }

    @Override
    public JsonNode parsedEnvelope(AgentMessage message) {
        return parsedEnvelopes.get(message);
    }

    @Override
    public void cacheEnvelope(AgentMessage message, JsonNode envelope) {
        if (message != null && envelope != null) {
            parsedEnvelopes.put(message, envelope);
        }
    }

    int remainingSteps() { return Math.max(0, properties.getMaxPlanningSteps() - usage().toolSteps()); }

    void reach(String callId) { unreached.remove(callId); }

    @Override
    public boolean add(AgentMessage message) {
        // The turn's question arrives with the request; a resumed request must not start a new turn.
        if (AgentMessage.USER.equals(message.role())) throw new IllegalStateException("a turn never writes user messages");
        if (message.hasToolCalls()) {
            unreached.clear();
            message.toolCalls().forEach(call -> unreached.add(call.id()));
        }
        if (AgentMessage.TOOL.equals(message.role())) {
            // Counted after applying this result, so it shows the step it took itself.
            var envelope = (ObjectNode) readEnvelope(objectMapper, message.content());
            usageTracker.accept(message, envelope);
            envelope.put("remainingSteps", remainingSteps());
            AgentMessage stored = message.withContent(envelope.toString());
            parsedEnvelopes.put(stored, envelope);
            boolean added = super.add(stored);
            sink.checkpoint(List.copyOf(this), summary.get());
            return added;
        }
        usageTracker.accept(message, null);
        boolean added = super.add(message);
        sink.checkpoint(List.copyOf(this), summary.get());
        return added;
    }

    @Override
    public boolean addAll(int index, Collection<? extends AgentMessage> messages) {
        boolean changed = super.addAll(index, messages);
        if (changed) {
            usageTracker.reset(this);
        }
        return changed;
    }

    /** The only source of the turn's spent budgets, for first and resumed requests alike. */
    TurnUsage usage() {
        return TurnUsage.of(this, objectMapper, unreached);
    }

    static JsonNode readEnvelope(ObjectMapper objectMapper, String content) {
        try {
            return objectMapper.readTree(content);
        } catch (Exception ex) {
            throw new IllegalStateException("invalid server tool envelope", ex);
        }
    }
}
