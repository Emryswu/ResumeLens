package com.arthur.jdragresume.agent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Makes every tool call id unique across the whole transcript.
 *
 * <p>Providers only promise ids unique within one reply and may restart at {@code call_0} each
 * time. Budgets, plan progress and reservations all key on the id across replies, so a reused id
 * would merge two calls into one. Every model reply goes through {@link #uniqueAgainst} before
 * anything reads its calls; the provider sees the rewritten ids on both the call and its result.
 */
final class ToolCallIds {
    private ToolCallIds() { }

    static AgentModel.Reply uniqueAgainst(List<AgentMessage> transcript, AgentModel.Reply reply) {
        if (!reply.hasToolCalls()) return reply;
        Set<String> taken = new HashSet<>();
        for (AgentMessage message : transcript) {
            if (message.hasToolCalls()) message.toolCalls().forEach(call -> taken.add(call.id()));
            if (message.toolCallId() != null) taken.add(message.toolCallId());
        }
        List<AgentMessage.ToolCall> calls = new ArrayList<>(reply.toolCalls().size());
        boolean changed = false;
        for (AgentMessage.ToolCall call : reply.toolCalls()) {
            String id = call.id() == null || call.id().isBlank() ? "call" : call.id();
            if (!taken.add(id)) id = fresh(id, taken);
            if (!id.equals(call.id())) {
                changed = true;
                call = new AgentMessage.ToolCall(id, call.type(), call.function());
            }
            calls.add(call);
        }
        return changed ? new AgentModel.Reply(reply.content(), calls, reply.reasoningContent()) : reply;
    }

    private static String fresh(String base, Set<String> taken) {
        for (int n = 2; ; n++) {
            String suffix = "_" + n;
            String head = base.length() + suffix.length() > AgentMessage.MAX_TOOL_CALL_ID_CHARS
                    ? base.substring(0, AgentMessage.MAX_TOOL_CALL_ID_CHARS - suffix.length())
                    : base;
            String candidate = head + suffix;
            if (taken.add(candidate)) return candidate;
        }
    }
}
