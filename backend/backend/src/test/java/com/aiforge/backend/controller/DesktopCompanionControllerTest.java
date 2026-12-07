package com.aiforge.backend.controller;

import com.aiforge.backend.service.DesktopCompanionProcessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DesktopCompanionControllerTest {

    private TestCompanionProcessService companionProcessService;
    private DesktopCompanionController controller;

    static class TestCompanionProcessService extends DesktopCompanionProcessService {
        String lastStartedJwt = null;
        boolean running = false;
        boolean stopCalled = false;

        @Override
        public synchronized DesktopCompanionResult start(String jwt) {
            this.lastStartedJwt = jwt;
            this.running = true;
            return new DesktopCompanionResult(true, true, "AIForge Desktop Companion started.");
        }

        @Override
        public synchronized DesktopCompanionResult stop() {
            this.stopCalled = true;
            this.running = false;
            return new DesktopCompanionResult(true, false, "Desktop Companion stopped.");
        }

        @Override
        public synchronized boolean isRunning() {
            return this.running;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        companionProcessService = new TestCompanionProcessService();
        controller = new DesktopCompanionController(companionProcessService);
        var runner = org.mockito.Mockito.mock(com.aiforge.backend.config.DatabaseMigrationRunner.class);
        org.mockito.Mockito.when(runner.isSchemaReady()).thenReturn(true);
        var f = DesktopCompanionController.class.getDeclaredField("databaseMigrationRunner");
        f.setAccessible(true);
        f.set(controller, runner);
    }

    @Test
    @DisplayName("start() fails closed with 503 when DatabaseMigrationRunner is missing")
    void startFailsClosedWhenMigrationRunnerMissing() {
        DesktopCompanionController unreadyController = new DesktopCompanionController(companionProcessService);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid-jwt");
        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> unreadyController.start(request)
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatusCode());
        assertNull(companionProcessService.lastStartedJwt);
    }

    @Test
    @DisplayName("start() throws 401 when Authorization header is missing")
    void startMissingAuthorizationHeaderThrows401() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> controller.start(request)
        );

        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Authentication token is missing"));
        assertNull(companionProcessService.lastStartedJwt);
    }

    @Test
    @DisplayName("start() throws 401 when Authorization header does not start with Bearer")
    void startNonBearerAuthorizationHeaderThrows401() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Basic dXNlcjpwYXNz");

        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> controller.start(request)
        );

        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Authentication token is missing"));
        assertNull(companionProcessService.lastStartedJwt);
    }

    @Test
    @DisplayName("start() throws 401 when Bearer token is blank")
    void startBlankBearerTokenThrows401() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer    ");

        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> controller.start(request)
        );

        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Authentication token is missing"));
        assertNull(companionProcessService.lastStartedJwt);
    }

    @Test
    @DisplayName("start() successfully passes JWT to process service when Bearer token is valid")
    void startValidBearerTokenDelegatesToService() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid.jwt.payload");

        DesktopCompanionProcessService.DesktopCompanionResult result = controller.start(request);

        assertNotNull(result);
        assertTrue(result.success());
        assertTrue(result.running());
        assertEquals("valid.jwt.payload", companionProcessService.lastStartedJwt);
    }

    @Test
    @DisplayName("stop() delegates to companion process service")
    void stopDelegatesToService() {
        DesktopCompanionProcessService.DesktopCompanionResult result = controller.stop();

        assertNotNull(result);
        assertTrue(result.success());
        assertFalse(result.running());
        assertTrue(companionProcessService.stopCalled);
    }

    @Test
    @DisplayName("status() returns accurate RUNNING/STOPPED state")
    void statusReportsRunningState() {
        companionProcessService.running = false;
        Map<String, Object> stoppedStatus = controller.status();
        assertEquals(false, stoppedStatus.get("running"));
        assertEquals("STOPPED", stoppedStatus.get("status"));

        companionProcessService.running = true;
        Map<String, Object> runningStatus = controller.status();
        assertEquals(true, runningStatus.get("running"));
        assertEquals("RUNNING", runningStatus.get("status"));
    }

    @Test
    @DisplayName("DesktopCompanionProcessService dynamically resolves voice-bridge paths across project roots")
    void processServiceDynamicPathResolution() {
        DesktopCompanionProcessService realService = new DesktopCompanionProcessService();

        Path companionDir = realService.getCompanionDirectory();
        assertNotNull(companionDir, "Companion directory must be resolved");
        assertTrue(Files.exists(companionDir), "Companion directory must exist: " + companionDir);

        Path script = realService.getCompanionScript();
        assertNotNull(script, "Companion script must be resolved");
        assertTrue(Files.exists(script), "desktop_companion.py must exist: " + script);

        Path pythonExe = realService.getPythonExecutable();
        assertNotNull(pythonExe, "Python executable must be resolved");
        assertTrue(Files.exists(pythonExe), "Python executable must exist: " + pythonExe);
    }

    @Test
    @DisplayName("DesktopCompanionProcessService start() rejects null or blank JWT directly")
    void processServiceRejectsBlankJwt() {
        DesktopCompanionProcessService realService = new DesktopCompanionProcessService();

        DesktopCompanionProcessService.DesktopCompanionResult nullResult = realService.start(null);
        assertFalse(nullResult.success());
        assertFalse(nullResult.running());
        assertEquals("Authentication token is missing.", nullResult.message());

        DesktopCompanionProcessService.DesktopCompanionResult blankResult = realService.start("   ");
        assertFalse(blankResult.success());
        assertFalse(blankResult.running());
        assertEquals("Authentication token is missing.", blankResult.message());
    }

    @Test
    @DisplayName("start() defaults autoRestoreWorker=false and does not invoke restoreWorkerIfReady()")
    void startDoesNotAutoRestoreWorkerWhenDisabledByDefault() throws Exception {
        var voiceBridgeProcessService = org.mockito.Mockito.mock(com.aiforge.backend.service.VoiceBridgeProcessService.class);
        var f = DesktopCompanionController.class.getDeclaredField("voiceBridgeProcessService");
        f.setAccessible(true);
        f.set(controller, voiceBridgeProcessService);

        assertFalse(controller.isAutoRestoreWorker());

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid.jwt.payload");

        DesktopCompanionProcessService.DesktopCompanionResult result = controller.start(request);
        assertTrue(result.success());
        assertTrue(result.running());

        Thread.sleep(100);
        org.mockito.Mockito.verifyNoInteractions(voiceBridgeProcessService);
    }

    @Test
    @DisplayName("start() invokes restoreWorkerIfReady() when autoRestoreWorker is explicitly enabled")
    void startInvokesRestoreWorkerWhenExplicitlyEnabled() throws Exception {
        var voiceBridgeProcessService = org.mockito.Mockito.mock(com.aiforge.backend.service.VoiceBridgeProcessService.class);
        var f = DesktopCompanionController.class.getDeclaredField("voiceBridgeProcessService");
        f.setAccessible(true);
        f.set(controller, voiceBridgeProcessService);

        controller.setAutoRestoreWorker(true);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid.jwt.payload");

        DesktopCompanionProcessService.DesktopCompanionResult result = controller.start(request);
        assertTrue(result.success());
        assertTrue(result.running());

        org.mockito.Mockito.verify(voiceBridgeProcessService, org.mockito.Mockito.timeout(2000).times(1))
                .restoreWorkerIfReady("valid.jwt.payload");
    }

    @Test
    @DisplayName("stop() fails closed with 503 when schema is unready and never stops Worker")
    void stopFailsClosedWhenSchemaUnreadyAndDoesNotStopWorker() throws Exception {
        var voiceBridgeProcessService = org.mockito.Mockito.mock(com.aiforge.backend.service.VoiceBridgeProcessService.class);
        var f = DesktopCompanionController.class.getDeclaredField("voiceBridgeProcessService");
        f.setAccessible(true);
        f.set(controller, voiceBridgeProcessService);

        controller.stop();
        assertTrue(companionProcessService.stopCalled);
        org.mockito.Mockito.verifyNoInteractions(voiceBridgeProcessService);

        DesktopCompanionController unreadyController = new DesktopCompanionController(companionProcessService);
        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                unreadyController::stop
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatusCode());
    }
}
