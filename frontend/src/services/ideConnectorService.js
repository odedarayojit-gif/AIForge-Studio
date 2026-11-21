import api from "./api";

// Generate one-time IDE pairing code
export const generateIdePairingCode = async () => {
    const response = await api.post(
        "/api/v1/ide/pairing-code"
    );

    return response.data;
};

// Get connected IDEs
export const getIdeConnectors = async () => {
    const response = await api.get(
        "/api/v1/ide/connectors"
    );

    return response.data;
};

// Disconnect an IDE
export const disconnectIdeConnector = async (connectorId) => {
    await api.delete(
        `/api/v1/ide/connectors/${connectorId}`
    );
};