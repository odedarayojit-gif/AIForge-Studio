package com.aiforge.backend.auth;

import com.aiforge.backend.dto.*;
import com.aiforge.backend.entity.RefreshToken;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.exception.DuplicateResourceException;
import com.aiforge.backend.exception.UserNotFoundException;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.security.JwtService;
import com.aiforge.backend.service.RefreshTokenService;

import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.dao.DataIntegrityViolationException;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final RefreshTokenService refreshTokenService;


    public AuthService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            RefreshTokenService refreshTokenService
    ) {

        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.refreshTokenService = refreshTokenService;
    }


    // Register
    public UserResponse register(
            RegisterRequest request
    ) {

        String email =
                request.getEmail();


        if (
                email == null
                        || email.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Email is required."
            );
        }


        email =
                email
                        .trim()
                        .toLowerCase();


        if (
                userRepository
                        .findByEmail(email)
                        .isPresent()
        ) {

            throw new DuplicateResourceException(
                    "Email already exists"
            );
        }


        if (
                request.getName() == null
                        || request.getName().isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Name is required."
            );
        }


        if (
                request.getPassword() == null
                        || request.getPassword().isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Password is required."
            );
        }


        if (
                request.getPassword().length() < 8
        ) {

            throw new IllegalArgumentException(
                    "Password must be at least 8 characters long."
            );
        }


        User user =
                new User();


        user.setName(
                request.getName().trim()
        );


        user.setEmail(
                email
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

        } catch (DataIntegrityViolationException e) {

            throw new DuplicateResourceException(
                    "Email already exists"
            );
        }


        return new UserResponse(
                savedUser.getId(),
                savedUser.getName(),
                savedUser.getEmail()
        );
    }


    // Login
    public LoginResponse login(
            LoginRequest request
    ) {

        String email =
                request.getEmail();


        if (
                email == null
                        || email.isBlank()
        ) {

            throw new BadCredentialsException(
                    "Invalid email or password"
            );
        }


        email =
                email
                        .trim()
                        .toLowerCase();


        User user =
                userRepository
                        .findByEmail(email)
                        .orElseThrow(
                                () ->
                                        new BadCredentialsException(
                                                "Invalid email or password"
                                        )
                        );


        if (
                !passwordEncoder.matches(
                        request.getPassword(),
                        user.getPassword()
                )
        ) {

            throw new BadCredentialsException(
                    "Invalid email or password"
            );
        }


        String accessToken =
                jwtService.generateToken(
                        user.getEmail()
                );


        RefreshToken refreshToken =
                refreshTokenService
                        .createRefreshToken(
                                user.getEmail()
                        );


        return new LoginResponse(
                "Login Successful",
                accessToken,
                refreshToken.getToken()
        );
    }


    // Refresh Token
    public RefreshTokenResponse refreshToken(
            RefreshTokenRequest request
    ) {

        RefreshToken newRefreshToken =
                refreshTokenService
                        .rotateRefreshToken(
                                request.getRefreshToken()
                        );


        User user =
                newRefreshToken.getUser();


        String newAccessToken =
                jwtService.generateToken(
                        user.getEmail()
                );


        return new RefreshTokenResponse(
                newAccessToken,
                newRefreshToken.getToken()
        );
    }
    // Logout
    public String logout(
            String email
    ) {

        if (
                email == null
                        || email.isBlank()
        ) {

            throw new UserNotFoundException(
                    "User not found"
            );
        }


        email =
                email
                        .trim()
                        .toLowerCase();


        User user =
                userRepository
                        .findByEmail(email)
                        .orElseThrow(
                                () ->
                                        new UserNotFoundException(
                                                "User not found"
                                        )
                        );


        refreshTokenService.deleteByUser(
                user
        );


        return "Logout Successful";
    }
}