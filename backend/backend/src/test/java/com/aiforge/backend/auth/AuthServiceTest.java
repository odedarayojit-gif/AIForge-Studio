package com.aiforge.backend.auth;

import com.aiforge.backend.dto.*;
import com.aiforge.backend.entity.RefreshToken;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.security.JwtService;
import com.aiforge.backend.service.RefreshTokenService;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthServiceTest {

    private final UserRepository userRepository =
            mock(UserRepository.class);

    private final PasswordEncoder passwordEncoder =
            mock(PasswordEncoder.class);

    private final JwtService jwtService =
            mock(JwtService.class);

    private final RefreshTokenService refreshTokenService =
            mock(RefreshTokenService.class);


    private final AuthService authService =
            new AuthService(
                    userRepository,
                    passwordEncoder,
                    jwtService,
                    refreshTokenService
            );


    @Test
    void shouldRejectLoginWhenEmailDoesNotExist() {

        when(
                userRepository.findByEmail(
                        "missing@example.com"
                )
        ).thenReturn(
                Optional.empty()
        );


        LoginRequest request =
                new LoginRequest();

        request.setEmail(
                "missing@example.com"
        );

        request.setPassword(
                "Password123"
        );


        assertThrows(
                BadCredentialsException.class,
                () -> authService.login(request)
        );


        verify(
                passwordEncoder,
                never()
        ).matches(
                anyString(),
                anyString()
        );
    }


    @Test
    void shouldRejectLoginWhenPasswordIsWrong() {

        User user =
                new User(
                        1L,
                        "Test User",
                        "user@example.com",
                        "encoded-password",
                        Role.USER
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(user)
        );


        when(
                passwordEncoder.matches(
                        "WrongPassword123",
                        "encoded-password"
                )
        ).thenReturn(
                false
        );


        LoginRequest request =
                new LoginRequest();

        request.setEmail(
                "user@example.com"
        );

        request.setPassword(
                "WrongPassword123"
        );


        assertThrows(
                BadCredentialsException.class,
                () -> authService.login(request)
        );


        verify(
                jwtService,
                never()
        ).generateToken(
                anyString()
        );
    }


    @Test
    void shouldLoginSuccessfullyWithValidCredentials() {

        User user =
                new User(
                        1L,
                        "Test User",
                        "user@example.com",
                        "encoded-password",
                        Role.USER
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(user)
        );


        when(
                passwordEncoder.matches(
                        "Password123",
                        "encoded-password"
                )
        ).thenReturn(
                true
        );


        when(
                jwtService.generateToken(
                        "user@example.com"
                )
        ).thenReturn(
                "access-token"
        );


        RefreshToken refreshToken =
                mock(RefreshToken.class);

        when(
                refreshToken.getToken()
        ).thenReturn(
                "refresh-token"
        );


        when(
                refreshTokenService.createRefreshToken(
                        "user@example.com"
                )
        ).thenReturn(
                refreshToken
        );


        LoginRequest request =
                new LoginRequest();

        request.setEmail(
                "user@example.com"
        );

        request.setPassword(
                "Password123"
        );


        LoginResponse response =
                authService.login(
                        request
                );


        assertNotNull(
                response
        );


        verify(
                jwtService
        ).generateToken(
                "user@example.com"
        );


        verify(
                refreshTokenService
        ).createRefreshToken(
                "user@example.com"
        );
    }

    @Test
    void shouldRejectDuplicateEmailDuringRegistration() {

        User existingUser =
                new User(
                        1L,
                        "Existing User",
                        "used@example.com",
                        "encoded-password",
                        Role.USER
                );

        when(
                userRepository.findByEmail(
                        "used@example.com"
                )
        ).thenReturn(
                Optional.of(existingUser)
        );


        RegisterRequest request =
                new RegisterRequest();

        request.setName("New User");
        request.setEmail("used@example.com");
        request.setPassword("Password123");


        assertThrows(
                com.aiforge.backend.exception.DuplicateResourceException.class,
                () -> authService.register(request)
        );
    }


    @Test
    void shouldRegisterUserSuccessfully() {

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
        ).thenAnswer(
                invocation -> {

                    User user =
                            invocation.getArgument(0);

                    user.setId(1L);

                    return user;
                }
        );


        RegisterRequest request =
                new RegisterRequest();

        request.setName("New User");
        request.setEmail("new@example.com");
        request.setPassword("Password123");


        UserResponse response =
                authService.register(request);


        assertNotNull(response);

        assertEquals(
                "new@example.com",
                response.getEmail()
        );

        verify(
                passwordEncoder
        ).encode(
                "Password123"
        );
    }


    @Test
    void shouldLogoutSuccessfully() {

        User user =
                new User(
                        1L,
                        "Test User",
                        "user@example.com",
                        "encoded-password",
                        Role.USER
                );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(user)
        );


        String response =
                authService.logout(
                        "user@example.com"
                );


        assertEquals(
                "Logout Successful",
                response
        );


        verify(
                refreshTokenService
        ).deleteByUser(
                user
        );
    }


    @Test
    void shouldRejectLogoutWhenUserDoesNotExist() {

        when(
                userRepository.findByEmail(
                        "missing@example.com"
                )
        ).thenReturn(
                Optional.empty()
        );


        assertThrows(
                com.aiforge.backend.exception.UserNotFoundException.class,
                () ->
                        authService.logout(
                                "missing@example.com"
                        )
        );
    }

    @Test
    void shouldHandleDuplicateEmailDatabaseConstraintDuringRegistration() {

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
                new org.springframework.dao.DataIntegrityViolationException(
                        "duplicate email"
                )
        );


        RegisterRequest request =
                new RegisterRequest();

        request.setName(
                "New User"
        );

        request.setEmail(
                "new@example.com"
        );

        request.setPassword(
                "Password123"
        );


        assertThrows(
                com.aiforge.backend.exception.DuplicateResourceException.class,
                () -> authService.register(request)
        );
    }

    @Test
    void shouldRotateRefreshTokenSuccessfully() {

        User user =
                new User(
                        1L,
                        "Test User",
                        "user@example.com",
                        "encoded-password",
                        Role.USER
                );


        RefreshToken rotatedToken =
                mock(RefreshToken.class);


        when(
                rotatedToken.getUser()
        ).thenReturn(
                user
        );


        when(
                rotatedToken.getToken()
        ).thenReturn(
                "new-refresh-token"
        );


        when(
                refreshTokenService.rotateRefreshToken(
                        "old-refresh-token"
                )
        ).thenReturn(
                rotatedToken
        );


        when(
                jwtService.generateToken(
                        "user@example.com"
                )
        ).thenReturn(
                "new-access-token"
        );


        RefreshTokenRequest request =
                new RefreshTokenRequest();

        request.setRefreshToken(
                "old-refresh-token"
        );


        RefreshTokenResponse response =
                authService.refreshToken(
                        request
                );


        assertNotNull(
                response
        );


        verify(
                refreshTokenService
        ).rotateRefreshToken(
                "old-refresh-token"
        );


        verify(
                jwtService
        ).generateToken(
                "user@example.com"
        );
    }

}