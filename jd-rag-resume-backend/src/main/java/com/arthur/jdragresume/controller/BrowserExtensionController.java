package com.arthur.jdragresume.controller;

import com.arthur.jdragresume.common.ApiResponse;
import com.arthur.jdragresume.dto.browser.BrowserExtensionAnalyzeRequest;
import com.arthur.jdragresume.dto.browser.BrowserExtensionAnalyzeResponse;
import com.arthur.jdragresume.dto.browser.CollectTicketVerifyRequest;
import com.arthur.jdragresume.dto.browser.CollectTicketVerifyResponse;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter.Key;
import com.arthur.jdragresume.service.BrowserExtensionService;
import com.arthur.jdragresume.service.ExtensionCollectTicketService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/browser-extension")
public class BrowserExtensionController {
    private static final long TICKET_VERIFY_WINDOW_MS = 60_000L;

    private final BrowserExtensionService browserExtensionService;
    private final ExtensionCollectTicketService ticketService;
    private final SlidingWindowRateLimiter rateLimiter;
    private final ClientIpResolver clientIps;
    private final int ticketVerifyMaxPerMinute;

    public BrowserExtensionController(
            BrowserExtensionService browserExtensionService,
            ExtensionCollectTicketService ticketService,
            SlidingWindowRateLimiter rateLimiter,
            ClientIpResolver clientIps
    ) {
        this(browserExtensionService, ticketService, rateLimiter, clientIps, 60);
    }

    @Autowired
    public BrowserExtensionController(
            BrowserExtensionService browserExtensionService,
            ExtensionCollectTicketService ticketService,
            SlidingWindowRateLimiter rateLimiter,
            ClientIpResolver clientIps,
            @Value("${app.browser-extension.ticket-verify-max-per-minute:60}") int ticketVerifyMaxPerMinute
    ) {
        this.browserExtensionService = browserExtensionService;
        this.ticketService = ticketService;
        this.rateLimiter = rateLimiter;
        this.clientIps = clientIps;
        this.ticketVerifyMaxPerMinute = Math.max(1, ticketVerifyMaxPerMinute);
    }

    @PostMapping("/analyze")
    public ApiResponse<BrowserExtensionAnalyzeResponse> analyze(
            @Valid @RequestBody BrowserExtensionAnalyzeRequest request
    ) {
        return ApiResponse.ok(browserExtensionService.analyze(request));
    }

    @PostMapping("/collect-tickets/verify")
    public ApiResponse<CollectTicketVerifyResponse> verifyCollectTicket(
            @Valid @RequestBody CollectTicketVerifyRequest request,
            HttpServletRequest httpRequest
    ) {
        String ip = clientIps.resolve(httpRequest);
        if (!rateLimiter.tryAcquire(
                new Key("extension-ticket-verify", ip, null),
                ticketVerifyMaxPerMinute,
                TICKET_VERIFY_WINDOW_MS)) {
            throw new BusinessException("RATE_LIMITED", "too many ticket verification requests, please retry later");
        }
        if (!ticketService.consume(request.taskId(), request.action(), request.ticket())) {
            throw new BusinessException("COLLECT_TICKET_INVALID", "collect ticket is invalid, expired, or already used");
        }
        return ApiResponse.ok(new CollectTicketVerifyResponse(true, request.taskId(), request.action()));
    }
}
