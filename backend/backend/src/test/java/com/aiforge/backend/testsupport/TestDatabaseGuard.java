package com.aiforge.backend.testsupport;

import org.springframework.core.env.Environment;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Fail-closed guard preventing any backend test from connecting to production database {@code aiforge_vector}.
 */
public final class TestDatabaseGuard {

    public static final String PRODUCTION_DB_NAME = "aiforge_vector";
    public static final String UNCONFIGURED_SENTINEL_DB = "unconfigured_test_db";
    public static final String TEST_DB_URL_ENV = "AIFORGE_TEST_DB_URL";
    public static final String TEST_DB_USER_ENV = "AIFORGE_TEST_DB_USER";
    public static final String TEST_DB_PASSWORD_ENV = "AIFORGE_TEST_DB_PASSWORD";

    private static final Pattern PROD_DB_PATTERN = Pattern.compile(
            "(?i)(^|[:/?&=,;])" + Pattern.quote(PRODUCTION_DB_NAME) + "([?;:/&,=]|$)"
    );

    private TestDatabaseGuard() {
    }

    public static boolean isProductionUrl(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return false;
        }
        String normalized = jdbcUrl.trim().toLowerCase(Locale.ROOT);
        return PROD_DB_PATTERN.matcher(normalized).find();
    }

    public static boolean isUnconfiguredSentinel(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return true;
        }
        String normalized = jdbcUrl.trim().toLowerCase(Locale.ROOT);
        return normalized.contains(UNCONFIGURED_SENTINEL_DB)
                || normalized.contains("invalid-unconfigured-test-db.local");
    }

    public static void assertNotProductionUrl(String jdbcUrl, String source) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalStateException(
                    "FATAL TEST SAFETY GUARD (" + source + "): Missing test datasource URL; failing closed."
            );
        }
        if (isProductionUrl(jdbcUrl)) {
            throw new IllegalStateException(
                    "FATAL TEST SAFETY GUARD (" + source + "): Refusing to connect to production database '"
                            + PRODUCTION_DB_NAME + "' (url=" + redactUrlCredentials(jdbcUrl) + ")."
            );
        }
        if (isUnconfiguredSentinel(jdbcUrl)) {
            throw new IllegalStateException(
                    "FATAL TEST SAFETY GUARD (" + source + "): Test datasource is unconfigured ("
                            + UNCONFIGURED_SENTINEL_DB + "). Set " + TEST_DB_URL_ENV
                            + " or ensure Docker is available for Testcontainers."
            );
        }
    }

    public static void assertNotProductionConnection(Connection conn, String source) throws SQLException {
        if (conn == null) {
            throw new IllegalStateException("FATAL TEST SAFETY GUARD (" + source + "): Null JDBC connection.");
        }
        DatabaseMetaData meta = conn.getMetaData();
        if (meta != null) {
            String metaUrl = meta.getURL();
            if (isProductionUrl(metaUrl)) {
                throw new IllegalStateException(
                        "FATAL TEST SAFETY GUARD (" + source + "): JDBC metadata URL targets production database '"
                                + PRODUCTION_DB_NAME + "' (" + redactUrlCredentials(metaUrl) + ")."
                );
            }
        }
        String catalog = conn.getCatalog();
        if (catalog != null && PRODUCTION_DB_NAME.equalsIgnoreCase(catalog.trim())) {
            throw new IllegalStateException(
                    "FATAL TEST SAFETY GUARD (" + source + "): JDBC catalog is production database '"
                            + PRODUCTION_DB_NAME + "'."
            );
        }
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT current_database()")) {
            if (rs.next()) {
                String currentDb = rs.getString(1);
                if (currentDb != null && PRODUCTION_DB_NAME.equalsIgnoreCase(currentDb.trim())) {
                    throw new IllegalStateException(
                            "FATAL TEST SAFETY GUARD (" + source + "): PostgreSQL current_database() is production '"
                                    + PRODUCTION_DB_NAME + "'."
                    );
                }
            }
        } catch (SQLException ignored) {
            // Non-PostgreSQL drivers may not implement current_database(); catalog + URL checks still enforced.
        }
    }

    public static Connection openGuardedConnection(String jdbcUrl, String username, String password, String source)
            throws SQLException {
        assertNotProductionUrl(jdbcUrl, source);
        Connection conn = DriverManager.getConnection(jdbcUrl, username, password);
        try {
            assertNotProductionConnection(conn, source);
            return conn;
        } catch (Throwable t) {
            try {
                conn.close();
            } catch (SQLException ignored) {
            }
            if (t instanceof SQLException sqlEx) {
                throw sqlEx;
            }
            if (t instanceof RuntimeException rtEx) {
                throw rtEx;
            }
            throw new IllegalStateException(t);
        }
    }

    /**
     * Validates an explicit datasource URL from Spring Environment or external test env var.
     * Rejects production {@code aiforge_vector} regardless of configuration source.
     */
    public static String inspectExplicitConfiguredUrl(Environment env, String externalEnvUrl) {
        String envUrl = env != null ? env.getProperty("spring.datasource.url") : null;
        if (isProductionUrl(envUrl)) {
            throw new IllegalStateException(
                    "FATAL TEST SAFETY GUARD (spring.datasource.url): Refusing production database '"
                            + PRODUCTION_DB_NAME + "'."
            );
        }
        if (isProductionUrl(externalEnvUrl)) {
            throw new IllegalStateException(
                    "FATAL TEST SAFETY GUARD (" + TEST_DB_URL_ENV + "): Refusing production database '"
                            + PRODUCTION_DB_NAME + "'."
            );
        }
        if (envUrl != null && !envUrl.isBlank() && !isUnconfiguredSentinel(envUrl)) {
            return envUrl;
        }
        if (externalEnvUrl != null && !externalEnvUrl.isBlank() && !isUnconfiguredSentinel(externalEnvUrl)) {
            return externalEnvUrl;
        }
        return null;
    }

    public static String redactUrlCredentials(String jdbcUrl) {
        if (jdbcUrl == null) {
            return "<null>";
        }
        return jdbcUrl.replaceAll("(?i)(password=)[^&;]+", "$1***");
    }
}
