CREATE TABLE IF NOT EXISTS discovered_providers (
    provider_id VARCHAR(100) PRIMARY KEY,
    name VARCHAR(200) NOT NULL,
    vendor VARCHAR(200) NOT NULL,
    official_domain VARCHAR(300) NOT NULL DEFAULT '',
    source_urls_json TEXT NOT NULL DEFAULT '[]',
    source_provenance VARCHAR(200) NOT NULL DEFAULT 'manual',
    category VARCHAR(64) NOT NULL,
    capabilities_json TEXT NOT NULL DEFAULT '[]',
    mechanisms_json TEXT NOT NULL DEFAULT '[]',
    auth_requirement VARCHAR(64) NOT NULL DEFAULT 'unknown',
    adapter_id VARCHAR(100),
    trust_level VARCHAR(32) NOT NULL,
    lifecycle_state VARCHAR(32) NOT NULL,
    pricing_summary VARCHAR(255) NOT NULL DEFAULT 'unverified',
    pricing_verified BOOLEAN NOT NULL DEFAULT FALSE,
    average_latency_ms BIGINT NOT NULL DEFAULT 0,
    reliability_score DOUBLE PRECISION NOT NULL DEFAULT 0.5,
    quality_score DOUBLE PRECISION NOT NULL DEFAULT 0.5,
    discovered_at TIMESTAMPTZ NOT NULL,
    last_verified_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_discovered_providers_state
    ON discovered_providers (lifecycle_state);

CREATE INDEX IF NOT EXISTS idx_discovered_providers_category
    ON discovered_providers (category);

CREATE TABLE IF NOT EXISTS user_provider_connections (
    connection_id VARCHAR(36) PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    provider_id VARCHAR(100) NOT NULL REFERENCES discovered_providers(provider_id) ON DELETE CASCADE,
    connection_status VARCHAR(32) NOT NULL,
    authorized_mechanism VARCHAR(64),
    last_error VARCHAR(500),
    authorized_at TIMESTAMPTZ,
    last_checked_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_user_provider_connections_user_provider
    ON user_provider_connections (user_id, provider_id);

CREATE INDEX IF NOT EXISTS idx_user_provider_connections_user_status
    ON user_provider_connections (user_id, connection_status);
