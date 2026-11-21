package com.aiforge.backend.controller;

import com.aiforge.backend.dto.FolderRequest;
import com.aiforge.backend.dto.FolderResponse;
import com.aiforge.backend.service.FolderService;
import com.aiforge.backend.dto.ConversationResponse;
import java.util.List;
import jakarta.validation.Valid;
import com.aiforge.backend.service.ConversationService;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/folders")
public class FolderController {


    private final FolderService folderService;

    private final ConversationService conversationService;

    public FolderController(
            FolderService folderService,
            ConversationService conversationService
    ) {
        this.folderService = folderService;
        this.conversationService = conversationService;
    }


    // Create Folder
    @PostMapping
    public FolderResponse createFolder(
            @Valid @RequestBody FolderRequest request) {

        return folderService.createFolder(request);
    }



    // Get All Folders
    @GetMapping
    public List<FolderResponse> getFolders() {

        return folderService.getFolders();
    }

    @GetMapping("/{folderId}/conversations")
    public List<ConversationResponse> getFolderConversations(
            @PathVariable Long folderId
    ) {
        return conversationService.getFolderConversations(folderId);
    }

}