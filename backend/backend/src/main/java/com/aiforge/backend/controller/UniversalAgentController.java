package com.aiforge.backend.controller;

import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.UniversalAgentService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Set;

@RestController
@RequestMapping("/api/v1/agent")
public class UniversalAgentController {

    private final UniversalAgentService universalAgentService;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;

    @Autowired
    public UniversalAgentController(
            UniversalAgentService universalAgentService,
            UserRepository userRepository,
            ProjectRepository projectRepository
    ) {
        this.universalAgentService = universalAgentService;
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
    }

    public UniversalAgentController(
            UniversalAgentService universalAgentService
    ) {
        this(universalAgentService, null, null);
    }

    @PostMapping("/execute")
    public ResponseEntity<UniversalAgentService.AgentResult> execute(
            @RequestBody AgentExecuteRequest request
    ) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body cannot be null");
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getName())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
        }

        if (userRepository == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UserRepository is required");
        }

        User user = userRepository.findByEmail(auth.getName())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authenticated user not found"));

        if (request.getProjectId() != null && projectRepository != null) {
            projectRepository.findByIdAndUserEmail(request.getProjectId(), user.getEmail())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Project not owned by user: " + request.getProjectId()));
        }

        UniversalAgentService.AgentRequest agentRequest =
                new UniversalAgentService.AgentRequest(
                        user,
                        request.getUserRequest(),
                        request.getProjectId(),
                        request.getConversationId()
                );

        UniversalAgentService.AgentResult result =
                universalAgentService.execute(
                        agentRequest
                );

        return ResponseEntity.ok(result);
    }

    @GetMapping("/capabilities")
    public ResponseEntity<Set<String>> getCapabilities() {

        return ResponseEntity.ok(
                universalAgentService.getAvailableCapabilities()
        );
    }

    public static class AgentExecuteRequest {

        private String userRequest;
        private Long projectId;
        private Long conversationId;

        public AgentExecuteRequest() {
        }

        public String getUserRequest() {
            return userRequest;
        }

        public void setUserRequest(
                String userRequest
        ) {
            this.userRequest =
                    userRequest;
        }

        public Long getProjectId() {
            return projectId;
        }

        public void setProjectId(
                Long projectId
        ) {
            this.projectId =
                    projectId;
        }

        public Long getConversationId() {
            return conversationId;
        }

        public void setConversationId(
                Long conversationId
        ) {
            this.conversationId =
                    conversationId;
        }
    }
}