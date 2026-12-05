package com.arthur.jdragresume.controller;

import com.arthur.jdragresume.collect.BossPageBudgetConfig;
import com.arthur.jdragresume.exception.GlobalExceptionHandler;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.arthur.jdragresume.security.JwtAuthenticationFilter;
import com.arthur.jdragresume.security.JwtService;
import com.arthur.jdragresume.security.SecurityConfig;
import com.arthur.jdragresume.security.SecurityProblemSupport;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter;
import com.arthur.jdragresume.service.BrowserExtensionService;
import com.arthur.jdragresume.service.ExtensionCollectTicketService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.lang.reflect.Proxy;
import java.time.Clock;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = BrowserExtensionController.class)
@Import({
        SecurityConfig.class,
        JwtAuthenticationFilter.class,
        SecurityProblemSupport.class,
        JwtService.class,
        BossPageBudgetConfig.class,
        GlobalExceptionHandler.class,
        ClientIpResolver.class,
        ExtensionCollectTicketService.class,
        SlidingWindowRateLimiter.class,
        BrowserExtensionTicketSecurityTests.Fakes.class
})
@TestPropertySource(properties = {
        "app.jwt.secret=test-secret-for-browser-extension-ticket-0123456789",
        "app.security.trusted-origins=http://localhost:3000"
})
class BrowserExtensionTicketSecurityTests {
    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ExtensionCollectTicketService ticketService;

    @Autowired
    private Clock clock;

    @Test
    void unauthenticatedExtensionVerifyEndpointIsPermittedEvenWithExtensionOriginHeaders() throws Exception {
        String ticket = ticketService.issue("bt_sec_1", "verifyBossJob", clock.instant().plusSeconds(120));

        mockMvc.perform(post("/api/browser-extension/collect-tickets/verify")
                        .header("Origin", "chrome-extension://abcdefghijklmnop")
                        .header("Sec-Fetch-Site", "cross-site")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"taskId":"bt_sec_1","action":"verifyBossJob","ticket":"%s"}
                                """.formatted(ticket)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.valid").value(true));
    }

    @Test
    void existingBrowserExtensionAnalyzeEndpointStillRequiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/browser-extension/analyze")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @TestConfiguration
    static class Fakes {
        @Bean
        AppUserRepository appUserRepository() {
            return (AppUserRepository) Proxy.newProxyInstance(
                    AppUserRepository.class.getClassLoader(),
                    new Class<?>[]{AppUserRepository.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "toString" -> "FakeAppUserRepository";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }

        @Bean
        BrowserExtensionService browserExtensionService() {
            return new BrowserExtensionService(null, null, null);
        }
    }
}
