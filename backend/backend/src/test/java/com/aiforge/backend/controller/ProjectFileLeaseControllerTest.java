package com.aiforge.backend.controller;

import com.aiforge.backend.dto.*;
import com.aiforge.backend.entity.ProjectFileLease;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.ProjectFileLeaseService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

public class ProjectFileLeaseControllerTest {

    private ProjectFileLeaseController controller;
    private ProjectFileLeaseService service;
    private UserRepository userRepository;

    private User testUser;
    private UserDetails mockUserDetails;

    @BeforeEach
    void setUp() {
        testUser = new User();
        testUser.setId(1L);
        testUser.setEmail("dev@aiforge.com");

        userRepository = (UserRepository) Proxy.newProxyInstance(
                UserRepository.class.getClassLoader(),
                new Class<?>[]{UserRepository.class},
                (proxy, method, args) -> {
                    if ("findByEmail".equals(method.getName())) {
                        String email = (String) args[0];
                        if ("dev@aiforge.com".equals(email)) {
                            return Optional.of(testUser);
                        }
                        return Optional.empty();
                    }
                    return null;
                }
        );

        mockUserDetails = (UserDetails) Proxy.newProxyInstance(
                UserDetails.class.getClassLoader(),
                new Class<?>[]{UserDetails.class},
                (proxy, method, args) -> {
                    if ("getUsername".equals(method.getName())) {
                        return "dev@aiforge.com";
                    }
                    return null;
                }
        );

        // Dummy service implementation for controller testing
        service = new ProjectFileLeaseService(null, null, null) {
            @Override
            public FileLeaseResponse acquireLeases(User user, Long projectId, FileLeaseAcquireRequest request) {
                return new FileLeaseResponse(true, List.of(new FileLeaseDto(
                        "src/app.java", 1L, ProjectFileLease.STATE_HELD, Instant.now(), Instant.now().plusSeconds(60)
                )), "Acquired");
            }

            @Override
            public FileLeaseResponse renewLeases(User user, Long projectId, FileLeaseRenewRequest request) {
                return new FileLeaseResponse(true, List.of(new FileLeaseDto(
                        "src/app.java", 1L, ProjectFileLease.STATE_HELD, Instant.now(), Instant.now().plusSeconds(120)
                )), "Renewed");
            }

            @Override
            public FileLeaseResponse releaseLeases(User user, Long projectId, FileLeaseReleaseRequest request) {
                return new FileLeaseResponse(true, List.of(new FileLeaseDto(
                        "src/app.java", 1L, ProjectFileLease.STATE_RELEASED, Instant.now(), Instant.now()
                )), "Released");
            }
        };

        controller = new ProjectFileLeaseController(service, userRepository);
    }

    @Test
    void testAcquireEndpoint() {
        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                "task-1", "worker-1", List.of("src/app.java"), 60
        );

        ResponseEntity<FileLeaseResponse> response = controller.acquireLeases(mockUserDetails, 100L, request);

        assertNotNull(response);
        assertEquals(200, response.getStatusCode().value());
        assertTrue(response.getBody().success());
        assertEquals(1, response.getBody().leases().size());
        assertEquals("src/app.java", response.getBody().leases().get(0).path());
    }

    @Test
    void testRenewEndpoint() {
        FileLeaseRenewRequest request = new FileLeaseRenewRequest(
                "task-1", "worker-1", List.of(new FileLeaseTokenItem("src/app.java", 1L)), 60
        );

        ResponseEntity<FileLeaseResponse> response = controller.renewLeases(mockUserDetails, 100L, request);

        assertNotNull(response);
        assertEquals(200, response.getStatusCode().value());
        assertTrue(response.getBody().success());
        assertEquals(1, response.getBody().leases().size());
    }

    @Test
    void testReleaseEndpoint() {
        FileLeaseReleaseRequest request = new FileLeaseReleaseRequest(
                "task-1", "worker-1", List.of(new FileLeaseTokenItem("src/app.java", 1L))
        );

        ResponseEntity<FileLeaseResponse> response = controller.releaseLeases(mockUserDetails, 100L, request);

        assertNotNull(response);
        assertEquals(200, response.getStatusCode().value());
        assertTrue(response.getBody().success());
        assertEquals(ProjectFileLease.STATE_RELEASED, response.getBody().leases().get(0).state());
    }

    @Test
    void testUnauthenticated_ThrowsUnauthorized() {
        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                "task-1", "worker-1", List.of("src/app.java"), 60
        );

        assertThrows(ResponseStatusException.class, () ->
                controller.acquireLeases(null, 100L, request)
        );
    }
}
