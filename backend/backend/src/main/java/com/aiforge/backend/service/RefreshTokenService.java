package com.aiforge.backend.service;

import com.aiforge.backend.entity.RefreshToken;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.exception.InvalidRefreshTokenException;
import com.aiforge.backend.exception.UserNotFoundException;
import com.aiforge.backend.repository.RefreshTokenRepository;
import com.aiforge.backend.repository.UserRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

@Service
public class RefreshTokenService {

    private static final long REFRESH_TOKEN_EXPIRY_SECONDS =
            60L * 60 * 24 * 7;

    private final RefreshTokenRepository refreshTokenRepository;
    private final UserRepository userRepository;


    public RefreshTokenService(
            RefreshTokenRepository refreshTokenRepository,
            UserRepository userRepository
    ) {

        this.refreshTokenRepository =
                refreshTokenRepository;

        this.userRepository =
                userRepository;
    }


    // Create or replace refresh token
    @Transactional
    public RefreshToken createRefreshToken(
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


        String normalizedEmail =
                email
                        .trim()
                        .toLowerCase();


        User user =
                userRepository
                        .findByEmail(
                                normalizedEmail
                        )
                        .orElseThrow(
                                () ->
                                        new UserNotFoundException(
                                                "User not found"
                                        )
                        );


        RefreshToken refreshToken =
                refreshTokenRepository
                        .findByUser(user)
                        .orElseGet(
                                RefreshToken::new
                        );


        refreshToken.setUser(
                user
        );


        refreshToken.setToken(
                UUID.randomUUID()
                        .toString()
        );


        refreshToken.setExpiryDate(
                Instant.now()
                        .plusSeconds(
                                REFRESH_TOKEN_EXPIRY_SECONDS
                        )
        );


        return refreshTokenRepository
                .save(
                        refreshToken
                );
    }


    // Verify refresh token
    @Transactional
    public RefreshToken verifyRefreshToken(
            String token
    ) {

        if (
                token == null
                        || token.isBlank()
        ) {

            throw new InvalidRefreshTokenException(
                    "Refresh token is invalid"
            );
        }


        String normalizedToken =
                token.trim();


        RefreshToken refreshToken =
                refreshTokenRepository
                        .findByToken(
                                normalizedToken
                        )
                        .orElseThrow(
                                () ->
                                        new InvalidRefreshTokenException(
                                                "Refresh token is invalid"
                                        )
                        );


        if (
                refreshToken.getExpiryDate() == null
        ) {

            refreshTokenRepository.delete(
                    refreshToken
            );

            throw new InvalidRefreshTokenException(
                    "Refresh token is invalid"
            );
        }


        if (
                !refreshToken
                        .getExpiryDate()
                        .isAfter(
                                Instant.now()
                        )
        ) {

            refreshTokenRepository.delete(
                    refreshToken
            );

            throw new InvalidRefreshTokenException(
                    "Refresh token has expired. Please login again."
            );
        }


        return refreshToken;
    }


    // Delete refresh token
    @Transactional
    public void deleteByUser(
            User user
    ) {

        if (user == null) {

            return;
        }


        refreshTokenRepository
                .deleteByUser(
                        user
                );
    }

    @Transactional
    public RefreshToken rotateRefreshToken(
            String token
    ) {

        if (
                token == null
                        || token.isBlank()
        ) {

            throw new InvalidRefreshTokenException(
                    "Refresh token is invalid"
            );
        }


        String normalizedToken =
                token.trim();


        RefreshToken refreshToken =
                refreshTokenRepository
                        .findByTokenForUpdate(
                                normalizedToken
                        )
                        .orElseThrow(
                                () ->
                                        new InvalidRefreshTokenException(
                                                "Refresh token is invalid"
                                        )
                        );


        if (
                refreshToken.getExpiryDate() == null
        ) {

            refreshTokenRepository.delete(
                    refreshToken
            );

            throw new InvalidRefreshTokenException(
                    "Refresh token is invalid"
            );
        }


        if (
                !refreshToken
                        .getExpiryDate()
                        .isAfter(
                                Instant.now()
                        )
        ) {

            refreshTokenRepository.delete(
                    refreshToken
            );

            throw new InvalidRefreshTokenException(
                    "Refresh token has expired. Please login again."
            );
        }


        if (
                refreshToken.getUser() == null
        ) {

            refreshTokenRepository.delete(
                    refreshToken
            );

            throw new InvalidRefreshTokenException(
                    "Refresh token is invalid"
            );
        }


        refreshToken.setToken(
                UUID.randomUUID()
                        .toString()
        );


        refreshToken.setExpiryDate(
                Instant.now()
                        .plusSeconds(
                                REFRESH_TOKEN_EXPIRY_SECONDS
                        )
        );


        return refreshTokenRepository.save(
                refreshToken
        );
    }
}