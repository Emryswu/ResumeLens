package com.arthur.jdragresume.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class TurnTranscriptTests {
    @Test
    void resumingAPartialBatchReusesTheCheckpointedBudgetAndCannotStartANewTurn() {
        AgentProperties properties = new AgentProperties();
        properties.setMaxPlanningSteps(3);
        ObjectMapper mapper = new ObjectMapper();
        List<List<AgentMessage>> checkpoints = new ArrayList<>();
        AgentEventSink sink = new AgentEventSink() {
            @Override public void emit(String event, Object payload) {}
            @Override public void checkpoint(List<AgentMessage> messages, String summary) {
                assertEquals("summary", summary);
                checkpoints.add(messages);
            }
        };
        var summary = new AtomicReference<>("summary");
        var transcript = new TurnTranscript(List.of(AgentMessage.user("运行")), sink, summary, mapper, properties);
        var first = AgentMessage.ToolCall.of("first", "read", "{}");
        var paused = AgentMessage.ToolCall.of("pending", "verify", "{}");
        transcript.add(AgentMessage.assistant(null, List.of(first, paused)));
        transcript.reach(first.id());
        transcript.add(AgentMessage.tool(first.id(), "{\"ok\":true}"));
        assertEquals("{\"ok\":true,\"remainingSteps\":2}", checkpoints.getLast().getLast().content());

        transcript.reach(paused.id());
        var resumed = new TurnTranscript(checkpoints.getLast(), sink, summary, mapper, properties);
        assertEquals(1, resumed.remainingSteps());
        assertEquals(transcript.usage(), resumed.usage());
        assertThrows(IllegalStateException.class, () -> resumed.add(AgentMessage.user("重开")));
        assertEquals(2, checkpoints.size());
        assertEquals(2, checkpoints.getFirst().size());
    }
}
