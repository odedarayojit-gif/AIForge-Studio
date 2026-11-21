package com.aiforge.backend.controller;

import com.aiforge.backend.ai.router.AITaskRouter;
import com.aiforge.backend.ai.router.AITaskType;
import com.aiforge.backend.dto.*;
import com.aiforge.backend.entity.Conversation;
import com.aiforge.backend.service.ChatService;
import com.aiforge.backend.service.ConversationService;
import com.aiforge.backend.service.MessageService;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;

@RestController
@RequestMapping("/api/v1/chat")
public class ChatController {

    private final ChatService chatService;
    private final ConversationService conversationService;
    private final MessageService messageService;
    private final AITaskRouter aiTaskRouter;

    public ChatController(
            ChatService chatService,
            ConversationService conversationService,
            MessageService messageService,
            AITaskRouter aiTaskRouter
    ) {
        this.chatService = chatService;
        this.conversationService = conversationService;
        this.messageService = messageService;
        this.aiTaskRouter = aiTaskRouter;
    }

    // Create New Chat
    @PostMapping
    public ChatResponse chat(
            @Valid @RequestBody ChatRequest request
    ) {

        System.out.println(
                "========== CHAT CONTROLLER DEBUG =========="
        );

        System.out.println(
                "REQUEST PROMPT = "
                        + request.getPrompt()
        );

        System.out.println(
                "REQUEST IMAGE CONTEXT = "
                        + request.getImageContext()
        );

        System.out.println(
                "REQUEST IMAGE CONTEXT LENGTH = "
                        + (
                        request.getImageContext() == null
                                ? 0
                                : request.getImageContext().length()
                )
        );

        System.out.println(
                "==========================================="
        );

        return chatService.chat(request);
    }

    // Voice Chat
    @PostMapping("/voice")
    public ChatResponse voiceChat(
            @Valid @RequestBody VoiceChatRequest request
    ) {

        ChatRequest chatRequest = new ChatRequest();

        chatRequest.setPrompt(
                request.getPrompt()
        );

        chatRequest.setOriginalPrompt(
                request.getPrompt()
        );

        chatRequest.setProjectId(
                request.getProjectId()
        );

        chatRequest.setUseMemory(
                request.getUseMemory() == null
                        ? true
                        : request.getUseMemory()
        );

        chatRequest.setTaskType(
                "SIMPLE"
        );

        chatRequest.setDocumentIds(
                new ArrayList<>()
        );

        chatRequest.setImageContext(
                null
        );

        if (request.getConversationId() != null) {

            return chatService.continueConversation(
                    request.getConversationId(),
                    chatRequest
            );
        }

        return chatService.chat(
                chatRequest
        );
    }

    // Detect Request Intent
    @PostMapping("/intent")
    public AITaskType classifyIntent(
            @Valid @RequestBody ChatRequest request
    ) {

        String prompt =
                request.getPrompt();

        AITaskType taskType =
                aiTaskRouter.classify(prompt);

        request.setTaskType(
                taskType.name()
        );

        return taskType;
    }

    @PostMapping("/conversations/{conversationId}/continue")
    public ChatResponse continueConversation(
            @PathVariable Long conversationId,
            @Valid @RequestBody ChatRequest request
    ) {

        System.out.println(
                "========== CONTINUE CONTROLLER DEBUG =========="
        );

        System.out.println(
                "CONVERSATION ID = "
                        + conversationId
        );

        System.out.println(
                "REQUEST PROMPT = "
                        + request.getPrompt()
        );

        System.out.println(
                "REQUEST IMAGE CONTEXT = "
                        + request.getImageContext()
        );

        System.out.println(
                "REQUEST IMAGE CONTEXT LENGTH = "
                        + (
                        request.getImageContext() == null
                                ? 0
                                : request.getImageContext().length()
                )
        );

        System.out.println(
                "================================================"
        );

        return chatService.continueConversation(
                conversationId,
                request
        );
    }

    // Get Pinned Conversations
    @GetMapping("/conversations/pinned")
    public List<ConversationResponse> getPinnedConversations() {

        return conversationService.getPinnedConversations();
    }

    // Pin Conversation
    @PutMapping("/conversations/{conversationId}/pin")
    public String pinConversation(
            @PathVariable Long conversationId
    ) {

        conversationService.pinConversation(
                conversationId
        );

        return "Conversation pinned successfully";
    }

    // Unpin Conversation
    @PutMapping("/conversations/{conversationId}/unpin")
    public String unpinConversation(
            @PathVariable Long conversationId
    ) {

        conversationService.unpinConversation(
                conversationId
        );

        return "Conversation unpinned successfully";
    }

    // Get All Conversations
    @GetMapping("/conversations")
    public List<ConversationResponse> getConversations() {

        return chatService.getConversations();
    }

    // Get Messages of Conversation
    @GetMapping("/conversations/{conversationId}/messages")
    public List<MessageResponse> getConversationMessages(
            @PathVariable Long conversationId
    ) {

        return chatService.getConversationMessages(
                conversationId
        );
    }

    // Delete Conversation
    @DeleteMapping("/conversations/{conversationId}")
    public String deleteConversation(
            @PathVariable Long conversationId
    ) {

        chatService.deleteConversation(
                conversationId
        );

        return "Conversation Deleted Successfully";
    }

    // Search Chats
    @GetMapping("/search")
    public List<ConversationResponse> searchConversations(
            @RequestParam String keyword
    ) {

        return chatService.searchConversations(
                keyword
        );
    }

    // Chat History
    @GetMapping("/history")
    public Page<ConversationResponse> getConversationHistory(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size
    ) {

        return chatService.getConversationHistory(
                page,
                size
        );
    }

    // Streaming Chat
    @GetMapping(
            value = "/stream",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE
    )
    public Flux<StreamChatResponse> streamChat(
            @RequestParam String prompt
    ) {

        return chatService.streamChat(prompt);
    }

    // Move Conversation
    @PutMapping("/conversations/{conversationId}/move")
    public ConversationResponse moveConversation(
            @PathVariable Long conversationId,
            @Valid @RequestBody MoveConversationRequest request
    ) {

        Conversation conversation =
                conversationService.moveConversation(
                        conversationId,
                        request.getFolderId()
                );

        return new ConversationResponse(
                conversation.getId(),
                conversation.getTitle(),
                conversation.getCreatedAt(),
                conversation.getPinned(),
                conversation.getSelectedProjectId()
        );
    }

    // Rename Conversation
    @PutMapping("/conversations/{conversationId}/rename")
    public ConversationResponse renameConversation(
            @PathVariable Long conversationId,
            @Valid @RequestBody RenameConversationRequest request
    ) {

        Conversation conversation =
                conversationService.renameConversation(
                        conversationId,
                        request.getTitle()
                );

        return new ConversationResponse(
                conversation.getId(),
                conversation.getTitle(),
                conversation.getCreatedAt(),
                conversation.getPinned(),
                conversation.getSelectedProjectId()
        );
    }
}