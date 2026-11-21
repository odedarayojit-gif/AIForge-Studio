package com.aiforge.backend.service;

import com.aiforge.backend.dto.UpdateUserRequest;
import com.aiforge.backend.dto.UserRegisterRequest;
import com.aiforge.backend.dto.UserResponse;

import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;

import com.aiforge.backend.exception.UserNotFoundException;

import com.aiforge.backend.repository.UserRepository;

import org.springframework.dao.DataIntegrityViolationException;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import org.springframework.stereotype.Service;

import java.util.List;


@Service
public class UserService {


    private final UserRepository userRepository;

    private final PasswordEncoder passwordEncoder;


    public UserService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder
    ) {

        this.userRepository =
                userRepository;

        this.passwordEncoder =
                passwordEncoder;
    }


    // ========================================
    // REGISTER USER
    // ========================================

    public UserResponse register(
            UserRegisterRequest request
    ) {

        if (request == null) {

            throw new IllegalArgumentException(
                    "Request is required."
            );
        }


        String requestedEmail =
                normalizeAndValidateEmail(
                        request.getEmail()
                );


        String normalizedName =
                normalizeAndValidateName(
                        request.getName()
                );


        validateRequiredPassword(
                request.getPassword()
        );


        ensureEmailAvailable(
                requestedEmail
        );


        User user =
                new User();


        user.setName(
                normalizedName
        );


        user.setEmail(
                requestedEmail
        );


        user.setPassword(
                passwordEncoder.encode(
                        request.getPassword()
                )
        );


        user.setRole(
                Role.USER
        );


        User savedUser;


        try {

            savedUser =
                    userRepository.save(
                            user
                    );

        } catch (
                DataIntegrityViolationException e
        ) {

            throw new IllegalArgumentException(
                    "Email is already in use."
            );
        }


        return toResponse(
                savedUser
        );
    }


    // ========================================
    // GET ALL USERS
    // ========================================

    public List<UserResponse> getAllUsers() {

        return userRepository
                .findAll()
                .stream()
                .map(
                        this::toResponse
                )
                .toList();
    }


    // ========================================
    // GET USER BY ID
    // ========================================

    public UserResponse getUserById(
            Long id
    ) {

        User user =
                getAuthenticatedUser();


        ensureSameUser(
                user,
                id,
                "You are not allowed to access this user."
        );


        return toResponse(
                user
        );
    }


    // ========================================
    // UPDATE USER
    // ========================================

    public UserResponse updateUser(
            Long id,
            UpdateUserRequest request
    ) {

        if (request == null) {

            throw new IllegalArgumentException(
                    "Request is required."
            );
        }


        User user =
                getAuthenticatedUser();


        ensureSameUser(
                user,
                id,
                "You are not allowed to update this user."
        );


        String normalizedName =
                normalizeAndValidateName(
                        request.getName()
                );


        user.setName(
                normalizedName
        );


        // Password optional hai.
        // Agar null/blank hai to existing
        // password unchanged rahega.

        if (
                request.getPassword() != null
                        &&
                        !request.getPassword().isBlank()
        ) {

            validateRequiredPassword(
                    request.getPassword()
            );


            user.setPassword(
                    passwordEncoder.encode(
                            request.getPassword()
                    )
            );
        }


        User updatedUser =
                userRepository.save(
                        user
                );


        /*
         * IMPORTANT:
         *
         * Email yahan update nahi kar rahe.
         *
         * Current JWT subject email hai.
         * Agar email yahin change kiya to current
         * JWT purane email ko point karega.
         *
         * Email change later dedicated secure
         * endpoint se hoga with re-authentication
         * and new tokens.
         */


        return toResponse(
                updatedUser
        );
    }


    // ========================================
    // DELETE USER
    // ========================================

    public String deleteUser(
            Long id
    ) {

        User user =
                getAuthenticatedUser();


        ensureSameUser(
                user,
                id,
                "You are not allowed to delete this user."
        );


        userRepository.delete(
                user
        );


        return "User deleted successfully";
    }


    // ========================================
    // CURRENT USER PROFILE
    // ========================================

    public UserResponse getCurrentUserProfile() {

        User user =
                getAuthenticatedUser();


        return toResponse(
                user
        );
    }


    // ========================================
    // AUTHENTICATED USER
    // ========================================

    private User getAuthenticatedUser() {

        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();


        if (
                authentication == null
                        ||
                        !authentication.isAuthenticated()
                        ||
                        "anonymousUser".equals(
                                authentication.getPrincipal()
                        )
        ) {

            throw new SecurityException(
                    "User is not authenticated."
            );
        }


        String email =
                authentication.getName();


        if (
                email == null
                        ||
                        email.isBlank()
        ) {

            throw new SecurityException(
                    "Authenticated user email is missing."
            );
        }


        String normalizedEmail =
                normalizeAndValidateEmail(
                        email
                );


        return userRepository
                .findByEmail(
                        normalizedEmail
                )
                .orElseThrow(
                        () ->
                                new UserNotFoundException(
                                        "User not found"
                                )
                );
    }


    // ========================================
    // OWNERSHIP CHECK
    // ========================================

    private void ensureSameUser(
            User authenticatedUser,
            Long requestedUserId,
            String message
    ) {

        if (
                requestedUserId == null
                        ||
                        !authenticatedUser
                                .getId()
                                .equals(
                                        requestedUserId
                                )
        ) {

            throw new SecurityException(
                    message
            );
        }
    }


    // ========================================
    // PASSWORD VALIDATION
    // ========================================

    private void validateRequiredPassword(
            String password
    ) {

        if (
                password == null
                        ||
                        password.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Password is required."
            );
        }


        if (
                password.length() < 8
        ) {

            throw new IllegalArgumentException(
                    "Password must be at least 8 characters long."
            );
        }
    }


    // ========================================
    // NAME VALIDATION
    // ========================================

    private String normalizeAndValidateName(
            String name
    ) {

        if (
                name == null
                        ||
                        name.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Name is required."
            );
        }


        return name.trim();
    }


    // ========================================
    // EMAIL VALIDATION
    // ========================================

    private String normalizeAndValidateEmail(
            String email
    ) {

        if (
                email == null
                        ||
                        email.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Email is required."
            );
        }


        return email
                .trim()
                .toLowerCase();
    }


    // ========================================
    // DUPLICATE EMAIL
    // ========================================

    private void ensureEmailAvailable(
            String email
    ) {

        if (
                userRepository
                        .findByEmail(
                                email
                        )
                        .isPresent()
        ) {

            throw new IllegalArgumentException(
                    "Email is already in use."
            );
        }
    }


    // ========================================
    // DTO MAPPER
    // ========================================

    private UserResponse toResponse(
            User user
    ) {

        return new UserResponse(
                user.getId(),
                user.getName(),
                user.getEmail()
        );
    }
}