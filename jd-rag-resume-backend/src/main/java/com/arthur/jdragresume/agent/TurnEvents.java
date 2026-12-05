package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.AgentLoop.DoneEvent;
import com.arthur.jdragresume.agent.AgentLoop.TraceEvent;
import com.arthur.jdragresume.agent.AgentLoop.TurnOptions;
import com.arthur.jdragresume.agent.tool.AgentToolContext;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

final class TurnEvents {
    private TurnEvents() {}

    static AgentEventSink tracing(AgentEventSink sink, AgentToolContext context, TurnOptions options,
                                  AtomicReference<String> summary) {
        List<TraceEvent> trace = new ArrayList<>();
        return new AgentEventSink() {
            @Override
            public void checkpoint(List<AgentMessage> messages, String value) {
                sink.checkpoint(messages, value);
            }

            @Override
            public void emit(String event, Object payload) {
                if ("step".equals(event) || "plan".equals(event)) {
                    AgentLoop.log.info("agent execution user={} event={}", context.user().getId(), event);
                    if (options.includeTrace()) trace.add(new TraceEvent(event, payload));
                }
                if ("done".equals(event)) {
                    DoneEvent done = (DoneEvent) payload;
                    payload = new DoneEvent(done.state(), done.steps(), done.transcript(), summary.get(),
                            options.includeTrace() ? List.copyOf(trace) : null, done.partialResults());
                }
                if (!"plan".equals(event) || options.includeTrace()) sink.emit(event, payload);
            }
        };
    }
}
