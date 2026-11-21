package com.aiforge.intellij.connector;

import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.credentialStore.CredentialAttributesKt;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.components.Service;
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread;

@Service(Service.Level.APP)
public final class IdeConnectorCredentialStore {

    private static final String SERVICE_NAME =
            CredentialAttributesKt.generateServiceName(
                    "AIForge Studio",
                    "IDE Connector Token"
            );

    private static final CredentialAttributes CREDENTIAL_ATTRIBUTES =
            new CredentialAttributes(SERVICE_NAME);

    private static final String CONNECTOR_ID_KEY =
            "aiforge.ide.connector.id";

    @RequiresBackgroundThread
    public void saveToken(
            String token,
            Long connectorId
    ) {

        if (token == null || token.isBlank()
                || connectorId == null) {
            throw new IllegalArgumentException(
                    "Invalid IDE connector credentials."
            );
        }

        PasswordSafe.getInstance().setPassword(
                CREDENTIAL_ATTRIBUTES,
                token
        );

        PropertiesComponent.getInstance().setValue(
                CONNECTOR_ID_KEY,
                connectorId.toString()
        );
    }

    @RequiresBackgroundThread
    public String getToken() {

        return PasswordSafe.getInstance().getPassword(
                CREDENTIAL_ATTRIBUTES
        );
    }

    public Long getConnectorId() {

        String value = PropertiesComponent.getInstance()
                .getValue(CONNECTOR_ID_KEY);

        if (value == null || value.isBlank()) {
            return null;
        }

        try {
            return Long.parseLong(value);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    @RequiresBackgroundThread
    public void clearCredentials() {

        PasswordSafe.getInstance().setPassword(
                CREDENTIAL_ATTRIBUTES,
                null
        );

        PropertiesComponent.getInstance().unsetValue(
                CONNECTOR_ID_KEY
        );
    }
}