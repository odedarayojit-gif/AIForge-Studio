package com.aiforge.backend.service;

import com.aiforge.backend.entity.IdeConnector;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.IdeConnectorRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.List;

@Service
public class IdeConnectorTokenService {

    private static final Duration TOKEN_LIFETIME =
            Duration.ofDays(30);

    private static final long LAST_SEEN_UPDATE_SECONDS = 60;

    private final IdeConnectorRepository connectorRepository;

    private final SecureRandom secureRandom = new SecureRandom();

    public IdeConnectorTokenService(
            IdeConnectorRepository connectorRepository
    ) {
        this.connectorRepository = connectorRepository;
    }

    @Transactional
    public IssuedConnectorToken issueToken(
            User user,
            String connectorName,
            String ideType
    ) {

        if (user == null || user.getId() == null) {
            throw new IllegalArgumentException("Valid user is required.");
        }

        if (connectorName == null
                || connectorName.isBlank()
                || connectorName.length() > 120) {
            throw new IllegalArgumentException("Invalid connector name.");
        }

        if (ideType == null
                || ideType.isBlank()
                || ideType.length() > 50) {
            throw new IllegalArgumentException("Invalid IDE type.");
        }

        String rawToken = generateRawToken();

        Instant now = Instant.now();
        Instant expiresAt = now.plus(TOKEN_LIFETIME);

        IdeConnector connector = new IdeConnector();

        connector.setUser(user);
        connector.setConnectorName(connectorName.trim());
        connector.setIdeType(ideType.trim().toUpperCase());
        connector.setTokenHash(hashToken(rawToken));
        connector.setCreatedAt(now);
        connector.setExpiresAt(expiresAt);

        IdeConnector savedConnector =
                connectorRepository.save(connector);

        return new IssuedConnectorToken(
                savedConnector.getId(),
                rawToken,
                expiresAt
        );
    }

    @Transactional
    public Optional<IdeConnector> authenticateToken(
            String rawToken
    ) {

        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }

        Instant now = Instant.now();

        Optional<IdeConnector> result =
                connectorRepository
                        .findByTokenHashAndRevokedAtIsNullAndExpiresAtAfter(
                                hashToken(rawToken.trim()),
                                now
                        );

        result.ifPresent(connector -> {

            Instant lastSeen = connector.getLastSeenAt();

            if (lastSeen == null
                    || lastSeen.isBefore(
                    now.minusSeconds(LAST_SEEN_UPDATE_SECONDS)
            )) {

                connector.setLastSeenAt(now);
                connectorRepository.save(connector);
            }
        });

        return result;
    }

    @Transactional
    public void revokeToken(IdeConnector connector) {

        if (connector == null) {
            return;
        }

        if (connector.getRevokedAt() == null) {
            connector.setRevokedAt(Instant.now());
            connectorRepository.save(connector);
        }
    }

    @Transactional(readOnly = true)
    public List<ConnectorSummary> listConnectors(String userEmail) {

        if (userEmail == null || userEmail.isBlank()) {
            throw new IllegalArgumentException("User is required.");
        }

        Instant now = Instant.now();

        return connectorRepository
                .findByUser_EmailOrderByCreatedAtDesc(
                        userEmail.trim().toLowerCase()
                )
                .stream()
                .map(connector -> new ConnectorSummary(
                        connector.getId(),
                        connector.getConnectorName(),
                        connector.getIdeType(),
                        connector.getCreatedAt(),
                        connector.getLastSeenAt(),
                        connector.getExpiresAt(),
                        connector.getRevokedAt(),
                        connector.getRevokedAt() == null
                                && connector.getExpiresAt() != null
                                && connector.getExpiresAt().isAfter(now)
                ))
                .toList();
    }

    @Transactional
    public void disconnectConnector(
            Long connectorId,
            String userEmail
    ) {

        if (connectorId == null
                || userEmail == null
                || userEmail.isBlank()) {
            throw new IllegalArgumentException("Invalid connector request.");
        }

        IdeConnector connector =
                connectorRepository
                        .findByIdAndUser_Email(
                                connectorId,
                                userEmail.trim().toLowerCase()
                        )
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "Connector not found."
                                )
                        );

        revokeToken(connector);
    }

    public record ConnectorSummary(
            Long id,
            String connectorName,
            String ideType,
            Instant createdAt,
            Instant lastSeenAt,
            Instant expiresAt,
            Instant revokedAt,
            boolean active
    ) {
    }

    private String generateRawToken() {

        byte[] randomBytes = new byte[32];

        secureRandom.nextBytes(randomBytes);

        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(randomBytes);
    }

    private String hashToken(String rawToken) {

        try {

            MessageDigest digest =
                    MessageDigest.getInstance("SHA-256");

            byte[] hash = digest.digest(
                    rawToken.getBytes(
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

    public record IssuedConnectorToken(
            Long connectorId,
            String token,
            Instant expiresAt
    ) {
    }
}