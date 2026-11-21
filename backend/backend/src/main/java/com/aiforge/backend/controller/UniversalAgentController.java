package com.aiforge.backend.controller;

import com.aiforge.backend.service.UniversalAgentService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Set;

@RestController
@RequestMapping("/api/v1/agent")
public class UniversalAgentController {

    private final UniversalAgentService universalAgentService;

    public UniversalAgentController(
            UniversalAgentService universalAgentService
    ) {
        this.universalAgentService =
                universalAgentService;
    }

    @PostMapping("/execute")
    public ResponseEntity<UniversalAgentService.AgentResult> execute(
            @RequestBody AgentExecuteRequest request
    ) {

        UniversalAgentService.AgentRequest agentRequest =
                new UniversalAgentService.AgentRequest(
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