package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecretProtectionServiceTest {

    private final SecretProtectionService service =
            new SecretProtectionService();


    @Test
    void shouldRedactSecretBeforeSendingToAI() {

        String original =
                "password=\"FAKE_SECRET_12345\";";


        String redacted =
                service.redactSecrets(original);


        assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_1]"
                )
        );

        assertTrue(
                !redacted.contains(
                        "FAKE_SECRET_12345"
                )
        );
    }

    @Test
    void shouldRedactPrivateKeyBlock() {

        SecretProtectionService service =
                new SecretProtectionService();

        String privateKey =
                "-----BEGIN PRIVATE KEY-----\n"
                        + "FAKE_PRIVATE_KEY_DATA_123456789\n"
                        + "ABCDEFGHIJKLMNOPQRSTUVWXYZ\n"
                        + "-----END PRIVATE KEY-----";

        String input =
                "const key = `"
                        + privateKey
                        + "`;";

        String redacted =
                service.redactSecrets(input);


        org.junit.jupiter.api.Assertions.assertFalse(
                redacted.contains(
                        "FAKE_PRIVATE_KEY_DATA_123456789"
                )
        );

        org.junit.jupiter.api.Assertions.assertFalse(
                redacted.contains(
                        "-----BEGIN PRIVATE KEY-----"
                )
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_1]"
                )
        );
    }

    @Test
    void shouldRedactPasswordInsideDatabaseUrl() {

        SecretProtectionService service =
                new SecretProtectionService();

        String input =
                "jdbc:postgresql://admin:FAKE_DB_PASSWORD_123@localhost:5432/aiforge";

        String redacted =
                service.redactSecrets(input);

        org.junit.jupiter.api.Assertions.assertFalse(
                redacted.contains(
                        "FAKE_DB_PASSWORD_123"
                )
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_1]"
                )
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                redacted.contains(
                        "jdbc:postgresql://admin:"
                )
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                redacted.contains(
                        "@localhost:5432/aiforge"
                )
        );
    }

    @Test
    void shouldRedactOpenAIStyleToken() {

        SecretProtectionService service =
                new SecretProtectionService();

        String input =
                "const token = \"sk-abcdefghijklmnopqrstuvwxyz123456\";";

        String redacted =
                service.redactSecrets(input);

        org.junit.jupiter.api.Assertions.assertFalse(
                redacted.contains(
                        "sk-abcdefghijklmnopqrstuvwxyz123456"
                )
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_1]"
                )
        );
    }


    @Test
    void shouldRedactGitHubToken() {

        SecretProtectionService service =
                new SecretProtectionService();

        String input =
                "const token = \"ghp_abcdefghijklmnopqrstuvwxyz123456\";";

        String redacted =
                service.redactSecrets(input);

        org.junit.jupiter.api.Assertions.assertFalse(
                redacted.contains(
                        "ghp_abcdefghijklmnopqrstuvwxyz123456"
                )
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_1]"
                )
        );
    }


    @Test
    void shouldRedactAwsAccessKey() {

        SecretProtectionService service =
                new SecretProtectionService();

        String input =
                "const awsKey = \"AKIA1234567890ABCDEF\";";

        String redacted =
                service.redactSecrets(input);

        org.junit.jupiter.api.Assertions.assertFalse(
                redacted.contains(
                        "AKIA1234567890ABCDEF"
                )
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_1]"
                )
        );
    }

    @Test
    void shouldRestoreOriginalSecretAfterAIEdit() {

        String original =
                "password=\"FAKE_SECRET_12345\";\n"
                        + "message=\"Old\";";


        String redacted =
                service.redactSecrets(original);


        String proposed =
                redacted.replace(
                        "message=\"Old\";",
                        "message=\"New\";"
                );


        String restored =
                service.restoreSecrets(
                        original,
                        proposed
                );


        assertTrue(
                restored.contains(
                        "FAKE_SECRET_12345"
                )
        );

        assertTrue(
                restored.contains(
                        "message=\"New\";"
                )
        );
    }

    @Test
    void shouldRedactCamelCaseApiKey() {

        SecretProtectionService service =
                new SecretProtectionService();

        String input =
                "const apiKey = \"MY_FAKE_API_KEY_123\";";

        String redacted =
                service.redactSecrets(input);

        org.junit.jupiter.api.Assertions.assertFalse(
                redacted.contains(
                        "MY_FAKE_API_KEY_123"
                )
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_1]"
                )
        );
    }


    @Test
    void shouldRedactCamelCaseAccessToken() {

        SecretProtectionService service =
                new SecretProtectionService();

        String input =
                "const accessToken = \"FAKE_ACCESS_TOKEN_123\";";

        String redacted =
                service.redactSecrets(input);

        org.junit.jupiter.api.Assertions.assertFalse(
                redacted.contains(
                        "FAKE_ACCESS_TOKEN_123"
                )
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_1]"
                )
        );
    }


    @Test
    void shouldRedactCamelCaseRefreshToken() {

        SecretProtectionService service =
                new SecretProtectionService();

        String input =
                "const refreshToken = \"FAKE_REFRESH_TOKEN_123\";";

        String redacted =
                service.redactSecrets(input);

        org.junit.jupiter.api.Assertions.assertFalse(
                redacted.contains(
                        "FAKE_REFRESH_TOKEN_123"
                )
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_1]"
                )
        );
    }


    @Test
    void shouldRedactCamelCaseClientSecret() {

        SecretProtectionService service =
                new SecretProtectionService();

        String input =
                "const clientSecret = \"FAKE_CLIENT_SECRET_123\";";

        String redacted =
                service.redactSecrets(input);

        org.junit.jupiter.api.Assertions.assertFalse(
                redacted.contains(
                        "FAKE_CLIENT_SECRET_123"
                )
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_1]"
                )
        );
    }


    @Test
    void shouldRejectMissingSecretPlaceholder() {

        String original =
                "password=\"FAKE_SECRET_12345\";";


        String proposed =
                "password=\"CHANGED\";";


        assertThrows(
                SecurityException.class,
                () ->
                        service.restoreSecrets(
                                original,
                                proposed
                        )
        );
    }


    @Test
    void shouldRejectDuplicateSecretPlaceholder() {

        String original =
                "password=\"FAKE_SECRET_12345\";";


        String redacted =
                service.redactSecrets(original);


        String proposed =
                redacted
                        + "\n"
                        + redacted;


        assertThrows(
                SecurityException.class,
                () ->
                        service.restoreSecrets(
                                original,
                                proposed
                        )
        );
    }


    @Test
    void shouldHandleMultipleDifferentSecrets() {

        String original =
                "password=\"FAKE_PASSWORD_123\";\n"
                        + "api_key=\"FAKE_API_KEY_456\";";


        String redacted =
                service.redactSecrets(original);


        assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_1]"
                )
        );

        assertTrue(
                redacted.contains(
                        "[AIFORGE_SECRET_2]"
                )
        );


        String restored =
                service.restoreSecrets(
                        original,
                        redacted
                );


        assertEquals(
                original,
                restored
        );
    }
}