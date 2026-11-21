package com.aiforge.backend.service;

import com.aiforge.backend.entity.IdePairingCode;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.exception.UserNotFoundException;
import com.aiforge.backend.repository.IdePairingCodeRepository;
import com.aiforge.backend.repository.UserRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;

@Service
public class IdePairingService {

    private static final Duration CODE_LIFETIME =
            Duration.ofMinutes(5);

    private final IdePairingCodeRepository pairingCodeRepository;
    private final UserRepository userRepository;
    private final IdeConnectorTokenService tokenService;

    private final SecureRandom secureRandom = new SecureRandom();

    public IdePairingService(
            IdePairingCodeRepository pairingCodeRepository,
            UserRepository userRepository,
            IdeConnectorTokenService tokenService
    ) {
        this.pairingCodeRepository = pairingCodeRepository;
        this.userRepository = userRepository;
        this.tokenService = tokenService;
    }

    @Transactional
    public GeneratedPairingCode generateCode(String userEmail) {

        if (userEmail == null || userEmail.isBlank()) {
            throw new UserNotFoundException("User not found");
        }

        User user = userRepository
                .findByEmail(userEmail.trim().toLowerCase())
                .orElseThrow(
                        () -> new UserNotFoundException("User not found")
                );

        String rawCode = generateRawCode();

        Instant now = Instant.now();
        Instant expiresAt = now.plus(CODE_LIFETIME);

        IdePairingCode pairingCode = new IdePairingCode();

        pairingCode.setUser(user);
        pairingCode.setCodeHash(hashCode(rawCode));
        pairingCode.setCreatedAt(now);
        pairingCode.setExpiresAt(expiresAt);

        pairingCodeRepository.save(pairingCode);

        return new GeneratedPairingCode(
                rawCode,
                expiresAt
        );
    }

    @Transactional
    public PairedConnector consumeCode(
            String rawCode,
            String connectorName,
            String ideType
    ) {

        if (rawCode == null
                || rawCode.isBlank()
                || rawCode.length() > 64) {

            throw new IllegalArgumentException(
                    "Pairing code is invalid or expired."
            );
        }

        String normalizedCode = rawCode.trim();

        IdePairingCode pairingCode =
                pairingCodeRepository
                        .findByCodeHashForUpdate(
                                hashCode(normalizedCode)
                        )
                        .orElseThrow(
                                () -> new IllegalArgumentException(
                                        "Pairing code is invalid or expired."
                                )
                        );

        Instant now = Instant.now();

        if (pairingCode.getConsumedAt() != null
                || pairingCode.getExpiresAt() == null
                || !pairingCode.getExpiresAt().isAfter(now)) {

            throw new IllegalArgumentException(
                    "Pairing code is invalid or expired."
            );
        }

        pairingCode.setConsumedAt(now);

        pairingCodeRepository.save(pairingCode);

        IdeConnectorTokenService.IssuedConnectorToken issuedToken =
                tokenService.issueToken(
                        pairingCode.getUser(),
                        connectorName,
                        ideType
                );

        return new PairedConnector(
                issuedToken.connectorId(),
                issuedToken.token(),
                issuedToken.expiresAt()
        );
    }

    private String generateRawCode() {

        byte[] bytes = new byte[24];

        secureRandom.nextBytes(bytes);

        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(bytes);
    }

    private String hashCode(String rawCode) {

        try {

            MessageDigest digest =
                    MessageDigest.getInstance("SHA-256");

            byte[] hash = digest.digest(
                    rawCode.getBytes(
                            java.nio.charset.StandardCharsets.UTF_8
                    )
            );

            return HexFormat.of().formatHex(hash);

        } catch (NoSuchAlgorithmException e) {

            throw new IllegalStateException(
                    "SHA-256 is unavailable.",
                    e
            );
        }
    }

    public record GeneratedPairingCode(
            String code,
            Instant expiresAt
    ) {
    }

    public record PairedConnector(
            Long connectorId,
            String token,
            Instant expiresAt
    ) {
    }
}