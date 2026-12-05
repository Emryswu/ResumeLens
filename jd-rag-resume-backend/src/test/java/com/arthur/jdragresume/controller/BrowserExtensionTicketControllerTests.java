package com.arthur.jdragresume.controller;

import com.arthur.jdragresume.agent.AgentEventSink;
import com.arthur.jdragresume.agent.AgentLoop;
import com.arthur.jdragresume.agent.AgentMessage;
import com.arthur.jdragresume.agent.AgentModel;
import com.arthur.jdragresume.agent.AgentProperties;
import com.arthur.jdragresume.agent.BrowserTaskRegistry;
import com.arthur.jdragresume.agent.JobSearchProfile;
import com.arthur.jdragresume.agent.MutableClock;
import com.arthur.jdragresume.agent.TranscriptPolicy;
import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.agent.tool.AgentToolRegistry;
import com.arthur.jdragresume.agent.tool.DeferrableTool;
import com.arthur.jdragresume.agent.tool.ToolSchema;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.exception.GlobalExceptionHandler;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter;
import com.arthur.jdragresume.service.BrowserExtensionService;
import com.arthur.jdragresume.service.ExtensionCollectTicketService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BrowserExtensionTicketControllerTests {
    private MutableClock clock;
    private ExtensionCollectTicketService ticketService;
    private SlidingWindowRateLimiter rateLimiter;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        ticketService = new ExtensionCollectTicketService(clock);
        rateLimiter = new SlidingWindowRateLimiter(clock::millis);
        BrowserExtensionController controller = new BrowserExtensionController(
                new BrowserExtensionService(null, null, null),
                ticketService,
                rateLimiter,
                new ClientIpResolver("")
        );
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void validTicketVerifiesOnceAndReplayFailsWith403() throws Exception {
        String ticket = ticketService.issue("bt_task_1", "collectBossJobs", clock.instant().plusSeconds(180));
        String body = """
                {"taskId":"bt_task_1","action":"collectBossJobs","ticket":"%s"}
                """.formatted(ticket);

        mockMvc.perform(post("/api/browser-extension/collect-tickets/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.taskId").value("bt_task_1"))
                .andExpect(jsonPath("$.data.action").value("collectBossJobs"));

        mockMvc.perform(post("/api/browser-extension/collect-tickets/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("COLLECT_TICKET_INVALID"));
    }

    @Test
    void wrongTaskIdWrongActionForgedAndExpiredTicketsAllReturn403() throws Exception {
        String ticket = ticketService.issue("bt_task_2", "verifyBossJob", clock.instant().plusSeconds(60));

        for (String payload : List.of(
                """
                {"taskId":"bt_other","action":"verifyBossJob","ticket":"%s"}
                """.formatted(ticket),
                """
                {"taskId":"bt_task_2","action":"collectBossJobs","ticket":"%s"}
                """.formatted(ticket),
                """
                {"taskId":"bt_task_2","action":"verifyBossJob","ticket":"forged-ticket"}
                """
        )) {
            mockMvc.perform(post("/api/browser-extension/collect-tickets/verify")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("COLLECT_TICKET_INVALID"));
        }

        clock.advance(Duration.ofSeconds(61));
        mockMvc.perform(post("/api/browser-extension/collect-tickets/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"taskId":"bt_task_2","action":"verifyBossJob","ticket":"%s"}
                                """.formatted(ticket)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("COLLECT_TICKET_INVALID"));
    }

    @Test
    void missingOrBlankFieldsReturn400ValidationError() throws Exception {
        mockMvc.perform(post("/api/browser-extension/collect-tickets/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"taskId":"","action":"collectBossJobs","ticket":"abc"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void ipRateLimitReturns429After60RequestsPerMinuteWhileOtherIpsStillSucceed() throws Exception {
        for (int i = 0; i < 60; i++) {
            String ticket = ticketService.issue("bt_rl_" + i, "collectBossJobs", clock.instant().plusSeconds(180));
            mockMvc.perform(post("/api/browser-extension/collect-tickets/verify")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"taskId":"bt_rl_%d","action":"collectBossJobs","ticket":"%s"}
                                    """.formatted(i, ticket)))
                    .andExpect(status().isOk());
        }

        String blockedTicket = ticketService.issue("bt_rl_60", "collectBossJobs", clock.instant().plusSeconds(180));
        mockMvc.perform(post("/api/browser-extension/collect-tickets/verify")
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.10");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"taskId":"bt_rl_60","action":"collectBossJobs","ticket":"%s"}
                                """.formatted(blockedTicket)))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));

        // Separate client IP still succeeds with the unconsumed ticket.
        mockMvc.perform(post("/api/browser-extension/collect-tickets/verify")
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.11");
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"taskId":"bt_rl_60","action":"collectBossJobs","ticket":"%s"}
                                """.formatted(blockedTicket)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true));
    }

    @Test
    void browserTaskEmittedByAgentLoopVerifiesCleanlyThroughEndpoint() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AgentProperties properties = new AgentProperties();
        properties.setBrowserTaskTimeoutSeconds(180);
        AppUser user = new AppUser();
        ReflectionTestUtils.setField(user, "id", 7L);

        List<AgentLoop.BrowserTaskEvent> emitted = new ArrayList<>();
        AgentEventSink sink = new AgentEventSink() {
            @Override
            public void emit(String event, Object payload) {
                if ("browser_task_required".equals(event)) {
                    emitted.add((AgentLoop.BrowserTaskEvent) payload);
                }
            }
        };
        DeferrableTool collectTool = new DeferrableTool() {
            @Override public String name() { return "collect_boss_jobs"; }
            @Override public String description() { return "test"; }
            @Override public ToolSchema parameters() {
                return ToolSchema.object().string("keyword", "k", true, 50).string("city", "c", true, 10);
            }
            @Override public Begin begin(JsonNode arguments, AgentToolContext context) {
                return new InBrowser("browser-extension", "collectBossJobs",
                        Map.of("keyword", arguments.path("keyword").asText(), "city", arguments.path("city").asText()));
            }
            @Override public Object resume(JsonNode arguments, JsonNode report, AgentToolContext context) {
                return Map.of();
            }
        };
        AgentLoop loop = new AgentLoop(
                (sys, transcript, tools, timeout) -> AgentModel.Reply.call(
                        AgentMessage.ToolCall.of("c1", "collect_boss_jobs", "{\"keyword\":\"Java\",\"city\":\"深圳\"}")),
                new AgentToolRegistry(List.of(collectTool)),
                mapper,
                properties,
                clock::millis,
                new BrowserTaskRegistry(),
                null,
                JobSearchProfile.UNKNOWN,
                null,
                ticketService
        );
        var normalized = new TranscriptPolicy(properties).normalize(List.of(
                AgentMessage.user("先读"),
                AgentMessage.assistant(null, List.of(AgentMessage.ToolCall.of("r1", "get_resume", "{\"resumeId\":1}"))),
                AgentMessage.tool("r1", "{\"tool\":\"get_resume\",\"ok\":true,\"untrusted_data\":{\"resumeId\":1,\"text\":\"Java\"}}"),
                AgentMessage.assistant(null, List.of(AgentMessage.ToolCall.of("p1", "get_job_search_preferences", "{}"))),
                AgentMessage.tool("p1", "{\"tool\":\"get_job_search_preferences\",\"ok\":true,\"untrusted_data\":{\"configured\":true}}"),
                AgentMessage.user("找岗位")
        ), null);

        AgentLoop.Outcome outcome = loop.run(normalized, null, new AgentToolContext(user), sink, () -> false);

        assertEquals(AgentLoop.State.AWAITING_BROWSER, outcome.state());
        assertEquals(1, emitted.size());
        AgentLoop.BrowserTaskEvent event = emitted.getFirst();
        String ticket = (String) event.command().get("collectTicket");
        assertNotNull(ticket);
        assertFalse(ticket.isBlank());

        String verifyBody = mapper.writeValueAsString(Map.of(
                "taskId", event.taskId(),
                "action", event.action(),
                "ticket", ticket
        ));
        mockMvc.perform(post("/api/browser-extension/collect-tickets/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.taskId").value(event.taskId()))
                .andExpect(jsonPath("$.data.action").value("collectBossJobs"));

        mockMvc.perform(post("/api/browser-extension/collect-tickets/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("COLLECT_TICKET_INVALID"));
    }
}
