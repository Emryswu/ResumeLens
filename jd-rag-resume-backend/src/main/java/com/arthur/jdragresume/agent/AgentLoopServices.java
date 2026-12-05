package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.agent.tool.AgentToolRegistry;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.service.ExtensionCollectTicketService;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

record AgentLoopServices(
        AgentToolRegistry registry,
        ObjectMapper objectMapper,
        AgentProperties properties,
        LongSupplier clock,
        BrowserTaskRegistry browserTasks,
        ConversationStore conversations,
        JobSearchProfile profile,
        VerifyPriority verifyPriority,
        ExtensionCollectTicketService collectTickets
) {
    AgentLoopServices {
        Objects.requireNonNull(profile);
        Objects.requireNonNull(collectTickets);
    }

    JobSearchContext searchContext(AgentToolContext context) {
        return conversations == null || context.run() == null
                ? JobSearchContext.empty() : conversations.searchContext(context.run());
    }

    long nowMillis() {
        return clock.getAsLong();
    }

    Duration callTimeout(long deadline, BooleanSupplier cancelled) {
        requireActive(deadline, cancelled);
        return Duration.ofMillis(Math.min(deadline - clock.getAsLong(), properties.getModelCallTimeoutSeconds() * 1000));
    }

    void requireActive(long deadline, BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new AgentEventSink.ClientGoneException(null);
        }
        if (clock.getAsLong() >= deadline) {
            throw new BusinessException("AGENT_TIMEOUT", "本轮处理超时，请把问题拆小一些再试");
        }
    }
}
