package com.aiforge.backend.controller;

import com.aiforge.backend.entity.Conversation;
import com.aiforge.backend.service.ConversationService;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/conversations")
public class ConversationController {

    private final ConversationService conversationService;

    public ConversationController(ConversationService conversationService) {
        this.conversationService = conversationService;
    }

    @PostMapping
    public Conversation createConversation(
            @RequestParam String title) {

        return conversationService.createConversation(title);
    }

    @GetMapping
    public List<Conversation> getMyConversations() {

        return conversationService.getMyConversations();
    }
}