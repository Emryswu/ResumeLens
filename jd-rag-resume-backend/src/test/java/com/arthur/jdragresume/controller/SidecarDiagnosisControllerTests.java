package com.arthur.jdragresume.controller;

import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.security.CurrentUserService;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarDiagnoseResponse;
import com.arthur.jdragresume.sidecar.PythonSidecarProperties;
import com.arthur.jdragresume.sidecar.SidecarDiagnosisService;
import com.arthur.jdragresume.sidecar.SidecarDiagnosisService.SidecarDiagnoseResult;
import com.arthur.jdragresume.sidecar.SidecarDiagnosisService.SidecarStatusView;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SidecarDiagnosisControllerTests {

    @Test
    void enforcesIpBucketBeforePerUserBucketAndReturnsStatus() {
        SidecarDiagnosisService service = mock(SidecarDiagnosisService.class);
        CurrentUserService currentUserService = mock(CurrentUserService.class);
        AppUser user = new AppUser();
        ReflectionTestUtils.setField(user, "id", 42L);
        when(currentUserService.getCurrentUser()).thenReturn(user);

        PythonSidecarProperties props = new PythonSidecarProperties();
        props.setEnabled(true);
        props.setDiagnoseIpMaxPerWindow(2);
        props.setDiagnoseMaxPerWindow(1);
        props.setDiagnoseWindowMinutes(10);

        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(() -> 1_000_000L);
        ClientIpResolver ipResolver = new ClientIpResolver("");
        SidecarDiagnosisController controller = new SidecarDiagnosisController(
                service, currentUserService, limiter, ipResolver, props
        );

        when(service.getStatus()).thenReturn(new SidecarStatusView(true, true, true, true));
        assertTrue(controller.status().data().healthy());

        SidecarDiagnoseResponse mockReport = new SidecarDiagnoseResponse(
                85.0, "strong_match", false, 1, "ok", List.of(), List.of(), List.of(), List.of(), null, null, List.of()
        );
        when(service.diagnose(1L, 2L, "mock")).thenReturn(new SidecarDiagnoseResult(1L, 2L, "mock", mockReport));

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");

        var first = controller.diagnose(1L, new SidecarDiagnosisController.SidecarDiagnoseApiRequest(2L, "mock"), req);
        assertEquals(85.0, first.data().report().matchScore(), 0.01);

        // Second request from same user hits user bucket (limit=1) -> RATE_LIMITED
        BusinessException userLimited = assertThrows(
                BusinessException.class,
                () -> controller.diagnose(1L, new SidecarDiagnosisController.SidecarDiagnoseApiRequest(2L, "mock"), req)
        );
        assertEquals("RATE_LIMITED", userLimited.getCode());

        // Third request from same IP (even if another user) hits IP aggregate bucket (limit=2) BEFORE touching currentUserService
        AppUser anotherUser = new AppUser();
        ReflectionTestUtils.setField(anotherUser, "id", 99L);
        when(currentUserService.getCurrentUser()).thenReturn(anotherUser);
        BusinessException ipLimited = assertThrows(
                BusinessException.class,
                () -> controller.diagnose(1L, new SidecarDiagnosisController.SidecarDiagnoseApiRequest(2L, "mock"), req)
        );
        assertEquals("RATE_LIMITED", ipLimited.getCode());
    }
}
