package com.arthur.jdragresume.agent;

import com.arthur.jdragresume.agent.tool.AgentToolRegistry;
import com.arthur.jdragresume.ai.AiClient;
import com.arthur.jdragresume.ai.AiProperties;
import com.arthur.jdragresume.service.ExtensionCollectTicketService;
import com.arthur.jdragresume.service.JobSearchPreferencesService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.task.DelegatingSecurityContextAsyncTaskExecutor;

@Configuration
public class AgentConfig {
    private volatile BoundedVirtualThreadTaskExecutor virtualTaskExecutor;

    /** The registry's names bound the tool tag; a name the model invents is folded into one value. */
    @Bean
    public AgentMetrics agentMetrics(MeterRegistry registry, AgentToolRegistry tools) {
        return new AgentMetrics(registry, tools.names());
    }

    /** The scripted and the real model are metered alike, so a mock deployment shows the same meters. */
    @Bean
    public AgentModel agentModel(AiProperties aiProperties, AiClient aiClient, ObjectMapper objectMapper, AgentMetrics metrics) {
        return metrics.model(aiProperties.isMockEnabled()
                ? new ScriptedAgentModel(objectMapper)
                : new OpenAiCompatibleAgentModel(aiClient));
    }

    @Bean
    public TranscriptPolicy transcriptPolicy(AgentProperties properties) {
        return new TranscriptPolicy(properties);
    }

    @Bean
    public BrowserTaskRegistry browserTaskRegistry(ConversationStore store) {
        return new BrowserTaskRegistry(store);
    }

    @Bean
    public AgentLoop agentLoop(
            AgentModel agentModel,
            AgentToolRegistry registry,
            ObjectMapper objectMapper,
            AgentProperties properties,
            BrowserTaskRegistry browserTaskRegistry,
            ConversationStore conversations,
            JobSearchProfile jobSearchProfile,
            VerifyPriority verifyPriority,
            ExtensionCollectTicketService extensionCollectTicketService
    ) {
        return new AgentLoop(agentModel, registry, objectMapper, properties, System::currentTimeMillis, browserTaskRegistry,
                conversations, jobSearchProfile, verifyPriority, extensionCollectTicketService);
    }

    /** Hard conditions come from what the user saved on the preferences page, looked up fresh for every check. */
    @Bean
    public JobSearchProfile jobSearchProfile(JobSearchPreferencesService preferences) {
        return userId -> userId == null ? null : preferences.forUser(userId).currentlyStudent();
    }

    /** Small and bounded: each turn holds a thread for up to the turn budget while waiting on the model. */
    @Bean(name = "agentThreadPool")
    public ThreadPoolTaskExecutor agentThreadPool() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(8);
        executor.setThreadNamePrefix("agent-");
        executor.initialize();
        return executor;
    }

    /**
     * Every service resolves the user from SecurityContextHolder, a ThreadLocal that a pool
     * or virtual thread does not have. The wrapper captures the submitting request's context object
     * at execute() time and installs it around the task; the request thread later clearing its
     * own ThreadLocal does not touch the captured object.
     */
    @Bean(name = "agentTaskExecutor")
    public TaskExecutor agentTaskExecutor(
            AgentProperties properties,
            @Qualifier("agentThreadPool") ThreadPoolTaskExecutor agentThreadPool
    ) {
        if (properties.isVirtualThreadsEnabled()) {
            BoundedVirtualThreadTaskExecutor virtualExecutor = new BoundedVirtualThreadTaskExecutor(
                    "agent-vt-",
                    properties.getMaxConcurrentTurns(),
                    properties.getMaxQueuedTurns()
            );
            this.virtualTaskExecutor = virtualExecutor;
            return new DelegatingSecurityContextAsyncTaskExecutor(virtualExecutor);
        }
        return agentTaskExecutor(agentThreadPool);
    }

    /** Preserved overload for unit tests and direct platform-pool wiring. */
    public TaskExecutor agentTaskExecutor(ThreadPoolTaskExecutor agentThreadPool) {
        return new DelegatingSecurityContextAsyncTaskExecutor(agentThreadPool);
    }

    @PreDestroy
    public void shutdownVirtualExecutor() {
        BoundedVirtualThreadTaskExecutor executor = this.virtualTaskExecutor;
        if (executor != null) {
            executor.destroy();
        }
    }
}
