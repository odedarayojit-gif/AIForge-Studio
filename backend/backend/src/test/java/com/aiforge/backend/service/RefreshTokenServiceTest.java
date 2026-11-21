package com.aiforge.backend.service;

import com.aiforge.backend.entity.RefreshToken;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.exception.InvalidRefreshTokenException;
import com.aiforge.backend.exception.UserNotFoundException;
import com.aiforge.backend.repository.RefreshTokenRepository;
import com.aiforge.backend.repository.UserRepository;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RefreshTokenServiceTest {

    private final RefreshTokenRepository refreshTokenRepository =
            mock(RefreshTokenRepository.class);

    private final UserRepository userRepository =
            mock(UserRepository.class);


    private final RefreshTokenService service =
            new RefreshTokenService(
                    refreshTokenRepository,
                    userRepository
            );


    @Test
    void shouldRejectCreatingTokenWhenEmailIsBlank() {

        assertThrows(
                UserNotFoundException.class,
                () ->
                        service.createRefreshToken(
                                "   "
                        )
        );
    }


    @Test
    void shouldRejectCreatingTokenWhenUserDoesNotExist() {

        when(
                userRepository.findByEmail(
                        "missing@example.com"
                )
        ).thenReturn(
                Optional.empty()
        );


        assertThrows(
                UserNotFoundException.class,
                () ->
                        service.createRefreshToken(
                                "  Missing@Example.com  "
                        )
        );
    }


    @Test
    void shouldCreateRefreshTokenForUser() {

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
                refreshTokenRepository.findByUser(
                        user
                )
        ).thenReturn(
                Optional.empty()
        );


        when(
                refreshTokenRepository.save(
                        any(RefreshToken.class)
                )
        ).thenAnswer(
                invocation ->
                        invocation.getArgument(0)
        );


        RefreshToken result =
                service.createRefreshToken(
                        "  User@Example.com  "
                );


        assertNotNull(
                result
        );

        assertNotNull(
                result.getToken()
        );

        assertNotNull(
                result.getExpiryDate()
        );

        assertEquals(
                user,
                result.getUser()
        );
    }


    @Test
    void shouldReplaceExistingRefreshToken() {

        User user =
                new User(
                        1L,
                        "Test User",
                        "user@example.com",
                        "encoded-password",
                        Role.USER
                );


        RefreshToken existingToken =
                new RefreshToken();

        existingToken.setUser(
                user
        );

        existingToken.setToken(
                "old-token"
        );

        existingToken.setExpiryDate(
                Instant.now()
                        .plusSeconds(3600)
        );


        when(
                userRepository.findByEmail(
                        "user@example.com"
                )
        ).thenReturn(
                Optional.of(user)
        );


        when(
                refreshTokenRepository.findByUser(
                        user
                )
        ).thenReturn(
                Optional.of(existingToken)
        );


        when(
                refreshTokenRepository.save(
                        existingToken
                )
        ).thenReturn(
                existingToken
        );


        RefreshToken result =
                service.createRefreshToken(
                        "user@example.com"
                );


        assertNotNull(
                result
        );

        assertNotEquals(
                "old-token",
                result.getToken()
        );

        assertNotNull(
                result.getExpiryDate()
        );
    }


    @Test
    void shouldRejectBlankRefreshToken() {

        assertThrows(
                InvalidRefreshTokenException.class,
                () ->
                        service.verifyRefreshToken(
                                "   "
                        )
        );
    }


    @Test
    void shouldRejectUnknownRefreshToken() {

        when(
                refreshTokenRepository.findByToken(
                        "unknown-token"
                )
        ).thenReturn(
                Optional.empty()
        );


        assertThrows(
                InvalidRefreshTokenException.class,
                () ->
                        service.verifyRefreshToken(
                                "unknown-token"
                        )
        );
    }


    @Test
    void shouldVerifyValidRefreshToken() {

        RefreshToken refreshToken =
                new RefreshToken();

        refreshToken.setToken(
                "valid-token"
        );

        refreshToken.setExpiryDate(
                Instant.now()
                        .plusSeconds(3600)
        );


        when(
                refreshTokenRepository.findByToken(
                        "valid-token"
                )
        ).thenReturn(
                Optional.of(refreshToken)
        );


        RefreshToken result =
                service.verifyRefreshToken(
                        "  valid-token  "
                );


        assertEquals(
                refreshToken,
                result
        );
    }


    @Test
    void shouldRejectAndDeleteExpiredRefreshToken() {

        RefreshToken refreshToken =
                new RefreshToken();

        refreshToken.setToken(
                "expired-token"
        );

        refreshToken.setExpiryDate(
                Instant.now()
                        .minusSeconds(60)
        );


        when(
                refreshTokenRepository.findByToken(
                        "expired-token"
                )
        ).thenReturn(
                Optional.of(refreshToken)
        );


        assertThrows(
                InvalidRefreshTokenException.class,
                () ->
                        service.verifyRefreshToken(
                                "expired-token"
                        )
        );


        verify(
                refreshTokenRepository
        ).delete(
                refreshToken
        );
    }


    @Test
    void shouldRejectAndDeleteTokenWithMissingExpiry() {

        RefreshToken refreshToken =
                new RefreshToken();

        refreshToken.setToken(
                "bad-token"
        );

        refreshToken.setExpiryDate(
                null
        );


        when(
                refreshTokenRepository.findByToken(
                        "bad-token"
                )
        ).thenReturn(
                Optional.of(refreshToken)
        );


        assertThrows(
                InvalidRefreshTokenException.class,
                () ->
                        service.verifyRefreshToken(
                                "bad-token"
                        )
        );


        verify(
                refreshTokenRepository
        ).delete(
                refreshToken
        );
    }


    @Test
    void shouldDeleteRefreshTokenByUser() {

        User user =
                new User(
                        1L,
                        "Test User",
                        "user@example.com",
                        "encoded-password",
                        Role.USER
                );


        service.deleteByUser(
                user
        );


        verify(
                refreshTokenRepository
        ).deleteByUser(
                user
        );
    }


    @Test
    void shouldIgnoreDeleteWhenUserIsNull() {

        service.deleteByUser(
                null
        );


        verify(
                refreshTokenRepository,
                never()
        ).deleteByUser(
                any()
        );
    }


    // =========================
    // REFRESH TOKEN ROTATION
    // =========================

    @Test
    void shouldRotateValidRefreshToken() {

        User user =
                new User(
                        1L,
                        "Test User",
                        "user@example.com",
                        "encoded-password",
                        Role.USER
                );


        RefreshToken refreshToken =
                new RefreshToken();

        refreshToken.setUser(
                user
        );

        refreshToken.setToken(
                "old-token"
        );

        refreshToken.setExpiryDate(
                Instant.now()
                        .plusSeconds(3600)
        );


        when(
                refreshTokenRepository.findByTokenForUpdate(
                        "old-token"
                )
        ).thenReturn(
                Optional.of(refreshToken)
        );


        when(
                refreshTokenRepository.save(
                        refreshToken
                )
        ).thenReturn(
                refreshToken
        );


        RefreshToken result =
                service.rotateRefreshToken(
                        "old-token"
                );


        assertNotNull(
                result
        );

        assertNotEquals(
                "old-token",
                result.getToken()
        );

        assertNotNull(
                result.getExpiryDate()
        );

        assertEquals(
                user,
                result.getUser()
        );


        verify(
                refreshTokenRepository
        ).save(
                refreshToken
        );
    }


    @Test
    void shouldRejectBlankTokenDuringRotation() {

        assertThrows(
                InvalidRefreshTokenException.class,
                () ->
                        service.rotateRefreshToken(
                                "   "
                        )
        );


        verify(
                refreshTokenRepository,
                never()
        ).findByTokenForUpdate(
                anyString()
        );
    }


    @Test
    void shouldRejectReusedOrUnknownRefreshToken() {

        when(
                refreshTokenRepository.findByTokenForUpdate(
                        "old-token"
                )
        ).thenReturn(
                Optional.empty()
        );


        assertThrows(
                InvalidRefreshTokenException.class,
                () ->
                        service.rotateRefreshToken(
                                "old-token"
                        )
        );
    }


    @Test
    void shouldTrimTokenDuringRotation() {

        User user =
                new User(
                        1L,
                        "Test User",
                        "user@example.com",
                        "encoded-password",
                        Role.USER
                );


        RefreshToken refreshToken =
                new RefreshToken();

        refreshToken.setUser(
                user
        );

        refreshToken.setToken(
                "old-token"
        );

        refreshToken.setExpiryDate(
                Instant.now()
                        .plusSeconds(3600)
        );


        when(
                refreshTokenRepository.findByTokenForUpdate(
                        "old-token"
                )
        ).thenReturn(
                Optional.of(refreshToken)
        );


        when(
                refreshTokenRepository.save(
                        refreshToken
                )
        ).thenReturn(
                refreshToken
        );


        service.rotateRefreshToken(
                "   old-token   "
        );


        verify(
                refreshTokenRepository
        ).findByTokenForUpdate(
                "old-token"
        );
    }


    @Test
    void shouldRejectExpiredTokenDuringRotation() {

        RefreshToken refreshToken =
                new RefreshToken();

        refreshToken.setToken(
                "expired-token"
        );

        refreshToken.setExpiryDate(
                Instant.now()
                        .minusSeconds(60)
        );


        when(
                refreshTokenRepository.findByTokenForUpdate(
                        "expired-token"
                )
        ).thenReturn(
                Optional.of(refreshToken)
        );


        assertThrows(
                InvalidRefreshTokenException.class,
                () ->
                        service.rotateRefreshToken(
                                "expired-token"
                        )
        );


        verify(
                refreshTokenRepository
        ).delete(
                refreshToken
        );


        verify(
                refreshTokenRepository,
                never()
        ).save(
                refreshToken
        );
    }


    @Test
    void shouldRejectMissingExpiryDuringRotation() {

        RefreshToken refreshToken =
                new RefreshToken();

        refreshToken.setToken(
                "bad-token"
        );

        refreshToken.setExpiryDate(
                null
        );


        when(
                refreshTokenRepository.findByTokenForUpdate(
                        "bad-token"
                )
        ).thenReturn(
                Optional.of(refreshToken)
        );


        assertThrows(
                InvalidRefreshTokenException.class,
                () ->
                        service.rotateRefreshToken(
                                "bad-token"
                        )
        );


        verify(
                refreshTokenRepository
        ).delete(
                refreshToken
        );
    }


    @Test
    void shouldRejectTokenWithoutUserDuringRotation() {

        RefreshToken refreshToken =
                new RefreshToken();

        refreshToken.setToken(
                "orphan-token"
        );

        refreshToken.setExpiryDate(
                Instant.now()
                        .plusSeconds(3600)
        );

        refreshToken.setUser(
                null
        );


        when(
                refreshTokenRepository.findByTokenForUpdate(
                        "orphan-token"
                )
        ).thenReturn(
                Optional.of(refreshToken)
        );


        assertThrows(
                InvalidRefreshTokenException.class,
                () ->
                        service.rotateRefreshToken(
                                "orphan-token"
                        )
        );


        verify(
                refreshTokenRepository
        ).delete(
                refreshToken
        );
    }
}