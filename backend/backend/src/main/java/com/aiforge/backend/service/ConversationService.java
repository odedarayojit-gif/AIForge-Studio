package com.aiforge.backend.service;

import com.aiforge.backend.dto.ConversationResponse;
import com.aiforge.backend.entity.Conversation;
import com.aiforge.backend.exception.ResourceNotFoundException;
import com.aiforge.backend.repository.ConversationRepository;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import com.aiforge.backend.entity.Folder;
import com.aiforge.backend.repository.FolderRepository;

import java.time.LocalDateTime;
import java.util.List;

@Service
public class ConversationService {

    private final ConversationRepository conversationRepository;
    private final FolderRepository folderRepository;


    public ConversationService(
            ConversationRepository conversationRepository,
            FolderRepository folderRepository
    ) {
        this.conversationRepository = conversationRepository;
        this.folderRepository = folderRepository;
    }



    public Conversation createConversation(String title) {

        Authentication authentication =
                SecurityContextHolder.getContext().getAuthentication();

        String email = authentication.getName();

        Conversation conversation = new Conversation();

        conversation.setUserEmail(email);
        conversation.setTitle(title);
        conversation.setCreatedAt(LocalDateTime.now());

        return conversationRepository.save(conversation);
    }

    public Conversation moveConversation(
            Long conversationId,
            Long folderId
    ) {

        Authentication authentication =
                SecurityContextHolder.getContext().getAuthentication();

        String email = authentication.getName();

        Conversation conversation =
                conversationRepository
                        .findByIdAndUserEmail(conversationId, email)
                        .orElseThrow(() ->
                                new ResourceNotFoundException("Conversation not found"));

        Folder folder =
                folderRepository
                        .findById(folderId)
                        .orElseThrow(() ->
                                new RuntimeException("Folder not found"));

        conversation.setFolder(folder);

        return conversationRepository.save(conversation);
    }

    public List<Conversation> getMyConversations() {

        Authentication authentication =
                SecurityContextHolder.getContext().getAuthentication();

        String email = authentication.getName();

        return conversationRepository
                .findByUserEmailOrderByPinnedDescCreatedAtDesc(email);
    }

    public Conversation renameConversation(
            Long conversationId,
            String title) {

        Authentication authentication =
                SecurityContextHolder.getContext()
                        .getAuthentication();

        String email = authentication.getName();


        Conversation conversation =
                conversationRepository
                        .findByIdAndUserEmail(
                                conversationId,
                                email
                        )
                        .orElseThrow(() ->
                                new ResourceNotFoundException("Conversation not found"));


        conversation.setTitle(title);

        return conversationRepository.save(conversation);
    }

    public List<ConversationResponse> getPinnedConversations() {

        Authentication authentication =
                SecurityContextHolder.getContext()
                        .getAuthentication();

        String userEmail = authentication.getName();


        List<Conversation> conversations =
                conversationRepository
                        .findByUserEmailAndPinnedTrue(userEmail);


        return conversations.stream()
                .map(c -> new ConversationResponse(
                        c.getId(),
                        c.getTitle(),
                        c.getCreatedAt(),
                        c.getPinned(),
                        c.getSelectedProjectId()
                ))
                .toList();
    }

    public Conversation pinConversation(Long conversationId) {

        Authentication authentication =
                SecurityContextHolder.getContext()
                        .getAuthentication();

        String userEmail = authentication.getName();


        Conversation conversation =
                conversationRepository
                        .findByIdAndUserEmail(conversationId, userEmail)
                        .orElseThrow(() ->
                                new ResourceNotFoundException("Conversation not found"));


        conversation.setPinned(true);

        return conversationRepository.save(conversation);
    }

    public Conversation unpinConversation(Long conversationId) {

        Authentication authentication =
                SecurityContextHolder.getContext()
                        .getAuthentication();

        String userEmail = authentication.getName();


        Conversation conversation =
                conversationRepository
                        .findByIdAndUserEmail(conversationId, userEmail)
                        .orElseThrow(() ->
                                new ResourceNotFoundException("Conversation not found"));


        conversation.setPinned(false);

        return conversationRepository.save(conversation);
    }

    public List<ConversationResponse> getFolderConversations(Long folderId) {

        Authentication authentication =
                SecurityContextHolder.getContext().getAuthentication();

        String email = authentication.getName();

        List<Conversation> conversations =
                conversationRepository
                        .findByFolderIdAndUserEmailOrderByCreatedAtDesc(
                                folderId,
                                email
                        );

        System.out.println("FolderId = " + folderId);
        System.out.println("Email = " + email);
        System.out.println("Conversations Found = " + conversations.size());

        return conversations.stream()
                .map(conversation -> new ConversationResponse(
                        conversation.getId(),
                        conversation.getTitle(),
                        conversation.getCreatedAt(),
                        conversation.getPinned(),
                        conversation.getSelectedProjectId()

                ))
                .toList();
    }

}