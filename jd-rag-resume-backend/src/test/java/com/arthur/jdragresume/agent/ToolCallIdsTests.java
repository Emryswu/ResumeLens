package com.arthur.jdragresume.agent;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ToolCallIdsTests {
    private static AgentMessage.ToolCall call(String id) {
        return AgentMessage.ToolCall.of(id, "verify_boss_job", "{}");
    }

    private static List<String> ids(AgentModel.Reply reply) {
        return reply.toolCalls().stream().map(AgentMessage.ToolCall::id).toList();
    }

    @Test void aFreshReplyIsLeftAlone() {
        var reply = AgentModel.Reply.call(call("call_0"), call("call_1"));
        assertSame(reply, ToolCallIds.uniqueAgainst(List.of(AgentMessage.user("hi")), reply));
    }

    @Test void anIdAlreadyInTheTranscriptGetsASuffix() {
        var transcript = List.of(AgentMessage.user("hi"),
                AgentMessage.assistant(null, List.of(call("call_0")), null),
                AgentMessage.tool("call_0", "{}"));
        var reply = ToolCallIds.uniqueAgainst(transcript, AgentModel.Reply.call(call("call_0"), call("call_1")));
        assertEquals(List.of("call_0_2", "call_1"), ids(reply));
    }

    @Test void duplicatesInsideOneReplyAndBlankIdsAreSeparated() {
        var reply = ToolCallIds.uniqueAgainst(List.of(), AgentModel.Reply.call(call("a"), call("a"), call(" ")));
        assertEquals(List.of("a", "a_2", "call"), ids(reply));
    }

    @Test void aRewrittenIdNeverExceedsTheProviderLimit() {
        String longId = "x".repeat(AgentMessage.MAX_TOOL_CALL_ID_CHARS);
        var transcript = List.of(AgentMessage.assistant(null, List.of(call(longId)), null));
        var reply = ToolCallIds.uniqueAgainst(transcript, AgentModel.Reply.call(call(longId)));
        assertEquals(AgentMessage.MAX_TOOL_CALL_ID_CHARS, ids(reply).getFirst().length());
        assertNotEquals(longId, ids(reply).getFirst());
    }

    /** Every reply must pass through ToolCallIds before AgentLoop reads or stores its calls. */
    @Test void everyModelCallInAgentLoopGoesThroughToolCallIds() throws Exception {
        String source = Files.readString(Path.of("src/main/java/com/arthur/jdragresume/agent/AgentLoop.java"));
        long calls = Pattern.compile("\\bmodel\\.next\\(").matcher(source).results().count();
        long wrapped = Pattern.compile("ToolCallIds\\.uniqueAgainst\\(transcript,\\s*model\\.next\\(")
                .matcher(source).results().count();
        assertTrue(calls > 0);
        assertEquals(calls, wrapped, "wrap every model.next(...) in ToolCallIds.uniqueAgainst(transcript, ...)");
    }
}
