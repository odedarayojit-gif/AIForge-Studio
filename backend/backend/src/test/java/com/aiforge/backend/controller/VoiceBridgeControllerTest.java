package com.aiforge.backend.controller;

import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.VoiceBridgeProcessService;
import com.aiforge.backend.service.WorkspaceSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VoiceBridgeControllerTest {

    private final UserDetails principal = new User("user@aiforge.local", "pw", List.of());

    @Test
    void workerEndpointsRequireAuthentication() {
        VoiceBridgeProcessService service = mock(VoiceBridgeProcessService.class);
        VoiceBridgeController controller = new VoiceBridgeController(service);
        MockHttpServletRequest unauthReq = new MockHttpServletRequest();

        ResponseEntity<VoiceBridgeProcessService.WorkerLifecycleResult> startRes =
                controller.startWorker(null, null, unauthReq);
        assertEquals(HttpStatus.UNAUTHORIZED, startRes.getStatusCode());

        ResponseEntity<VoiceBridgeProcessService.WorkerLifecycleResult> stopRes =
                controller.stopWorker(null, unauthReq);
        assertEquals(HttpStatus.UNAUTHORIZED, stopRes.getStatusCode());

        ResponseEntity<VoiceBridgeProcessService.WorkerLifecycleResult> statusRes =
                controller.workerStatus(null, unauthReq);
        assertEquals(HttpStatus.UNAUTHORIZED, statusRes.getStatusCode());

        verifyNoInteractions(service);
    }

    @Test
    void workerStartRequiresActiveWorkspaceSessionAndDelegatesWhenAuthorized() {
        VoiceBridgeProcessService service = mock(VoiceBridgeProcessService.class);
        WorkspaceSessionService workspaceSessionService = mock(WorkspaceSessionService.class);
        UserRepository userRepository = mock(UserRepository.class);
        com.aiforge.backend.entity.User domainUser = new com.aiforge.backend.entity.User();
        domainUser.setId(42L);
        domainUser.setEmail("user@aiforge.local");
        when(userRepository.findByEmail("user@aiforge.local")).thenReturn(Optional.of(domainUser));
        when(workspaceSessionService.isSessionActiveForUser(42L, "sess-123")).thenReturn(true);

        when(service.startWorker("jwt-abc", "sess-123")).thenReturn(
                new VoiceBridgeProcessService.WorkerLifecycleResult(true, true, "running", "Autonomous Worker started.")
        );
        when(service.stopWorker()).thenReturn(
                new VoiceBridgeProcessService.WorkerLifecycleResult(true, false, "stopped", "Autonomous Worker stopped.")
        );
        when(service.getWorkerStatus()).thenReturn(
                new VoiceBridgeProcessService.WorkerLifecycleResult(true, false, "stopped", "Autonomous Worker is stopped.")
        );

        VoiceBridgeController controller = new VoiceBridgeController(service);
        ReflectionTestUtils.setField(controller, "workspaceSessionService", workspaceSessionService);
        ReflectionTestUtils.setField(controller, "userRepository", userRepository);

        MockHttpServletRequest authReq = new MockHttpServletRequest();
        authReq.addHeader("Authorization", "Bearer jwt-abc");

        ResponseEntity<VoiceBridgeProcessService.WorkerLifecycleResult> missingSessionRes =
                controller.startWorker(principal, new VoiceBridgeController.WorkerStartRequest(""), authReq);
        assertEquals(HttpStatus.FORBIDDEN, missingSessionRes.getStatusCode());

        ResponseEntity<VoiceBridgeProcessService.WorkerLifecycleResult> startRes =
                controller.startWorker(principal, new VoiceBridgeController.WorkerStartRequest("sess-123"), authReq);
        assertEquals(HttpStatus.OK, startRes.getStatusCode());
        assertTrue(startRes.getBody().running());
        assertEquals("running", startRes.getBody().status());

        ResponseEntity<VoiceBridgeProcessService.WorkerLifecycleResult> stopRes =
                controller.stopWorker(principal, authReq);
        assertEquals(HttpStatus.OK, stopRes.getStatusCode());
        assertFalse(stopRes.getBody().running());
        assertEquals("stopped", stopRes.getBody().status());

        ResponseEntity<VoiceBridgeProcessService.WorkerLifecycleResult> statusRes =
                controller.workerStatus(principal, authReq);
        assertEquals(HttpStatus.OK, statusRes.getStatusCode());
        assertEquals("stopped", statusRes.getBody().status());
    }
}
