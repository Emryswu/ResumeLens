package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.tool.AgentTool;
import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.agent.tool.AgentToolRegistry;
import com.arthur.jdragresume.agent.tool.DeferrableTool;
import com.arthur.jdragresume.agent.tool.ToolSchema;
import com.arthur.jdragresume.entity.AppUser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@code TurnTranscript} maintains turn usage incrementally without O(n^2) JSON reparsing
 * across multi-step turns.
 */
class TurnTranscriptUsageTests {

    @Test
    void multiStepTurnParsesEachToolEnvelopeOnceWithoutQuadraticReparsing() {
        int steps = 12;
        AtomicInteger envelopeParses = new AtomicInteger();
        ObjectMapper countingMapper = new ObjectMapper() {
            @Override
            public JsonNode readTree(String content) throws JsonProcessingException {
                if (content != null && content.contains("\"untrusted_data\"")) {
                    envelopeParses.incrementAndGet();
                }
                return super.readTree(content);
            }
        };

        AgentTool ping = pingTool();
        AgentProperties properties = new AgentProperties();
        properties.setMaxSteps(steps + 4);
        properties.setMaxPlanningSteps(steps + 4);

        AtomicInteger turnIndex = new AtomicInteger();
        AgentModel model = (system, transcript, tools, timeout) -> {
            int i = turnIndex.getAndIncrement();
            if (i < steps) {
                return AgentModel.Reply.call(AgentMessage.ToolCall.of("c" + i, "ping", "{\"n\":" + (i + 1) + "}"));
            }
            return AgentModel.Reply.answer("done");
        };

        AppUser user = new AppUser();
        ReflectionTestUtils.setField(user, "id", 1L);
        var normalized = new TranscriptPolicy(properties).normalize(List.of(AgentMessage.user("跑十二步")), null);
        AgentLoop loop = new AgentLoop(model, new AgentToolRegistry(List.of(ping)), countingMapper, properties,
                System::currentTimeMillis);
        AgentLoopTests.RecordingSink sink = new AgentLoopTests.RecordingSink();

        AgentLoop.Outcome outcome = loop.run(normalized, null, new AgentToolContext(user), sink, () -> false);

        assertEquals(AgentLoop.State.COMPLETED, outcome.state());
        assertEquals(steps, TurnUsage.of(List.copyOf(outcome.transcript()), new ObjectMapper()).toolSteps());
        // Only TurnTranscript.add parses each newly added tool envelope once to stamp remainingSteps.
        assertEquals(steps, envelopeParses.get(),
                "expected exactly one envelope parse per added tool message, got " + envelopeParses.get());
    }

    @Test
    void incrementalUsageMatchesFullTranscriptScanAcrossPlanCorrectionAndRefusal() {
        AgentTool ping = pingTool();
        DeferrableTool browser = new DeferrableTool() {
            @Override public String name() { return "browser_action"; }
            @Override public String description() { return "browser"; }
            @Override public ToolSchema parameters() { return ToolSchema.object(); }
            @Override public Begin begin(JsonNode arguments, AgentToolContext context) {
                return new InBrowser("browser-extension", "collectBossJobs", new java.util.LinkedHashMap<>());
            }
            @Override public Object resume(JsonNode arguments, JsonNode report, AgentToolContext context) {
                return Map.of("ok", true);
            }
        };

        AgentProperties properties = new AgentProperties();
        properties.setMaxSteps(10);
        properties.setMaxPlanningSteps(10);

        AtomicInteger turnIndex = new AtomicInteger();
        AgentModel model = (system, transcript, tools, timeout) -> {
            int i = turnIndex.getAndIncrement();
            if (i == 0) {
                return AgentModel.Reply.call(AgentMessage.ToolCall.of("plan", AgentPlan.TOOL,
                        "{\"steps\":[{\"tool\":\"ping\",\"purpose\":\"step 1\"},"
                                + "{\"tool\":\"ping\",\"purpose\":\"step 2\"},"
                                + "{\"tool\":\"browser_action\",\"purpose\":\"step 3\"},"
                                + "{\"tool\":\"browser_action\",\"purpose\":\"step 4\"}]}"));
            }
            if (i == 1) {
                return AgentModel.Reply.call(AgentMessage.ToolCall.of("mismatch", "unknown_tool", "{}"));
            }
            if (i == 2) {
                return AgentModel.Reply.call(
                        AgentMessage.ToolCall.of("s1", "ping", "{\"n\":1}"),
                        AgentMessage.ToolCall.of("s2", "ping", "{\"n\":2}"));
            }
            if (i == 3) {
                return AgentModel.Reply.call(
                        AgentMessage.ToolCall.of("b1", "browser_action", "{}"),
                        AgentMessage.ToolCall.of("b2", "browser_action", "{}"));
            }
            return AgentModel.Reply.answer("done");
        };

        AppUser user = new AppUser();
        ReflectionTestUtils.setField(user, "id", 1L);
        var normalized = new TranscriptPolicy(properties).normalize(List.of(AgentMessage.user("执行计划")), null);
        AgentLoop loop = new AgentLoop(model, new AgentToolRegistry(List.of(ping, browser)), new ObjectMapper(),
                properties, System::currentTimeMillis);
        AgentLoopTests.RecordingSink sink = new AgentLoopTests.RecordingSink();

        AgentLoop.Outcome outcome = loop.run(normalized, null, new AgentToolContext(user), sink, () -> false);

        assertEquals(AgentLoop.State.AWAITING_BROWSER, outcome.state());
        TurnUsage fullScan = TurnUsage.of(List.copyOf(outcome.transcript()), new ObjectMapper());
        // 2 ping steps + 1 waiting browser_action (b1); refused b2 does not hold a step.
        assertEquals(3, fullScan.toolSteps());
        assertEquals(1, fullScan.corrections());
        assertEquals(1, fullScan.correctionsSincePlan());
        assertTrue(fullScan.planAccepted());
    }

    private static AgentTool pingTool() {
        return new AgentTool() {
            @Override public String name() { return "ping"; }
            @Override public String description() { return "ping"; }
            @Override public ToolSchema parameters() {
                return ToolSchema.object().integer("n", "n", true, 1, 100);
            }
            @Override public Object execute(JsonNode arguments, AgentToolContext context) {
                return Map.of("n", arguments.get("n").asInt());
            }
        };
    }
}
