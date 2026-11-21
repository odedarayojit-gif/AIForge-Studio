package com.aiforge.backend.security;

import com.aiforge.backend.entity.User;

public class IdeConnectorPrincipal extends CustomUserDetails {

    private final Long connectorId;

    public IdeConnectorPrincipal(
            User user,
            Long connectorId
    ) {
        super(user);
        this.connectorId = connectorId;
    }

    public Long getConnectorId() {
        return connectorId;
    }
}