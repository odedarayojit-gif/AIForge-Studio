package com.aiforge.backend.service;

import com.aiforge.backend.dto.AdminStatsResponse;
import com.aiforge.backend.dto.AdminUserResponse;
import com.aiforge.backend.dto.UpdateUserRoleRequest;
import com.aiforge.backend.entity.*;
import com.aiforge.backend.exception.ResourceNotFoundException;
import com.aiforge.backend.repository.*;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import com.aiforge.backend.dto.AdminLogResponse;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
public class AdminService {

    private static final Logger log =
            LoggerFactory.getLogger(AdminService.class);


    private final UserRepository userRepository;
    private final ConversationRepository conversationRepository;
    private final MessageRepository messageRepository;
    private final DocumentRepository documentRepository;

    private final RefreshTokenRepository refreshTokenRepository;
    private final EmbeddingRepository embeddingRepository;
    private final DocumentChunkRepository documentChunkRepository;

    private final AuditLogRepository auditLogRepository;
    private final StorageService storageService;
    private final IdeConnectorRepository ideConnectorRepository;
    private final IdePairingCodeRepository idePairingCodeRepository;
    private final LiveIdeContextService liveIdeContextService;

    public AdminService(
            UserRepository userRepository,
            ConversationRepository conversationRepository,
            MessageRepository messageRepository,
            DocumentRepository documentRepository,
            RefreshTokenRepository refreshTokenRepository,
            EmbeddingRepository embeddingRepository,
            DocumentChunkRepository documentChunkRepository,
            AuditLogRepository auditLogRepository,
            StorageService storageService,
            IdeConnectorRepository ideConnectorRepository,
            IdePairingCodeRepository idePairingCodeRepository,
            LiveIdeContextService liveIdeContextService
    ) {

        this.userRepository = userRepository;
        this.conversationRepository = conversationRepository;
        this.messageRepository = messageRepository;
        this.documentRepository = documentRepository;

        this.refreshTokenRepository = refreshTokenRepository;
        this.embeddingRepository = embeddingRepository;
        this.documentChunkRepository = documentChunkRepository;

        this.auditLogRepository = auditLogRepository;
        this.storageService = storageService;
        this.ideConnectorRepository = ideConnectorRepository;
        this.idePairingCodeRepository = idePairingCodeRepository;
        this.liveIdeContextService = liveIdeContextService;
    }

    // Dashboard Stats

    public AdminStatsResponse getStats() {

        long totalUsers =
                userRepository.count();

        long totalConversations =
                conversationRepository.count();

        long totalMessages =
                messageRepository.count();

        long totalDocuments =
                documentRepository.count();


        return new AdminStatsResponse(
                totalUsers,
                totalConversations,
                totalMessages,
                totalDocuments
        );
    }


    public Page<AdminLogResponse> getAuditLogs(
            int page,
            int size
    ) {

        Pageable pageable =
                PageRequest.of(page, size);


        return auditLogRepository
                .findAllByOrderByCreatedAtDesc(pageable)
                .map(log ->
                        new AdminLogResponse(
                                log.getId(),
                                log.getAction(),
                                log.getAdminEmail(),
                                log.getTarget(),
                                log.getCreatedAt()
                        )
                );
    }

    public Page<AdminLogResponse> searchAuditLogs(
            String keyword,
            int page,
            int size
    ) {

        Pageable pageable =
                PageRequest.of(page, size);


        return auditLogRepository
                .findByActionContainingIgnoreCaseOrAdminEmailContainingIgnoreCaseOrTargetContainingIgnoreCase(
                        keyword,
                        keyword,
                        keyword,
                        pageable
                )
                .map(log ->
                        new AdminLogResponse(
                                log.getId(),
                                log.getAction(),
                                log.getAdminEmail(),
                                log.getTarget(),
                                log.getCreatedAt()
                        )
                );
    }

    // Get All Users

    public List<AdminUserResponse> getUsers() {

        return userRepository.findAll()
                .stream()
                .map(user ->
                        new AdminUserResponse(
                                user.getId(),
                                user.getName(),
                                user.getEmail(),
                                user.getRole().name()
                        )
                )
                .toList();
    }




    // Update Role

    public AdminUserResponse updateUserRole(
            Long userId,
            UpdateUserRoleRequest request
    ) {


        User user =
                userRepository.findById(userId)
                        .orElseThrow(() ->
                                new ResourceNotFoundException(
                                        "User not found"
                                )
                        );

        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();


        String currentAdminEmail =
                authentication.getName();


        if (
                user.getEmail()
                        .equalsIgnoreCase(
                                currentAdminEmail
                        )
        ) {

            throw new SecurityException(
                    "You cannot change your own admin role."
            );
        }

        if (
                request == null
                        || request.getRole() == null
                        || request.getRole().isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Role is required."
            );
        }

        Role role;

        try {

            role =
                    Role.valueOf(
                            request.getRole()
                                    .trim()
                                    .toUpperCase()
                    );

        } catch (Exception e) {

            throw new IllegalArgumentException(
                    "Role must be USER or ADMIN"
            );
        }

        if (
                user.getRole() == Role.ADMIN
                        && role == Role.USER
                        && userRepository.countByRole(Role.ADMIN) <= 1
        ) {

            throw new SecurityException(
                    "The last admin cannot be demoted."
            );
        }



        user.setRole(role);


        User updatedUser =
                userRepository.save(user);



        saveAuditLog(
                "UPDATE_ROLE",
                user.getEmail()
                        + " -> "
                        + role.name()
        );



        return new AdminUserResponse(
                updatedUser.getId(),
                updatedUser.getName(),
                updatedUser.getEmail(),
                updatedUser.getRole().name()
        );
    }




    // Delete User

    @Transactional
    public String deleteUser(Long userId) {

        User user =
                userRepository
                        .findById(userId)
                        .orElseThrow(
                                () ->
                                        new ResourceNotFoundException(
                                                "User not found"
                                        )
                        );


        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();


        String currentAdminEmail =
                authentication.getName();


        if (
                user.getEmail()
                        .equalsIgnoreCase(
                                currentAdminEmail
                        )
        ) {

            throw new SecurityException(
                    "You cannot delete your own admin account."
            );
        }


        if (
                user.getRole() == Role.ADMIN
                        && userRepository.countByRole(
                        Role.ADMIN
                ) <= 1
        ) {

            throw new SecurityException(
                    "The last admin cannot be deleted."
            );
        }

        ideConnectorRepository.deleteByUser(user);

        idePairingCodeRepository.deleteByUser(user);


        // ========================================
        // GET DOCUMENTS BEFORE DB DELETE
        // ========================================

        List<Document> documents =
                documentRepository
                        .findByUserEmailOrderByUploadedAtDesc(
                                user.getEmail()
                        );


        List<String> documentFilePaths =
                documents
                        .stream()
                        .map(Document::getFilePath)
                        .filter(path ->
                                path != null
                                        && !path.isBlank()
                        )
                        .distinct()
                        .toList();


        // ========================================
        // DELETE REFRESH TOKEN
        // ========================================

        refreshTokenRepository
                .deleteByUser(
                        user
                );


        // ========================================
        // DELETE EMBEDDINGS
        // ========================================

        embeddingRepository
                .deleteByUserEmail(
                        user.getEmail()
                );


        // ========================================
        // DELETE CONVERSATIONS
        // ========================================

        conversationRepository
                .deleteByUserEmail(
                        user.getEmail()
                );


        // ========================================
        // DELETE DOCUMENT CHUNKS
        // ========================================

        for (Document document : documents) {

            documentChunkRepository
                    .deleteByDocument(
                            document
                    );
        }


        // ========================================
        // DELETE DOCUMENT DATABASE RECORDS
        // ========================================

        documentRepository
                .deleteByUserEmail(
                        user.getEmail()
                );


        // ========================================
        // AUDIT LOG
        // ========================================

        saveAuditLog(
                "DELETE_USER",
                user.getEmail()
        );


        // ========================================
        // DELETE USER
        // ========================================

        userRepository.delete(
                user
        );

        if (TransactionSynchronizationManager.isSynchronizationActive()) {

            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {

                        @Override
                        public void afterCommit() {
                            liveIdeContextService.removeUserContexts(
                                    user.getEmail()
                            );
                        }
                    }
            );
        }

        // ========================================
        // PHYSICAL FILE CLEANUP
        // ONLY AFTER DATABASE COMMIT SUCCESS
        // ========================================

        if (
                !documentFilePaths.isEmpty()
                        && TransactionSynchronizationManager
                        .isSynchronizationActive()
        ) {

            TransactionSynchronizationManager
                    .registerSynchronization(
                            new TransactionSynchronization() {

                                @Override
                                public void afterCommit() {

                                    for (
                                            String filePath :
                                            documentFilePaths
                                    ) {

                                        try {

                                            storageService
                                                    .deleteFile(
                                                            filePath
                                                    );

                                        } catch (Exception e) {

                                            log.warn(
                                                    "Failed to clean up a document file after admin user deletion."
                                            );
                                        }
                                    }
                                }
                            }
                    );
        }


        return "User deleted successfully";
    }



    // Audit Log Helper

    private void saveAuditLog(
            String action,
            String target
    ) {


        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();



        AuditLog auditLog =
                new AuditLog();


        auditLog.setAdminEmail(
                authentication.getName()
        );


        auditLog.setAction(action);


        auditLog.setTarget(target);


        auditLog.setCreatedAt(
                LocalDateTime.now()
        );


        auditLogRepository.save(auditLog);

    }

}