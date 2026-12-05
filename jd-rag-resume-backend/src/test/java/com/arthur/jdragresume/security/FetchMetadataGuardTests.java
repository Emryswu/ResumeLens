package com.arthur.jdragresume.security;

import com.arthur.jdragresume.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FetchMetadataGuardTests {
    private final FetchMetadataGuard guard = new FetchMetadataGuard(
            List.of("http://localhost:3000"),
            new ObjectMapper().registerModule(new JavaTimeModule()));

    @Test
    void fetchMetadataDecidesWhenPresentRegardlessOfOrigin() {
        assertDoesNotThrow(() -> guard.requireSameOrigin("same-origin", "https://evil.example.com"));
        assertDoesNotThrow(() -> guard.requireSameOrigin("none", null));
        assertThrows(BusinessException.class, () -> guard.requireSameOrigin("same-site", "http://localhost:3000"));
        assertThrows(BusinessException.class, () -> guard.requireSameOrigin("cross-site", null));
    }

    @Test
    void withoutFetchMetadataTheFullOriginMustBeTrusted() {
        assertDoesNotThrow(() -> guard.requireSameOrigin(null, "http://localhost:3000"));
        // 大小写按 origin 规范化后比较
        assertDoesNotThrow(() -> guard.requireSameOrigin(null, "HTTP://LOCALHOST:3000"));

        for (String origin : List.of(
                "https://localhost:3000",   // 只差协议
                "http://localhost:8081",    // 只差端口
                "http://localhost:3000.evil.example.com",
                "null",
                "not a url")) {
            assertThrows(BusinessException.class, () -> guard.requireSameOrigin(null, origin), origin);
        }
    }

    @Test
    void noFetchMetadataAndNoOriginIsANonBrowserClient() {
        assertDoesNotThrow(() -> guard.requireSameOrigin(null, null));
        assertDoesNotThrow(() -> guard.requireSameOrigin(" ", ""));
    }

    @Test
    void defaultPortsNormaliseOnBothSides() {
        FetchMetadataGuard https = new FetchMetadataGuard(List.of("https://app.example.com:443"), new ObjectMapper());
        assertDoesNotThrow(() -> https.requireSameOrigin(null, "https://app.example.com"));
        assertEquals("http://example.com", FetchMetadataGuard.normalise("http://Example.com:80"));
    }

    @Test
    void allowsCollectTicketVerifyPostAcrossExtensionOriginsWhileStillGuardingOtherMethodsAndPaths() throws Exception {
        MockHttpServletRequest allowed = new MockHttpServletRequest("POST", "/api/browser-extension/collect-tickets/verify");
        allowed.addHeader("Sec-Fetch-Site", "cross-site");
        allowed.addHeader("Origin", "chrome-extension://abcdefghijklmnop");
        MockHttpServletResponse allowedResponse = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        FilterChain passChain = (req, res) -> passed.set(true);

        guard.doFilter(allowed, allowedResponse, passChain);
        assertTrue(passed.get());
        assertEquals(200, allowedResponse.getStatus());

        MockHttpServletRequest getMethod = new MockHttpServletRequest("GET", "/api/browser-extension/collect-tickets/verify");
        getMethod.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse blockedGetResponse = new MockHttpServletResponse();
        AtomicBoolean getPassed = new AtomicBoolean(false);
        guard.doFilter(getMethod, blockedGetResponse, (req, res) -> getPassed.set(true));
        assertFalse(getPassed.get());
        assertEquals(403, blockedGetResponse.getStatus());

        MockHttpServletRequest authPost = new MockHttpServletRequest("POST", "/api/auth/login");
        authPost.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse blockedAuthResponse = new MockHttpServletResponse();
        AtomicBoolean authPassed = new AtomicBoolean(false);
        guard.doFilter(authPost, blockedAuthResponse, (req, res) -> authPassed.set(true));
        assertFalse(authPassed.get());
        assertEquals(403, blockedAuthResponse.getStatus());
    }
}
