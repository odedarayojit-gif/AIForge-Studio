package com.aiforge.backend.service;

import com.aiforge.backend.dto.UpdateUserRequest;
import com.aiforge.backend.dto.UserRegisterRequest;
import com.aiforge.backend.dto.UserResponse;

import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;

import com.aiforge.backend.exception.UserNotFoundException;

import com.aiforge.backend.repository.UserRepository;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.dao.DataIntegrityViolationException;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;


class UserServiceTest {


    private UserRepository userRepository;

    private PasswordEncoder passwordEncoder;

    private UserService service;


    // ========================================
    // SETUP
    // ========================================

    @BeforeEach
    void setUp() {

        userRepository =
                mock(UserRepository.class);

        passwordEncoder =
                mock(PasswordEncoder.class);

        service =
                new UserService(
                        userRepository,
                        passwordEncoder
                );
    }


    @AfterEach
    void cleanupSecurityContext() {

        SecurityContextHolder
                .clearContext();
    }


    // ========================================
    // HELPERS
    // ========================================

    private void authenticateAs(
            String email
    ) {

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(
                        email,
                        null,
                        List.of()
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
            String email
    ) {

        return new User(
                id,
                name,
                email,
                "encoded-password",
                Role.USER
        );
    }


    // ========================================
    // REGISTER
    // ========================================

    @Test
    void shouldRegisterUserSuccessfully() {

        when(
                userRepository.findByEmail(
                        "test@example.com"
                )
        ).thenReturn(
                Optional.empty()
        );


        when(
                passwordEncoder.encode(
                        "Password123"
                )
        ).thenReturn(
                "encoded-password"
        );


        when(
                userRepository.save(
                        any(User.class)
                )
        ).thenAnswer(
                invocation -> {

                    User user =
                            invocation.getArgument(0);

                    user.setId(
                            1L
                    );

                    return user;
                }
        );


        UserRegisterRequest request =
                new UserRegisterRequest(
                        "Test User",
                        "test@example.com",
                        "Password123"
                );


        UserResponse response =
                service.register(
                        request
                );


        assertEquals(
                1L,
                response.getId()
        );

        assertEquals(
                "Test User",
                response.getName()
        );

        assertEquals(
                "test@example.com",
                response.getEmail()
        );


        verify(
                passwordEncoder
        ).encode(
                "Password123"
        );


        verify(
                userRepository
        ).save(
                any(User.class)
        );
    }


    @Test
    void shouldNormalizeEmailDuringRegistration() {

        when(
                userRepository.findByEmail(
                        "test@email.com"
                )
        ).thenReturn(
                Optional.empty()
        );


        when(
                passwordEncoder.encode(
                        "Password123"
                )
        ).thenReturn(
                "encoded-password"
        );


        when(
                userRepository.save(
                        any(User.class)
                )
        ).thenAnswer(
                invocation -> {

                    User user =
                            invocation.getArgument(0);

                    user.setId(
                            1L
                    );

                    return user;
                }
        );


        UserRegisterRequest request =
                new UserRegisterRequest();

        request.setName(
                "Test User"
        );

        request.setEmail(
                "  Test@Email.com  "
        );

        request.setPassword(
                "Password123"
        );


        UserResponse response =
                service.register(
                        request
                );


        assertEquals(
                "test@email.com",
                response.getEmail()
        );
    }


    @Test
    void shouldTrimNameDuringRegistration() {

        when(
                userRepository.findByEmail(
                        "test@example.com"
                )
        ).thenReturn(
                Optional.empty()
        );


        when(
                passwordEncoder.encode(
                        "Password123"
                )
        ).thenReturn(
                "encoded-password"
        );


        when(
                userRepository.save(
                        any(User.class)
                )
        ).thenAnswer(
                invocation -> {

                    User user =
                            invocation.getArgument(0);

                    user.setId(
                            1L
                    );

                    return user;
                }
        );


        UserRegisterRequest request =
                new UserRegisterRequest(
                        "   Test User   ",
                        "test@example.com",
                        "Password123"
                );


        UserResponse response =
                service.register(
                        request
                );


        assertEquals(
                "Test User",
                response.getName()
        );
    }


    @Test
    void shouldRejectDuplicateEmailDuringRegistration() {

        User existingUser =
                createUser(
                        1L,
                        "Existing User",
                        "used@example.com"
                );


        when(
                userRepository.findByEmail(
                        "used@example.com"
                )
        ).thenReturn(
                Optional.of(existingUser)
        );


        UserRegisterRequest request =
                new UserRegisterRequest(
                        "New User",
                        "used@example.com",
                        "Password123"
                );


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.register(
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


    @Test
    void shouldHandleRegistrationDatabaseConstraintCleanly() {

        when(
                userRepository.findByEmail(
                        "new@example.com"
                )
        ).thenReturn(
                Optional.empty()
        );


        when(
                passwordEncoder.encode(
                        "Password123"
                )
        ).thenReturn(
                "encoded-password"
        );


        when(
                userRepository.save(
                        any(User.class)
                )
        ).thenThrow(
                new DataIntegrityViolationException(
                        "duplicate email"
                )
        );


        UserRegisterRequest request =
                new UserRegisterRequest(
                        "New User",
                        "new@example.com",
                        "Password123"
                );


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.register(
                                request
                        )
        );
    }


    @Test
    void shouldRejectRegistrationWhenRequestIsNull() {

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.register(
                                null
                        )
        );
    }


    @Test
    void shouldRejectRegistrationWhenNameIsBlank() {

        UserRegisterRequest request =
                new UserRegisterRequest(
                        "   ",
                        "test@example.com",
                        "Password123"
                );


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.register(
                                request
                        )
        );
    }


    @Test
    void shouldRejectRegistrationWhenPasswordIsBlank() {

        UserRegisterRequest request =
                new UserRegisterRequest(
                        "Test User",
                        "test@example.com",
                        "   "
                );


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.register(
                                request
                        )
        );
    }


    @Test
    void shouldRejectRegistrationWhenPasswordIsTooShort() {

        UserRegisterRequest request =
                new UserRegisterRequest(
                        "Test User",
                        "test@example.com",
                        "1234567"
                );


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.register(
                                request
                        )
        );
    }


    // ========================================
    // PROFILE
    // ========================================

    @Test
    void shouldReturnCurrentUserProfile() {

        authenticateAs(
                "profile@example.com"
        );


        User user =
                createUser(
                        1L,
                        "Profile User",
                        "profile@example.com"
                );


        when(
                userRepository.findByEmail(
                        "profile@example.com"
                )
        ).thenReturn(
                Optional.of(user)
        );


        UserResponse response =
                service.getCurrentUserProfile();


        assertEquals(
                1L,
                response.getId()
        );

        assertEquals(
                "Profile User",
                response.getName()
        );

        assertEquals(
                "profile@example.com",
                response.getEmail()
        );
    }


    @Test
    void shouldNormalizeAuthenticatedUserEmailBeforeLookup() {

        authenticateAs(
                "  Test@Email.com  "
        );


        User user =
                createUser(
                        1L,
                        "Test User",
                        "test@email.com"
                );


        when(
                userRepository.findByEmail(
                        "test@email.com"
                )
        ).thenReturn(
                Optional.of(user)
        );


        UserResponse response =
                service.getCurrentUserProfile();


        assertEquals(
                "test@email.com",
                response.getEmail()
        );
    }


    @Test
    void shouldRejectProfileWhenUserIsNotAuthenticated() {

        SecurityContextHolder
                .clearContext();


        assertThrows(
                SecurityException.class,
                service::getCurrentUserProfile
        );
    }


    @Test
    void shouldRejectProfileWhenAuthenticatedUserDoesNotExist() {

        authenticateAs(
                "missing@example.com"
        );


        when(
                userRepository.findByEmail(
                        "missing@example.com"
                )
        ).thenReturn(
                Optional.empty()
        );


        assertThrows(
                UserNotFoundException.class,
                service::getCurrentUserProfile
        );
    }


    @Test
    void shouldRejectAnonymousUserProfileAccess() {

        authenticateAs(
                "anonymousUser"
        );


        assertThrows(
                SecurityException.class,
                service::getCurrentUserProfile
        );
    }


    @Test
    void shouldRejectAuthenticatedUserWhenEmailIsMissing() {

        authenticateAs(
                ""
        );


        assertThrows(
                SecurityException.class,
                service::getCurrentUserProfile
        );
    }


    // ========================================
    // UPDATE USER
    // ========================================

    @Test
    void shouldUpdateNameWithoutChangingPassword() {

        authenticateAs(
                "user@example.com"
        );


        User currentUser =
                createUser(
                        1L,
                        "Old User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(currentUser)
        );


        when(
                userRepository.save(
                        currentUser
                )
        ).thenReturn(
                currentUser
        );


        UpdateUserRequest request =
                new UpdateUserRequest(
                        "Updated User",
                        null
                );


        UserResponse response =
                service.updateUser(
                        1L,
                        request
                );


        assertEquals(
                "Updated User",
                response.getName()
        );


        assertEquals(
                "user@example.com",
                response.getEmail()
        );


        assertEquals(
                "encoded-password",
                currentUser.getPassword()
        );


        verify(
                passwordEncoder,
                never()
        ).encode(
                anyString()
        );
    }


    @Test
    void shouldUpdatePasswordWhenProvided() {

        authenticateAs(
                "user@example.com"
        );


        User currentUser =
                createUser(
                        1L,
                        "Old User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(currentUser)
        );


        when(
                passwordEncoder.encode(
                        "NewPassword123"
                )
        ).thenReturn(
                "new-encoded-password"
        );


        when(
                userRepository.save(
                        currentUser
                )
        ).thenReturn(
                currentUser
        );


        UpdateUserRequest request =
                new UpdateUserRequest(
                        "Updated User",
                        "NewPassword123"
                );


        service.updateUser(
                1L,
                request
        );


        assertEquals(
                "new-encoded-password",
                currentUser.getPassword()
        );


        verify(
                passwordEncoder
        ).encode(
                "NewPassword123"
        );
    }


    @Test
    void shouldKeepExistingPasswordWhenBlankPasswordProvided() {

        authenticateAs(
                "user@example.com"
        );


        User currentUser =
                createUser(
                        1L,
                        "Old User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(currentUser)
        );


        when(
                userRepository.save(
                        currentUser
                )
        ).thenReturn(
                currentUser
        );


        UpdateUserRequest request =
                new UpdateUserRequest(
                        "Updated User",
                        "   "
                );


        UserResponse response =
                service.updateUser(
                        1L,
                        request
                );


        assertEquals(
                "Updated User",
                response.getName()
        );


        assertEquals(
                "encoded-password",
                currentUser.getPassword()
        );


        verify(
                passwordEncoder,
                never()
        ).encode(
                anyString()
        );
    }


    @Test
    void shouldTrimNameDuringUpdate() {

        authenticateAs(
                "user@example.com"
        );


        User currentUser =
                createUser(
                        1L,
                        "Old User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(currentUser)
        );


        when(
                userRepository.save(
                        currentUser
                )
        ).thenReturn(
                currentUser
        );


        UpdateUserRequest request =
                new UpdateUserRequest(
                        "   Updated User   ",
                        null
                );


        UserResponse response =
                service.updateUser(
                        1L,
                        request
                );


        assertEquals(
                "Updated User",
                response.getName()
        );
    }


    @Test
    void shouldRejectUpdateWhenNameIsBlank() {

        authenticateAs(
                "user@example.com"
        );


        User currentUser =
                createUser(
                        1L,
                        "Old User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(currentUser)
        );


        UpdateUserRequest request =
                new UpdateUserRequest(
                        "   ",
                        null
                );


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.updateUser(
                                1L,
                                request
                        )
        );
    }


    @Test
    void shouldRejectUpdateWhenPasswordIsTooShort() {

        authenticateAs(
                "user@example.com"
        );


        User currentUser =
                createUser(
                        1L,
                        "Old User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(currentUser)
        );


        UpdateUserRequest request =
                new UpdateUserRequest(
                        "Updated User",
                        "1234567"
                );


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.updateUser(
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


    @Test
    void shouldRejectUpdateWhenRequestIsNull() {

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.updateUser(
                                1L,
                                null
                        )
        );
    }


    @Test
    void shouldRejectUpdatingAnotherUser() {

        authenticateAs(
                "user@example.com"
        );


        User currentUser =
                createUser(
                        1L,
                        "User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(currentUser)
        );


        UpdateUserRequest request =
                new UpdateUserRequest(
                        "Updated User",
                        null
                );


        assertThrows(
                SecurityException.class,
                () ->
                        service.updateUser(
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


    @Test
    void shouldKeepEmailUnchangedDuringProfileUpdate() {

        authenticateAs(
                "user@example.com"
        );


        User currentUser =
                createUser(
                        1L,
                        "Old User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(currentUser)
        );


        when(
                userRepository.save(
                        currentUser
                )
        ).thenReturn(
                currentUser
        );


        UpdateUserRequest request =
                new UpdateUserRequest(
                        "Updated User",
                        null
                );


        UserResponse response =
                service.updateUser(
                        1L,
                        request
                );


        assertEquals(
                "user@example.com",
                response.getEmail()
        );


        assertEquals(
                "user@example.com",
                currentUser.getEmail()
        );
    }


    // ========================================
    // GET USER BY ID
    // ========================================

    @Test
    void shouldReturnAuthenticatedUserById() {

        authenticateAs(
                "user@example.com"
        );


        User user =
                createUser(
                        1L,
                        "Test User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(user)
        );


        UserResponse response =
                service.getUserById(
                        1L
                );


        assertEquals(
                1L,
                response.getId()
        );

        assertEquals(
                "Test User",
                response.getName()
        );
    }


    @Test
    void shouldRejectAccessingAnotherUserById() {

        authenticateAs(
                "user@example.com"
        );


        User user =
                createUser(
                        1L,
                        "Test User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(user)
        );


        assertThrows(
                SecurityException.class,
                () ->
                        service.getUserById(
                                2L
                        )
        );
    }


    // ========================================
    // DELETE USER
    // ========================================

    @Test
    void shouldDeleteAuthenticatedUser() {

        authenticateAs(
                "user@example.com"
        );


        User user =
                createUser(
                        1L,
                        "Test User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(user)
        );


        String result =
                service.deleteUser(
                        1L
                );


        assertEquals(
                "User deleted successfully",
                result
        );


        verify(
                userRepository
        ).delete(
                user
        );
    }


    @Test
    void shouldRejectDeletingAnotherUser() {

        authenticateAs(
                "user@example.com"
        );


        User user =
                createUser(
                        1L,
                        "Test User",
                        "user@example.com"
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(user)
        );


        assertThrows(
                SecurityException.class,
                () ->
                        service.deleteUser(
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
    // GET ALL USERS
    // ========================================

    @Test
    void shouldReturnAllUsers() {

        User user1 =
                createUser(
                        1L,
                        "User One",
                        "one@example.com"
                );


        User user2 =
                createUser(
                        2L,
                        "User Two",
                        "two@example.com"
                );


        when(
                userRepository.findAll()
        ).thenReturn(
                List.of(
                        user1,
                        user2
                )
        );


        List<UserResponse> response =
                service.getAllUsers();


        assertEquals(
                2,
                response.size()
        );


        assertEquals(
                "one@example.com",
                response.get(0).getEmail()
        );


        assertEquals(
                "two@example.com",
                response.get(1).getEmail()
        );
    }
}