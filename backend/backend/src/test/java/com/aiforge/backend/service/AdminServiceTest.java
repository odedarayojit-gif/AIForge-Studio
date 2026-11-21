package com.aiforge.backend.service;

import com.aiforge.backend.dto.UpdateUserRoleRequest;
import com.aiforge.backend.entity.Document;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.mockito.Mock;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;



class AdminServiceTest {

    private UserRepository userRepository;
    private ConversationRepository conversationRepository;
    private MessageRepository messageRepository;
    private DocumentRepository documentRepository;
    private RefreshTokenRepository refreshTokenRepository;
    private EmbeddingRepository embeddingRepository;
    private DocumentChunkRepository documentChunkRepository;
    private AuditLogRepository auditLogRepository;
    private StorageService storageService;

    private IdeConnectorRepository ideConnectorRepository;
    private IdePairingCodeRepository idePairingCodeRepository;
    private LiveIdeContextService liveIdeContextService;

    private AdminService adminService;


    // ========================================
    // SETUP
    // ========================================

    @BeforeEach
    void setUp() {

        userRepository =
                mock(UserRepository.class);

        conversationRepository =
                mock(ConversationRepository.class);

        messageRepository =
                mock(MessageRepository.class);

        documentRepository =
                mock(DocumentRepository.class);

        refreshTokenRepository =
                mock(RefreshTokenRepository.class);

        embeddingRepository =
                mock(EmbeddingRepository.class);

        documentChunkRepository =
                mock(DocumentChunkRepository.class);

        auditLogRepository =
                mock(AuditLogRepository.class);

        storageService =
                mock(StorageService.class);

        ideConnectorRepository =
                mock(IdeConnectorRepository.class);

        idePairingCodeRepository =
                mock(IdePairingCodeRepository.class);

        liveIdeContextService =
                mock(LiveIdeContextService.class);


        adminService =
                new AdminService(
                        userRepository,
                        conversationRepository,
                        messageRepository,
                        documentRepository,
                        refreshTokenRepository,
                        embeddingRepository,
                        documentChunkRepository,
                        auditLogRepository,
                        storageService,
                        ideConnectorRepository,
                        idePairingCodeRepository,
                        liveIdeContextService
                );
    }


    @AfterEach
    void tearDown() {

        SecurityContextHolder
                .clearContext();


        if (
                TransactionSynchronizationManager
                        .isSynchronizationActive()
        ) {

            TransactionSynchronizationManager
                    .clearSynchronization();
        }
    }


    // ========================================
    // HELPERS
    // ========================================

    private void authenticateAs(
            String email
    ) {

        Authentication authentication =
                mock(Authentication.class);


        when(
                authentication.getName()
        ).thenReturn(
                email
        );


        when(
                authentication.isAuthenticated()
        ).thenReturn(
                true
        );


        SecurityContextHolder
                .getContext()
                .setAuthentication(
                        authentication
                );
    }


    private User createUser(
            Long id,
            String name,
            String email,
            Role role
    ) {

        User user =
                new User();


        user.setId(id);
        user.setName(name);
        user.setEmail(email);
        user.setPassword(
                "encoded-password"
        );
        user.setRole(role);


        return user;
    }


    private Document createDocument(
            Long id,
            String fileName,
            String filePath,
            String userEmail
    ) {

        Document document =
                new Document();


        document.setId(id);
        document.setFileName(fileName);
        document.setFilePath(filePath);
        document.setUserEmail(userEmail);

        document.setUploadedAt(
                LocalDateTime.now()
        );

        document.setFileType(
                "application/pdf"
        );

        document.setFileSize(
                1000L
        );


        return document;
    }


    private void triggerAfterCommit() {

        List<TransactionSynchronization> synchronizations =
                TransactionSynchronizationManager
                        .getSynchronizations();


        for (
                TransactionSynchronization synchronization :
                synchronizations
        ) {

            synchronization.afterCommit();
        }
    }


    // ========================================
    // TEST 1
    // ADMIN CANNOT CHANGE OWN ROLE
    // ========================================

    @Test
    void shouldRejectAdminChangingOwnRole() {

        authenticateAs(
                "admin@example.com"
        );


        User admin =
                createUser(
                        1L,
                        "Admin",
                        "admin@example.com",
                        Role.ADMIN
                );


        when(
                userRepository.findById(1L)
        ).thenReturn(
                Optional.of(admin)
        );


        UpdateUserRoleRequest request =
                mock(
                        UpdateUserRoleRequest.class
                );


        when(
                request.getRole()
        ).thenReturn(
                "USER"
        );


        assertThrows(
                SecurityException.class,
                () ->
                        adminService
                                .updateUserRole(
                                        1L,
                                        request
                                )
        );


        verify(
                userRepository,
                never()
        ).save(
                any(User.class)
        );
    }


    // ========================================
    // TEST 2
    // ADMIN CANNOT DELETE OWN ACCOUNT
    // ========================================

    @Test
    void shouldRejectAdminDeletingOwnAccount() {

        authenticateAs(
                "admin@example.com"
        );


        User admin =
                createUser(
                        1L,
                        "Admin",
                        "admin@example.com",
                        Role.ADMIN
                );


        when(
                userRepository.findById(1L)
        ).thenReturn(
                Optional.of(admin)
        );


        assertThrows(
                SecurityException.class,
                () ->
                        adminService
                                .deleteUser(
                                        1L
                                )
        );


        verify(
                userRepository,
                never()
        ).delete(
                any(User.class)
        );
    }


    // ========================================
    // TEST 3
    // INVALID ROLE
    // ========================================

    @Test
    void shouldRejectInvalidRole() {

        authenticateAs(
                "admin@example.com"
        );


        User user =
                createUser(
                        2L,
                        "User",
                        "user@example.com",
                        Role.USER
                );


        when(
                userRepository.findById(2L)
        ).thenReturn(
                Optional.of(user)
        );


        UpdateUserRoleRequest request =
                mock(
                        UpdateUserRoleRequest.class
                );


        when(
                request.getRole()
        ).thenReturn(
                "SUPER_ADMIN"
        );


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        adminService
                                .updateUserRole(
                                        2L,
                                        request
                                )
        );


        verify(
                userRepository,
                never()
        ).save(
                any(User.class)
        );
    }


    // ========================================
    // TEST 4
    // BLANK ROLE
    // ========================================

    @Test
    void shouldRejectBlankRole() {

        authenticateAs(
                "admin@example.com"
        );


        User user =
                createUser(
                        2L,
                        "User",
                        "user@example.com",
                        Role.USER
                );


        when(
                userRepository.findById(2L)
        ).thenReturn(
                Optional.of(user)
        );


        UpdateUserRoleRequest request =
                mock(
                        UpdateUserRoleRequest.class
                );


        when(
                request.getRole()
        ).thenReturn(
                "   "
        );


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        adminService
                                .updateUserRole(
                                        2L,
                                        request
                                )
        );


        verify(
                userRepository,
                never()
        ).save(
                any(User.class)
        );
    }


    // ========================================
    // TEST 5
    // LAST ADMIN CANNOT BE DEMOTED
    // ========================================

    @Test
    void shouldRejectDemotingLastAdmin() {

        authenticateAs(
                "mainadmin@example.com"
        );


        User admin =
                createUser(
                        2L,
                        "Second Admin",
                        "secondadmin@example.com",
                        Role.ADMIN
                );


        when(
                userRepository.findById(2L)
        ).thenReturn(
                Optional.of(admin)
        );


        when(
                userRepository.countByRole(
                        Role.ADMIN
                )
        ).thenReturn(
                1L
        );


        UpdateUserRoleRequest request =
                mock(
                        UpdateUserRoleRequest.class
                );


        when(
                request.getRole()
        ).thenReturn(
                "USER"
        );


        assertThrows(
                SecurityException.class,
                () ->
                        adminService
                                .updateUserRole(
                                        2L,
                                        request
                                )
        );


        verify(
                userRepository,
                never()
        ).save(
                any(User.class)
        );
    }


    // ========================================
    // TEST 6
    // LAST ADMIN CANNOT BE DELETED
    // ========================================

    @Test
    void shouldRejectDeletingLastAdmin() {

        authenticateAs(
                "mainadmin@example.com"
        );


        User admin =
                createUser(
                        2L,
                        "Second Admin",
                        "secondadmin@example.com",
                        Role.ADMIN
                );


        when(
                userRepository.findById(2L)
        ).thenReturn(
                Optional.of(admin)
        );


        when(
                userRepository.countByRole(
                        Role.ADMIN
                )
        ).thenReturn(
                1L
        );


        assertThrows(
                SecurityException.class,
                () ->
                        adminService
                                .deleteUser(
                                        2L
                                )
        );


        verify(
                userRepository,
                never()
        ).delete(
                any(User.class)
        );
    }


    // ========================================
    // TEST 7
    // SUCCESSFUL USER DELETE
    // ========================================

    @Test
    void shouldDeleteNormalUserAndDatabaseData() {

        authenticateAs(
                "admin@example.com"
        );


        User user =
                createUser(
                        10L,
                        "User",
                        "user@example.com",
                        Role.USER
                );


        when(
                userRepository.findById(10L)
        ).thenReturn(
                Optional.of(user)
        );


        when(
                documentRepository
                        .findByUserEmailOrderByUploadedAtDesc(
                                "user@example.com"
                        )
        ).thenReturn(
                List.of()
        );


        String result =
                adminService.deleteUser(
                        10L
                );


        assertEquals(
                "User deleted successfully",
                result
        );


        verify(
                refreshTokenRepository
        ).deleteByUser(
                user
        );


        verify(
                embeddingRepository
        ).deleteByUserEmail(
                "user@example.com"
        );


        verify(
                conversationRepository
        ).deleteByUserEmail(
                "user@example.com"
        );


        verify(
                documentRepository
        ).deleteByUserEmail(
                "user@example.com"
        );


        verify(
                userRepository
        ).delete(
                user
        );


        verify(
                auditLogRepository
        ).save(
                any()
        );
    }


    // ========================================
    // TEST 8
    // DELETE DOCUMENT CHUNKS
    // ========================================

    @Test
    void shouldDeleteChunksForEveryUserDocument() {

        authenticateAs(
                "admin@example.com"
        );


        User user =
                createUser(
                        10L,
                        "User",
                        "user@example.com",
                        Role.USER
                );


        Document document1 =
                createDocument(
                        1L,
                        "one.pdf",
                        "uploads/one.pdf",
                        "user@example.com"
                );


        Document document2 =
                createDocument(
                        2L,
                        "two.pdf",
                        "uploads/two.pdf",
                        "user@example.com"
                );


        when(
                userRepository.findById(10L)
        ).thenReturn(
                Optional.of(user)
        );


        when(
                documentRepository
                        .findByUserEmailOrderByUploadedAtDesc(
                                "user@example.com"
                        )
        ).thenReturn(
                List.of(
                        document1,
                        document2
                )
        );


        adminService.deleteUser(
                10L
        );


        verify(
                documentChunkRepository
        ).deleteByDocument(
                document1
        );


        verify(
                documentChunkRepository
        ).deleteByDocument(
                document2
        );


        verify(
                documentRepository
        ).deleteByUserEmail(
                "user@example.com"
        );
    }


    // ========================================
    // TEST 9
    // PHYSICAL FILES DELETE ONLY AFTER COMMIT
    // ========================================

    @Test
    void shouldDeletePhysicalFilesAfterCommit()
            throws Exception {

        authenticateAs(
                "admin@example.com"
        );


        User user =
                createUser(
                        10L,
                        "User",
                        "user@example.com",
                        Role.USER
                );


        Document document1 =
                createDocument(
                        1L,
                        "one.pdf",
                        "uploads/one.pdf",
                        "user@example.com"
                );


        Document document2 =
                createDocument(
                        2L,
                        "two.pdf",
                        "uploads/two.pdf",
                        "user@example.com"
                );


        when(
                userRepository.findById(10L)
        ).thenReturn(
                Optional.of(user)
        );


        when(
                documentRepository
                        .findByUserEmailOrderByUploadedAtDesc(
                                "user@example.com"
                        )
        ).thenReturn(
                List.of(
                        document1,
                        document2
                )
        );


        TransactionSynchronizationManager
                .initSynchronization();


        adminService.deleteUser(
                10L
        );


        // Before commit physical file
        // delete nahi honi chahiye.

        verify(
                storageService,
                never()
        ).deleteFile(
                anyString()
        );


        // Simulate successful DB commit.

        triggerAfterCommit();


        verify(
                storageService
        ).deleteFile(
                "uploads/one.pdf"
        );


        verify(
                storageService
        ).deleteFile(
                "uploads/two.pdf"
        );
    }


    // ========================================
    // TEST 10
    // BLANK / NULL FILE PATH IGNORE
    // ========================================

    @Test
    void shouldIgnoreInvalidDocumentPaths()
            throws Exception {

        authenticateAs(
                "admin@example.com"
        );


        User user =
                createUser(
                        10L,
                        "User",
                        "user@example.com",
                        Role.USER
                );


        Document document1 =
                createDocument(
                        1L,
                        "one.pdf",
                        null,
                        "user@example.com"
                );


        Document document2 =
                createDocument(
                        2L,
                        "two.pdf",
                        "   ",
                        "user@example.com"
                );


        when(
                userRepository.findById(10L)
        ).thenReturn(
                Optional.of(user)
        );


        when(
                documentRepository
                        .findByUserEmailOrderByUploadedAtDesc(
                                "user@example.com"
                        )
        ).thenReturn(
                List.of(
                        document1,
                        document2
                )
        );


        TransactionSynchronizationManager
                .initSynchronization();


        adminService.deleteUser(
                10L
        );


        triggerAfterCommit();


        verify(
                storageService,
                never()
        ).deleteFile(
                anyString()
        );
    }


    // ========================================
    // TEST 11
    // DUPLICATE FILE PATH DELETE ONCE
    // ========================================

    @Test
    void shouldDeleteDuplicateFilePathOnlyOnce()
            throws Exception {

        authenticateAs(
                "admin@example.com"
        );


        User user =
                createUser(
                        10L,
                        "User",
                        "user@example.com",
                        Role.USER
                );


        Document document1 =
                createDocument(
                        1L,
                        "one.pdf",
                        "uploads/same.pdf",
                        "user@example.com"
                );


        Document document2 =
                createDocument(
                        2L,
                        "two.pdf",
                        "uploads/same.pdf",
                        "user@example.com"
                );


        when(
                userRepository.findById(10L)
        ).thenReturn(
                Optional.of(user)
        );


        when(
                documentRepository
                        .findByUserEmailOrderByUploadedAtDesc(
                                "user@example.com"
                        )
        ).thenReturn(
                List.of(
                        document1,
                        document2
                )
        );


        TransactionSynchronizationManager
                .initSynchronization();


        adminService.deleteUser(
                10L
        );


        triggerAfterCommit();


        verify(
                storageService,
                times(1)
        ).deleteFile(
                "uploads/same.pdf"
        );
    }


    // ========================================
    // TEST 12
    // FILE CLEANUP FAILURE DOES NOT BREAK
    // OTHER CLEANUP
    // ========================================

    @Test
    void shouldContinueCleanupWhenOneFileDeleteFails()
            throws Exception {

        authenticateAs(
                "admin@example.com"
        );


        User user =
                createUser(
                        10L,
                        "User",
                        "user@example.com",
                        Role.USER
                );


        Document document1 =
                createDocument(
                        1L,
                        "broken.pdf",
                        "uploads/broken.pdf",
                        "user@example.com"
                );


        Document document2 =
                createDocument(
                        2L,
                        "working.pdf",
                        "uploads/working.pdf",
                        "user@example.com"
                );


        when(
                userRepository.findById(10L)
        ).thenReturn(
                Optional.of(user)
        );


        when(
                documentRepository
                        .findByUserEmailOrderByUploadedAtDesc(
                                "user@example.com"
                        )
        ).thenReturn(
                List.of(
                        document1,
                        document2
                )
        );


        doThrow(
                new IOException(
                        "Simulated delete failure"
                )
        )
                .when(storageService)
                .deleteFile(
                        "uploads/broken.pdf"
                );


        TransactionSynchronizationManager
                .initSynchronization();


        String result =
                adminService.deleteUser(
                        10L
                );


        assertEquals(
                "User deleted successfully",
                result
        );


        // Database deletion already completed
        // before physical cleanup callback.

        verify(
                userRepository
        ).delete(
                user
        );


        // Simulate commit.

        assertDoesNotThrow(
                this::triggerAfterCommit
        );


        // First file failed, but second file
        // cleanup must still be attempted.

        verify(
                storageService
        ).deleteFile(
                "uploads/broken.pdf"
        );


        verify(
                storageService
        ).deleteFile(
                "uploads/working.pdf"
        );
    }
}