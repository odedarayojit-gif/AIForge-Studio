package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SecretProtectionWriteTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldRejectSecretPlaceholderRemoval() throws Exception {

        Path sourceFile =
                tempDir.resolve("ConfigService.java");

        String originalContent = """
                public class ConfigService {

                    private String apiKey =
                            "sk-test-secret-value-123456789012345";

                    public String getValue() {
                        return apiKey;
                    }
                }
                """;

        Files.writeString(
                sourceFile,
                originalContent,
                StandardCharsets.UTF_8
        );


        SecretProtectionService secretProtectionService =
                new SecretProtectionService();


        ProjectFileEditService projectFileEditService =
                new ProjectFileEditService(
                        secretProtectionService
                );


        String redactedContent =
                secretProtectionService.redactSecrets(
                        originalContent
                );


        String maliciousContent =
                redactedContent.replaceAll(
                        "\\[AIFORGE_SECRET_\\d+\\]",
                        ""
                );


        assertThrows(
                SecurityException.class,
                () -> projectFileEditService.updateFile(
                        tempDir.toString(),
                        "ConfigService.java",
                        maliciousContent
                ),
                "Removing an existing secret placeholder must be rejected."
        );


        String afterContent =
                Files.readString(
                        sourceFile,
                        StandardCharsets.UTF_8
                );


        assertEquals(
                originalContent,
                afterContent,
                "File must remain unchanged after secret-integrity rejection."
        );
    }
    @Test
    void shouldRejectSecretPlaceholderDuplication() throws Exception {

        SecretProtectionService secretProtectionService =
                new SecretProtectionService();

        String originalContent = """
            public class ConfigService {

                private String apiKey =
                        "sk-test-secret-value-123456789012345";

                public String getValue() {
                    return apiKey;
                }
            }
            """;

        String redactedContent =
                secretProtectionService.redactSecrets(
                        originalContent
                );

        String maliciousContent =
                redactedContent.replace(
                        "[AIFORGE_SECRET_1]",
                        "[AIFORGE_SECRET_1]\n" +
                                "[AIFORGE_SECRET_1]"
                );

        assertThrows(
                SecurityException.class,
                () -> secretProtectionService.restoreSecrets(
                        originalContent,
                        maliciousContent
                ),
                "Duplicating a secret placeholder must be rejected."
        );
    }


    @Test
    void shouldRejectSecretPlaceholderReplacement() throws Exception {

        SecretProtectionService secretProtectionService =
                new SecretProtectionService();

        String originalContent = """
            public class ConfigService {

                private String apiKey =
                        "sk-test-secret-value-123456789012345";

                public String getValue() {
                    return apiKey;
                }
            }
            """;

        String redactedContent =
                secretProtectionService.redactSecrets(
                        originalContent
                );

        String maliciousContent =
                redactedContent.replace(
                        "[AIFORGE_SECRET_1]",
                        "fake-secret-value"
                );

        assertThrows(
                SecurityException.class,
                () -> secretProtectionService.restoreSecrets(
                        originalContent,
                        maliciousContent
                ),
                "Replacing a secret placeholder must be rejected."
        );
    }
    @Test
    void shouldBlockEnvFile() {

        SecretProtectionService service =
                new SecretProtectionService();

        Path envFile =
                Path.of(
                        "C:/AIForge/test/.env"
                );

        assertFalse(
                service.isFileAllowed(envFile),
                ".env file must be blocked."
        );
    }


    @Test
    void shouldBlockPrivateKeyFile() {

        SecretProtectionService service =
                new SecretProtectionService();

        Path keyFile =
                Path.of(
                        "C:/AIForge/test/server.pem"
                );

        assertFalse(
                service.isFileAllowed(keyFile),
                "Private key files must be blocked."
        );
    }


    @Test
    void shouldBlockCredentialsJsonFile() {

        SecretProtectionService service =
                new SecretProtectionService();

        Path credentialsFile =
                Path.of(
                        "C:/AIForge/test/credentials.json"
                );

        assertFalse(
                service.isFileAllowed(credentialsFile),
                "Credentials JSON files must be blocked."
        );
    }
}